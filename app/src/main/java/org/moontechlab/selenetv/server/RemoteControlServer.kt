package org.moontechlab.selenetv.server

import android.util.Log
import kotlinx.serialization.json.*
import org.moontechlab.selenetv.model.PushRequest
import org.moontechlab.selenetv.screen.player.ActivePlayer
import org.moontechlab.selenetv.screen.player.SeekSpeedTable
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.ExecutorService
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 遥控器 Web 服务器（JDK 原生 ServerSocket 实现）
 *
 * 不使用 Ktor/Netty：定制机顶盒固件上 Netty 的 NIO/反射依赖可能抛 Error 导致服务起不来。
 * 这里只依赖 java.net.ServerSocket + 固定线程池，在 Android 9 上完全可用；
 * 对外协议（6 个端点、JSON 形状）与旧实现完全一致，手机端无需改动。
 *
 * 同时承担「手机一键推送」的接收端：手机端 POST /api/push 一条 m3u8 链接，
 * 这里解析成 [PushRequest] 后交给 [pushCallback]，由 MainActivity 写入 PlaybackBus。
 */
object RemoteControlServer {
    private const val TAG = "RemoteControlServer"
    private const val START_PORT = 28256
    private const val MAX_PORT_ATTEMPTS = 100
    private const val SOCKET_TIMEOUT_MS = 10_000
    private const val MAX_BODY_BYTES = 256 * 1024
    private const val MAX_HEADER_BYTES = 8 * 1024
    private const val WORKER_THREADS = 4

    private val CRLFCRLF = byteArrayOf(13, 10, 13, 10)
    private const val ContentTypeJson = "application/json; charset=utf-8"

    /** 推送请求体解析器：容忍手机端多带字段、少带字段（都有默认值）。 */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = false
    }

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var currentPort: Int = START_PORT
    @Volatile private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private var keyEventCallback: ((Int) -> Unit)? = null
    private var textInputCallback: ((String) -> Unit)? = null
    private var pushCallback: ((PushRequest) -> Boolean)? = null

    /** 长按心跳状态：前端每 500ms 重发一次 seekhold，超时自动停止。 */
    @Volatile private var holdDirection: Int = 0
    @Volatile private var lastHoldBeatMs: Long = 0L
    @Volatile private var holdWatchdog: Timer? = null
    @Volatile private var holdTicker: Timer? = null
    @Volatile private var holdStartMs: Long = 0L

    /** 最近一次启动失败的简短原因，成功启动后清空。设置页直接展示，避免真机无 adb 时无法定位。 */
    @Volatile
    private var lastError: String? = null

    fun getPort(): Int = currentPort

    /** 服务是否已真正启动（供设置页展示状态 / 自检入口使用）。 */
    fun isRunning(): Boolean = serverSocket?.isClosed == false

    /** 最近一次启动失败原因；null 表示当前无已知错误。 */
    fun getLastError(): String? = lastError

    /** 最近一次失败原因的简短展示（去掉异常类名噪音），供设置页直接显示。 */
    fun getLastErrorBrief(): String? = lastError?.let { err ->
        val type = err.substringBefore(":")
        val detail = err.substringAfter(":", err)
        "$type · $detail"
    }

    fun setKeyEventCallback(callback: (Int) -> Unit) {
        keyEventCallback = callback
    }

    fun setTextInputCallback(callback: (String) -> Unit) {
        textInputCallback = callback
    }

    /**
     * 注册推送接收回调。返回 true 表示已受理（播放请求已入队），false 表示当前无法受理
     * （例如 App 还没初始化完），手机端会据此提示失败而不是误报成功。
     */
    fun setPushCallback(callback: (PushRequest) -> Boolean) {
        pushCallback = callback
    }

    /**
     * 收到一次长按心跳。首次（方向变化）启动服务端 ticker：
     * 每 500ms 按「视频时长 × 已按时长」倍速表算增量，直接驱动 ActivePlayer.seek。
     * 完全走服务端，不进 Compose 组合层，不影响播放页焦点/全屏。
     */
    @Synchronized
    private fun onHoldBeat(direction: Int) {
        val wasIdle = holdDirection == 0
        if (wasIdle || holdDirection != direction) {
            stopTickerOnly()
            holdDirection = direction
            holdStartMs = System.currentTimeMillis()
            Log.d(TAG, "seek hold start dir=$direction")
            val dir = direction.toLong()
            holdTicker = Timer("seek-hold-ticker", true).apply {
                scheduleAtFixedRate(object : TimerTask() {
                    override fun run() {
                        if (holdDirection == 0) return
                        val heldSec = (System.currentTimeMillis() - holdStartMs) / 1000L
                        val durationSec = ActivePlayer.durationMs() / 1000L
                        val speed = SeekSpeedTable.speedPerSec(durationSec, heldSec)
                        val delta = speed * 500L / 1000L * dir
                        Log.d(TAG, "seek tick heldSec=$heldSec durationSec=$durationSec speed=$speed delta=$delta")
                        ActivePlayer.relativeSeek(delta)
                    }
                }, 450L, 500L)
            }
        }
        lastHoldBeatMs = System.currentTimeMillis()
        if (holdWatchdog == null) {
            holdWatchdog = Timer("seek-hold-watchdog", true).apply {
                scheduleAtFixedRate(object : TimerTask() {
                    override fun run() {
                        if (holdDirection != 0 && System.currentTimeMillis() - lastHoldBeatMs > 1_500L) {
                            stopHold()
                        }
                    }
                }, 500L, 500L)
            }
        }
    }

    private fun stopTickerOnly() {
        holdTicker?.cancel()
        holdTicker = null
    }

    @Synchronized
    private fun stopHold() {
        stopTickerOnly()
        holdDirection = 0
        holdStartMs = 0L
        lastHoldBeatMs = 0L
        holdWatchdog?.cancel()
        holdWatchdog = null
    }

    /**
     * 清空遥控回调。MainActivity 在 onDestroy（非配置变更）时调用，
     * 否则本单例会一直持有已销毁的 Activity（回调 lambda 捕获了 Activity）造成泄漏。
     */
    fun clearCallbacks() {
        keyEventCallback = null
        textInputCallback = null
        pushCallback = null
        stopHold()
    }

    /**
     * 启动服务。加 @Synchronized：Application 的后台线程与设置页自检线程可能同时调用，
     * 不加锁会各自跑到同一个端口，一个绑定成功一个失败，currentPort 被写成未绑定的端口。
     */
    @Synchronized
    fun start(): Boolean {
        if (isRunning()) {
            Log.d(TAG, "Server already running on port $currentPort")
            lastError = null
            return true
        }

        // 直接绑定：不再先 ServerSocket 探测再交给 Ktor 绑定（那两步之间本身也有竞态）。
        // 绑定成功即服务可用，currentPort 与实际监听端口永远一致。
        var firstFailure: String? = null
        for (i in 0 until MAX_PORT_ATTEMPTS) {
            val port = START_PORT + i
            try {
                val ss = ServerSocket(port, 64, InetAddress.getByName("0.0.0.0"))
                ss.soTimeout = SOCKET_TIMEOUT_MS
                serverSocket = ss
                currentPort = port
                if (workerPool?.isShutdown != false) {
                    workerPool = Executors.newFixedThreadPool(WORKER_THREADS) { r ->
                        Thread(r, "remote-worker").apply { isDaemon = true }
                    }
                }
                val accept = Thread({
                    try {
                        while (!ss.isClosed) {
                            try {
                                val client = ss.accept()
                                workerPool?.execute { handleClient(client) }
                            } catch (e: SocketException) {
                                if (!ss.isClosed) Log.w(TAG, "accept failed: ${e.message}")
                                break
                            } catch (t: Throwable) {
                                Log.w(TAG, "accept error", t)
                            }
                        }
                    } finally {
                        Log.i(TAG, "accept loop ended on port $port")
                    }
                }, "remote-accept").apply { isDaemon = true }
                acceptThread = accept
                accept.start()
                lastError = null
                Log.i(TAG, "Remote control server started on port $port")
                return true
            } catch (t: Throwable) {
                val reason = t.message?.take(80) ?: t.javaClass.simpleName
                val fail = "$port:${t.javaClass.simpleName}:$reason"
                if (firstFailure == null) firstFailure = fail
                Log.w(TAG, "Failed to bind port $port: $fail")
            }
        }
        lastError = firstFailure ?: "no_available_port"
        Log.e(TAG, "Failed to start server: $lastError")
        return false
    }

    @Synchronized
    fun stop() {
        stopHold()
        try {
            serverSocket?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close socket failed", t)
        }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        acceptThread = null
        Log.i(TAG, "Remote control server stopped")
    }

    /** 统一的推送响应体：手机端只看 success/code，msg 用于失败提示文案。 */
    private fun pushResult(success: Boolean, msg: String): String = buildJsonObject {
        put("success", success)
        put("code", if (success) 0 else 1)
        put("msg", msg)
    }.toString()

    // ---------------- 极简 HTTP/1.1 实现（只够本服务的 6 个端点用） ----------------

    /**
     * 处理单个连接。每条连接只处理一个请求后关闭（Connection: close），
     * 遥控器页面每 2 秒一次 ping，短连接完全够用，且省去 keep-alive 状态机。
     */
    private fun handleClient(client: Socket) {
        try {
            client.soTimeout = SOCKET_TIMEOUT_MS
            val input = client.getInputStream()
            val output = client.getOutputStream()

            // 读请求行 + 头部，找到 \r\n\r\n 为止
            val head = ByteArrayOutputStream()
            val buf = ByteArray(2048)
            var headerEnd = -1
            while (head.size() <= MAX_HEADER_BYTES) {
                val n = input.read(buf)
                if (n < 0) return
                head.write(buf, 0, n)
                headerEnd = indexOf(head.toByteArray(), CRLFCRLF)
                if (headerEnd >= 0) break
            }
            if (headerEnd < 0) {
                Log.w(TAG, "http: header too large or incomplete")
                return
            }
            val headBytes = head.toByteArray()
            val headerText = String(headBytes, 0, headerEnd, Charsets.ISO_8859_1)
            val lines = headerText.split("\r\n")
            val requestLine = lines.firstOrNull()?.trim() ?: run {
                send(output, 400, "Bad Request", "bad request")
                return
            }
            val requestParts = requestLine.split(Regex("\\s+"))
            if (requestParts.size < 2) {
                send(output, 400, "Bad Request", "bad request")
                return
            }
            val method = requestParts[0].uppercase()
            val rawPath = requestParts[1]
            val path = rawPath.substringBefore('?')

            var contentLength = 0
            for (line in lines.drop(1)) {
                val idx = line.indexOf(':')
                if (idx > 0 && line.substring(0, idx).trim().equals("Content-Length", ignoreCase = true)) {
                    contentLength = line.substring(idx + 1).trim().toIntOrNull() ?: 0
                }
            }
            if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
                send(output, 413, "Payload Too Large", "body too large")
                return
            }

            // 头部缓冲区可能已经读进了部分 body
            val alreadyRead = headBytes.size - headerEnd - CRLFCRLF.size
            val bodyBytes = ByteArray(contentLength.coerceAtLeast(0))
            var filled = if (alreadyRead > 0 && bodyBytes.isNotEmpty()) {
                val copy = minOf(alreadyRead, bodyBytes.size)
                System.arraycopy(headBytes, headerEnd + CRLFCRLF.size, bodyBytes, 0, copy)
                copy
            } else 0
            while (filled < bodyBytes.size) {
                val n = input.read(bodyBytes, filled, bodyBytes.size - filled)
                if (n < 0) break
                filled += n
            }
            val body = if (filled == bodyBytes.size) String(bodyBytes, Charsets.UTF_8) else ""

            route(method, path, body, output)
        } catch (t: Throwable) {
            Log.w(TAG, "handleClient error: ${t.javaClass.simpleName}: ${t.message}")
        } finally {
            try { client.close() } catch (_: Throwable) {}
        }
    }

    /** 按方法 + 路径分发，与旧 Ktor 路由一一对应。 */
    private fun route(method: String, path: String, body: String, output: java.io.OutputStream) {
        when {
            method == "GET" && path == "/" -> {
                send(output, 302, "Found", "", "text/plain", mapOf("Location" to "/remote_control"))
            }

            method == "GET" && path == "/remote_control" -> {
                send(output, 200, "OK", remoteControlHtml, "text/html; charset=utf-8")
            }

            method == "GET" && path == "/api/ping" -> {
                send(output, 200, "OK", """{"pong":true}""", ContentTypeJson)
            }

            method == "POST" && path == "/api/key" -> {
                val keyCode = body.trim().toIntOrNull()
                if (keyCode != null) {
                    Log.d(TAG, "Received key: $keyCode")
                    keyEventCallback?.invoke(keyCode)
                    send(output, 200, "OK", """{"success":true}""", ContentTypeJson)
                } else {
                    send(output, 400, "Bad Request", """{"success":false}""", ContentTypeJson)
                }
            }

            /**
             * 遥控器长按左/右：body 为方向（1=快进、-1=快退）。
             * 前端每 500ms 重发一次作为心跳；首次才启动倍速计时，重复心跳只续期。
             * 超过 1.5s 无心跳由 watchdog 自动停止，防止前端崩溃后 TV 一直快进。
             */
            method == "POST" && path == "/api/seekhold" -> {
                val direction = body.trim().toIntOrNull()
                if (direction == 1 || direction == -1) {
                    onHoldBeat(direction)
                    send(output, 200, "OK", """{"success":true}""", ContentTypeJson)
                } else {
                    send(output, 400, "Bad Request", """{"success":false}""", ContentTypeJson)
                }
            }

            /** 松开左/右：停止长按快进。 */
            method == "POST" && path == "/api/seekstop" -> {
                stopHold()
                send(output, 200, "OK", """{"success":true}""", ContentTypeJson)
            }

            method == "POST" && path == "/api/text" -> {
                val text = body.trim()
                if (text.isNotEmpty()) {
                    Log.d(TAG, "Received text: $text")
                    textInputCallback?.invoke(text)
                    send(output, 200, "OK", """{"success":true}""", ContentTypeJson)
                } else {
                    send(output, 400, "Bad Request", """{"success":false}""", ContentTypeJson)
                }
            }

            /**
             * 手机端「一键推送」：POST 一条 m3u8 链接，电视端强制起播。
             * 成功 200 + {"success":true,"code":0}；失败 400/503。
             * 同步返回，让手机端明确知道「电视收到了」还是「电视没开」。
             */
            method == "POST" && path == "/api/push" -> {
                val req = try {
                    json.decodeFromString<PushRequest>(body)
                } catch (e: Exception) {
                    Log.w(TAG, "push: JSON 解析失败 ${e.message}")
                    send(output, 400, "Bad Request", pushResult(false, "bad_json"), ContentTypeJson)
                    return
                }
                if (!req.isValid) {
                    Log.w(TAG, "push: 链接无效 '${req.url.take(64)}'")
                    send(output, 400, "Bad Request", pushResult(false, "bad_url"), ContentTypeJson)
                    return
                }
                val accepted = pushCallback?.invoke(req) ?: false
                // 日志脱敏：只留 scheme://host/path，丢弃 query（可能含播放 token）
                Log.i(TAG, "push: url=${req.url.substringBefore('?')} title=${req.title} accepted=$accepted")
                send(
                    output,
                    if (accepted) 200 else 503,
                    if (accepted) "OK" else "Service Unavailable",
                    pushResult(accepted, if (accepted) "ok" else "no_receiver"),
                    ContentTypeJson,
                )
            }

            else -> send(output, 404, "Not Found", "not found", "text/plain")
        }
    }

    private fun send(
        output: java.io.OutputStream,
        code: Int,
        reason: String,
        body: String,
        contentType: String = "text/plain; charset=utf-8",
        extraHeaders: Map<String, String> = emptyMap(),
    ) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder()
        sb.append("HTTP/1.1 $code $reason\r\n")
        sb.append("Content-Type: $contentType\r\n")
        sb.append("Content-Length: ${bytes.size}\r\n")
        sb.append("Cache-Control: no-store\r\n")
        sb.append("Connection: close\r\n")
        extraHeaders.forEach { (k, v) -> sb.append("$k: $v\r\n") }
        sb.append("\r\n")
        output.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
        output.write(bytes)
        output.flush()
    }

    private fun indexOf(data: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..data.size - needle.size) {
            for (j in needle.indices) {
                if (data[i + j] != needle[j]) continue@outer
            }
            return i
        }
        return -1
    }


    private val remoteControlHtml = """
<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no, maximum-scale=1.0">
    <title>Selene TV Remote</title>
    <style>
        * { margin: 0; padding: 0; box-sizing: border-box; -webkit-tap-highlight-color: transparent; user-select: none; -webkit-user-select: none; -webkit-touch-callout: none; }
        body {
            font-family: -apple-system, BlinkMacSystemFont, 'SF Pro Display', 'SF Pro Text', sans-serif;
            background: #000;
            min-height: 100vh;
            display: flex;
            flex-direction: column;
            align-items: center;
            justify-content: center;
            padding: 20px;
            color: #fff;
        }
        .remote-body {
            width: 100%;
            max-width: 240px;
            background: linear-gradient(180deg, 
                #5a5a5c 0%, 
                #4a4a4c 2%, 
                #3a3a3c 5%,
                #2c2c2e 50%,
                #252527 95%,
                #1c1c1e 100%);
            border-radius: 48px;
            padding: 30px 30px 48px;
            box-shadow: 
                0 70px 140px rgba(0,0,0,0.9),
                0 0 0 1px rgba(255,255,255,0.08),
                inset 0 1px 0 rgba(255,255,255,0.2),
                inset 0 -1px 0 rgba(0,0,0,0.3);
            display: flex;
            flex-direction: column;
            align-items: center;
            gap: 36px;
            position: relative;
        }
        .power-indicator {
            width: 10px; height: 10px;
            background: #34c759;
            border-radius: 50%;
            box-shadow: 0 0 12px rgba(52,199,89,0.8);
            position: absolute;
            top: 14px;
            left: 50%;
            transform: translateX(-50%);
        }
        .power-indicator.error { background: #ff3b30; box-shadow: 0 0 12px rgba(255,59,48,0.8); }
        .touchpad-ring {
            width: 180px; height: 180px;
            background: linear-gradient(180deg, #0a0a0a 0%, #151515 100%);
            border-radius: 50%;
            padding: 5px;
            box-shadow: 
                inset 0 4px 12px rgba(0,0,0,0.9),
                0 1px 0 rgba(255,255,255,0.1);
            margin-top: 18px;
        }
        .touchpad-inner {
            width: 100%; height: 100%;
            background: linear-gradient(180deg, #2d2d2f 0%, #1d1d1f 100%);
            border-radius: 50%;
            display: flex; align-items: center; justify-content: center;
            position: relative;
            box-shadow: inset 0 1px 0 rgba(255,255,255,0.08);
        }
        .dpad-container {
            width: 150px; height: 150px;
            display: grid;
            grid-template-columns: 1fr 1fr 1fr;
            grid-template-rows: 1fr 1fr 1fr;
            position: relative;
        }
        .dpad-btn {
            background: transparent; border: none;
            display: flex; align-items: center; justify-content: center;
            cursor: pointer; transition: all 0.1s ease; border-radius: 50%;
            position: relative; z-index: 2;
            touch-action: none; -webkit-touch-callout: none;
        }
        .dpad-btn:active { background: rgba(255,255,255,0.1); }
        .dpad-btn svg { width: 26px; height: 26px; fill: rgba(255,255,255,0.4); transition: fill 0.1s ease; }
        .dpad-btn:active svg { fill: rgba(255,255,255,0.9); }
        .center-btn {
            grid-column: 2; grid-row: 2;
            width: 60px; height: 60px;
            background: linear-gradient(180deg, #404042 0%, #303032 100%);
            border: none; border-radius: 50%; cursor: pointer;
            box-shadow: 
                0 4px 12px rgba(0,0,0,0.5),
                inset 0 1px 0 rgba(255,255,255,0.15);
            transition: all 0.1s ease;
            justify-self: center; align-self: center;
            position: relative; z-index: 3;
        }
        .center-btn:active { 
            transform: scale(0.95); 
            background: linear-gradient(180deg, #505052 0%, #404042 100%);
        }
        .up-btn { grid-column: 2; grid-row: 1; }
        .down-btn { grid-column: 2; grid-row: 3; }
        .left-btn { grid-column: 1; grid-row: 2; }
        .right-btn { grid-column: 3; grid-row: 2; }
        .btn-row { 
            display: flex; 
            gap: 30px; 
            width: 100%;
            justify-content: center;
        }
        .action-btn {
            width: 66px; height: 66px;
            background: linear-gradient(180deg, #0c0c0c 0%, #181818 100%);
            border: none; border-radius: 50%; cursor: pointer;
            display: flex; align-items: center; justify-content: center;
            box-shadow: 
                inset 0 4px 10px rgba(0,0,0,0.7),
                0 1px 0 rgba(255,255,255,0.08);
            transition: all 0.1s ease;
        }
        .action-btn:active { 
            background: linear-gradient(180deg, #1a1a1a 0%, #252525 100%);
        }
        .action-btn svg { width: 26px; height: 26px; fill: rgba(255,255,255,0.5); transition: fill 0.1s ease; }
        .action-btn:active svg { fill: rgba(255,255,255,0.9); }
        .brand-text {
            font-size: 13px;
            font-weight: 600;
            color: rgba(255,255,255,0.2);
            letter-spacing: 4px;
            text-transform: uppercase;
            margin-top: 275px;
        }
        .modal-overlay {
            position: fixed; top: 0; left: 0; right: 0; bottom: 0;
            display: flex;
            background: rgba(0,0,0,0); 
            -webkit-backdrop-filter: blur(0px) saturate(100%);
            backdrop-filter: blur(0px) saturate(100%);
            align-items: flex-end; justify-content: center; z-index: 100;
            padding-bottom: env(safe-area-inset-bottom, 20px);
            visibility: hidden;
            pointer-events: none;
            transition: background 0.3s ease, backdrop-filter 0.3s ease, -webkit-backdrop-filter 0.3s ease, visibility 0s 0.3s;
        }
        .modal-overlay.show {
            visibility: visible;
            pointer-events: auto;
            background: rgba(0,0,0,0.6);
            -webkit-backdrop-filter: blur(40px) saturate(180%);
            backdrop-filter: blur(40px) saturate(180%);
            transition: background 0.3s ease, backdrop-filter 0.3s ease, -webkit-backdrop-filter 0.3s ease, visibility 0s 0s;
        }
        .modal {
            width: 100%; max-width: 400px;
            background: linear-gradient(180deg, rgba(58,58,60,0.98) 0%, rgba(44,44,46,0.98) 100%);
            border-radius: 14px 14px 0 0;
            overflow: hidden;
            box-shadow: 0 -10px 60px rgba(0,0,0,0.5);
            transform: translateY(100%);
            opacity: 0;
            transition: transform 0.3s cubic-bezier(0.32, 0.72, 0, 1), opacity 0.25s ease;
        }
        .modal-overlay.show .modal { transform: translateY(0); opacity: 1; }
        .modal-header {
            display: flex; align-items: center; justify-content: space-between;
            padding: 14px 16px;
            border-bottom: 1px solid rgba(255,255,255,0.08);
        }
        .modal-header-btn {
            background: none; border: none;
            font-size: 17px; font-weight: 400;
            color: #0a84ff; cursor: pointer;
            padding: 0; min-width: 60px;
        }
        .modal-header-btn:active { opacity: 0.6; }
        .modal-header-btn.send { font-weight: 600; text-align: right; }
        .modal-header-btn.cancel { text-align: left; }
        .modal-title { 
            font-size: 17px; font-weight: 600; color: #fff; 
            text-align: center; flex: 1;
        }
        .modal-body { padding: 16px; }
        .modal-input-wrapper {
            background: rgba(0,0,0,0.2);
            border-radius: 10px;
            border: 1px solid rgba(255,255,255,0.08);
            overflow: hidden;
        }
        .modal-input {
            width: 100%; height: 44px; padding: 0 14px;
            background: transparent; border: none;
            color: #fff; font-size: 17px; outline: none;
        }
        .modal-input::placeholder { color: rgba(255,255,255,0.3); }
        .modal-input:focus { background: rgba(255,255,255,0.03); }
        .modal-hint {
            font-size: 13px; color: rgba(255,255,255,0.4);
            margin-top: 10px; text-align: center;
        }
    </style>
</head>
<body>
    <div class="remote-body">
        <div class="power-indicator" id="indicator"></div>
        <div class="touchpad-ring">
            <div class="touchpad-inner">
                <div class="dpad-container">
                    <button class="dpad-btn up-btn" data-key="19"><svg viewBox="0 0 24 24"><path d="M7.41 15.41L12 10.83l4.59 4.58L18 14l-6-6-6 6z"/></svg></button>
                    <button class="dpad-btn left-btn" data-key="21"><svg viewBox="0 0 24 24"><path d="M15.41 7.41L14 6l-6 6 6 6 1.41-1.41L10.83 12z"/></svg></button>
                    <button class="center-btn" data-key="23"></button>
                    <button class="dpad-btn right-btn" data-key="22"><svg viewBox="0 0 24 24"><path d="M10 6L8.59 7.41 13.17 12l-4.58 4.59L10 18l6-6z"/></svg></button>
                    <button class="dpad-btn down-btn" data-key="20"><svg viewBox="0 0 24 24"><path d="M7.41 8.59L12 13.17l4.59-4.58L18 10l-6 6-6-6z"/></svg></button>
                </div>
            </div>
        </div>
        <div class="btn-row">
            <button class="action-btn" data-key="4"><svg viewBox="0 0 24 24"><path d="M20 11H7.83l5.59-5.59L12 4l-8 8 8 8 1.41-1.41L7.83 13H20v-2z"/></svg></button>
            <button class="action-btn" id="keyboardBtn"><svg viewBox="0 0 24 24"><path d="M20 5H4c-1.1 0-1.99.9-1.99 2L2 17c0 1.1.9 2 2 2h16c1.1 0 2-.9 2-2V7c0-1.1-.9-2-2-2zm-9 3h2v2h-2V8zm0 3h2v2h-2v-2zM8 8h2v2H8V8zm0 3h2v2H8v-2zm-1 2H5v-2h2v2zm0-3H5V8h2v2zm9 7H8v-2h8v2zm0-4h-2v-2h2v2zm0-3h-2V8h2v2zm3 3h-2v-2h2v2zm0-3h-2V8h2v2z"/></svg></button>
        </div>
        <div class="brand-text">SELENE TV</div>
    </div>
    <div class="modal-overlay" id="modal">
        <div class="modal">
            <div class="modal-header">
                <button class="modal-header-btn cancel" id="cancelBtn">取消</button>
                <div class="modal-title">输入文本</div>
                <button class="modal-header-btn send" id="sendBtn">发送</button>
            </div>
            <div class="modal-body">
                <div class="modal-input-wrapper">
                    <input type="text" class="modal-input" id="textInput" placeholder="请输入...">
                </div>
                <div class="modal-hint">按回车键发送</div>
            </div>
        </div>
    </div>
    <script>
        const indicator = document.getElementById('indicator');
        // 移动端长按按钮会弹系统菜单并触发 pointercancel，把 450ms 的快进定时器提前清掉。
        // 整页禁用右键/长按菜单，保证 startHold 能真正进入倍速快进。
        document.addEventListener('contextmenu', e => e.preventDefault());
        function setStatus(ok) { indicator.className = 'power-indicator' + (ok ? '' : ' error'); }
        async function sendKey(k) {
            try {
                const r = await fetch('/api/key', { method: 'POST', body: k.toString() });
                setStatus(r.ok);
            } catch (e) { setStatus(false); }
        }
        // 长按左/右渐进加速：按下立即发 /api/seekhold 心跳，电视端首次 tick 在 450ms。
        // 因此短按（<450ms）不会产生任何快进，松手补发 /api/key（±10s）；
        // 长按超过 450ms 后服务端按倍速表连续 seek，松开发 /api/seekstop。
        // 关键：不依赖浏览器 setTimeout 判定长按——移动端长按菜单 / pointercancel 会把
        // 定时器提前清掉，导致 seekhold 根本发不出去。心跳超时 1.5s 电视端自动停兜底。
        const HOLD_DELAY = 450;
        const BEAT_INTERVAL = 500;
        let beatInterval = null, holdActive = false, pressStartMs = 0, pressedKey = null;
        async function sendHoldReq(path, body) {
            try {
                const r = await fetch(path, body ? { method: 'POST', body: body } : { method: 'POST' });
                setStatus(r.ok);
            } catch (e) { setStatus(false); }
        }
        function stopHold(sendKeyIfShort) {
            if (beatInterval !== null) { clearInterval(beatInterval); beatInterval = null; }
            if (holdActive) {
                holdActive = false;
                sendHoldReq('/api/seekstop');
            }
            if (sendKeyIfShort && pressedKey !== null && Date.now() - pressStartMs < HOLD_DELAY) {
                sendKey(pressedKey);
            }
            pressedKey = null;
        }
        function startHold(k) {
            pressedKey = k;
            pressStartMs = Date.now();
            holdActive = true;
            const dir = (k === 21 ? -1 : 1).toString();
            sendHoldReq('/api/seekhold', dir);
            beatInterval = setInterval(() => sendHoldReq('/api/seekhold', dir), BEAT_INTERVAL);
        }
        document.querySelectorAll('[data-key]').forEach(btn => {
            const k = parseInt(btn.dataset.key);
            const seekable = (k === 21 || k === 22);
            btn.addEventListener('pointerdown', e => {
                e.preventDefault();
                if (btn.setPointerCapture) { try { btn.setPointerCapture(e.pointerId); } catch (_) {} }
                if (seekable) startHold(k); else sendKey(k);
                if (navigator.vibrate) navigator.vibrate(10);
            });
            ['pointerup', 'pointercancel', 'lostpointercapture'].forEach(ev => {
                btn.addEventListener(ev, () => {
                    if (!seekable) return;
                    // 按下即启动心跳，移动端浏览器长按时误发的 pointercancel / lostpointercapture
                    // 一律忽略，只认真正的 pointerup；手指异常离开由电视端 1.5s watchdog 兜底。
                    if (ev === 'pointerup') stopHold(true);
                });
            });
            btn.addEventListener('click', e => { e.preventDefault(); });
        });
        document.addEventListener('visibilitychange', () => { if (document.hidden) stopHold(false); });
        const modal = document.getElementById('modal');
        const textInput = document.getElementById('textInput');
        const keyboardBtn = document.getElementById('keyboardBtn');
        const cancelBtn = document.getElementById('cancelBtn');
        const sendBtn = document.getElementById('sendBtn');
        function openModal() { modal.classList.add('show'); setTimeout(() => textInput.focus(), 100); }
        function closeModal() { modal.classList.remove('show'); textInput.value = ''; }
        keyboardBtn.addEventListener('click', openModal);
        cancelBtn.addEventListener('click', closeModal);
        modal.addEventListener('click', e => { if (e.target === modal) closeModal(); });
        async function sendText() {
            const text = textInput.value.trim();
            if (!text) return;
            try {
                const r = await fetch('/api/text', { method: 'POST', body: text });
                if (r.ok) { textInput.value = ''; closeModal(); }
                setStatus(r.ok);
            } catch (e) { setStatus(false); }
        }
        sendBtn.addEventListener('click', sendText);
        textInput.addEventListener('keydown', e => { if (e.key === 'Enter') { e.preventDefault(); sendText(); } });
        document.addEventListener('keydown', e => {
            if (modal.classList.contains('show')) { if (e.key === 'Escape') closeModal(); return; }
            const m = { ArrowUp: 19, ArrowDown: 20, ArrowLeft: 21, ArrowRight: 22, Enter: 23, Escape: 4, Backspace: 4 };
            const k = m[e.key];
            if (!k) return;
            e.preventDefault();
            // 键盘长按左右：首次按下走 startHold，后续 repeat 由定时器接管，忽略以免叠加。
            if ((k === 21 || k === 22)) {
                if (!e.repeat) startHold(k);
            } else {
                sendKey(k);
            }
        });
        document.addEventListener('keyup', e => {
            if (e.key === 'ArrowLeft' || e.key === 'ArrowRight') stopHold(true);
        });
        setInterval(async () => {
            try {
                const r = await fetch('/api/ping');
                setStatus(r.ok);
            } catch (e) { setStatus(false); }
        }, 2000);
    </script>
</body>
</html>
    """.trimIndent()
}
