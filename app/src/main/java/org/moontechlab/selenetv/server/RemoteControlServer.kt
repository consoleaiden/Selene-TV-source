package org.moontechlab.selenetv.server

import android.util.Log
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.moontechlab.selenetv.model.PushRequest
import java.net.ServerSocket

/**
 * 遥控器 Web 服务器 (Ktor 实现)
 *
 * 同时承担「手机一键推送」的接收端：手机端 POST /api/push 一条 m3u8 链接，
 * 这里解析成 [PushRequest] 后交给 [pushCallback]，由 MainActivity 写入 PlaybackBus。
 */
object RemoteControlServer {
    private const val TAG = "RemoteControlServer"
    private const val START_PORT = 28256
    private const val MAX_PORT_ATTEMPTS = 100

    /** 推送请求体解析器：容忍手机端多带字段、少带字段（都有默认值）。 */
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        encodeDefaults = false
    }

    private var server: ApplicationEngine? = null
    private var currentPort: Int = START_PORT
    private var keyEventCallback: ((Int) -> Unit)? = null
    private var textInputCallback: ((String) -> Unit)? = null
    private var pushCallback: ((PushRequest) -> Boolean)? = null

    /** 最近一次启动失败的简短原因，成功启动后清空。设置页直接展示，避免真机无 adb 时无法定位。 */
    @Volatile
    private var lastError: String? = null

    fun getPort(): Int = currentPort

    /** 服务是否已真正启动（供设置页展示状态 / 自检入口使用）。 */
    fun isRunning(): Boolean = server != null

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
     * 清空遥控回调。MainActivity 在 onDestroy（非配置变更）时调用，
     * 否则本单例会一直持有已销毁的 Activity（回调 lambda 捕获了 Activity）造成泄漏。
     */
    fun clearCallbacks() {
        keyEventCallback = null
        textInputCallback = null
        pushCallback = null
    }

    /**
     * 启动服务。加 @Synchronized：Application 的后台线程与设置页自检线程可能同时调用，
     * 不加锁会各自跑到同一个端口，一个绑定成功一个失败，currentPort 被写成未绑定的端口。
     */
    @Synchronized
    fun start(): Boolean {
        if (server != null) {
            Log.d(TAG, "Server already running on port $currentPort")
            lastError = null
            return true
        }

        // 收集每条失败原因，全失败时把第一条真实异常回给设置页显示。
        var firstFailure: String? = null
        for (i in 0 until MAX_PORT_ATTEMPTS) {
            val port = START_PORT + i
            if (isPortAvailable(port)) {
                try {
                    server = embeddedServer(Netty, port = port, host = "0.0.0.0") {
                        configureRouting()
                    }.start(wait = false)
                    currentPort = port
                    lastError = null
                    Log.i(TAG, "Remote control server started on port $port")
                    return true
                } catch (t: Throwable) {
                    // 关键：Ktor/Netty 在部分机顶盒固件上抛的是 Error/NoClassDefFoundError，
                    // 不是 Exception。catch (Exception) 抓不到 → 线程静默死亡、服务永远起不来。
                    val reason = t.message?.take(80) ?: t.javaClass.simpleName
                    val fail = "$port:${t.javaClass.simpleName}:$reason"
                    if (firstFailure == null) firstFailure = fail
                    Log.w(TAG, "Failed to start server on port $port", t)
                }
            }
        }
        lastError = firstFailure ?: "no_available_port"
        Log.e(TAG, "Failed to start server: $lastError")
        return false
    }

    @Synchronized
    fun stop() {
        server?.stop(1000, 2000)
        server = null
        Log.i(TAG, "Remote control server stopped")
    }

    private fun isPortAvailable(port: Int): Boolean {
        return try {
            ServerSocket(port).use { true }
        } catch (t: Throwable) {
            false
        }
    }

    /** 统一的推送响应体：手机端只看 success/code，msg 用于失败提示文案。 */
    private fun pushResult(success: Boolean, msg: String): String = buildJsonObject {
        put("success", success)
        put("code", if (success) 0 else 1)
        put("msg", msg)
    }.toString()

    private fun Application.configureRouting() {
        routing {
            get("/") { call.respondRedirect("/remote_control") }
            get("/remote_control") { call.respondText(remoteControlHtml, ContentType.Text.Html) }
            post("/api/key") {
                try {
                    val keyCode = call.receiveText().trim().toIntOrNull()
                    if (keyCode != null) {
                        Log.d(TAG, "Received key: $keyCode")
                        keyEventCallback?.invoke(keyCode)
                        call.respondText("""{"success":true}""", ContentType.Application.Json)
                    } else {
                        call.respond(HttpStatusCode.BadRequest)
                    }
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.BadRequest)
                }
            }
            post("/api/text") {
                try {
                    val text = call.receiveText().trim()
                    if (text.isNotEmpty()) {
                        Log.d(TAG, "Received text: $text")
                        textInputCallback?.invoke(text)
                        call.respondText("""{"success":true}""", ContentType.Application.Json)
                    } else {
                        call.respond(HttpStatusCode.BadRequest)
                    }
                } catch (e: Exception) {
                    call.respond(HttpStatusCode.BadRequest)
                }
            }
            get("/api/ping") {
                call.respondText("""{"pong":true}""", ContentType.Application.Json)
            }
            /**
             * 手机端「一键推送」：POST 一条 m3u8 链接，电视端强制起播。
             *
             * 请求体 JSON（见 [PushRequest]），成功返回 200 + {"success":true,"code":0}，
             * 失败返回 400/503 + {"success":false,"code":1,"msg":"..."}。
             * 用同步返回而不是 202：手机端需要明确知道「电视收到了」还是「电视没开」，
             * 否则用户只能靠盯着电视猜。
             */
            post("/api/push") {
                val raw = try {
                    call.receiveText()
                } catch (e: Exception) {
                    Log.w(TAG, "push: 读取请求体失败", e)
                    call.respondText(
                        pushResult(false, "bad_body"),
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }

                val req = try {
                    json.decodeFromString<PushRequest>(raw)
                } catch (e: Exception) {
                    Log.w(TAG, "push: JSON 解析失败 ${e.message}")
                    call.respondText(
                        pushResult(false, "bad_json"),
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }

                if (!req.isValid) {
                    Log.w(TAG, "push: 链接无效 '${req.url.take(64)}'")
                    call.respondText(
                        pushResult(false, "bad_url"),
                        ContentType.Application.Json,
                        HttpStatusCode.BadRequest,
                    )
                    return@post
                }

                val accepted = pushCallback?.invoke(req) ?: false
                // 日志脱敏：只留 scheme://host/path，丢弃 query（可能含播放 token）
                Log.i(
                    TAG,
                    "push: url=${req.url.substringBefore('?')} title=${req.title} accepted=$accepted",
                )
                call.respondText(
                    pushResult(accepted, if (accepted) "ok" else "no_receiver"),
                    ContentType.Application.Json,
                    if (accepted) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable,
                )
            }
        }
    }


    private val remoteControlHtml = """
<!DOCTYPE html>
<html lang="zh">
<head>
    <meta charset="UTF-8">
    <meta name="viewport" content="width=device-width, initial-scale=1.0, user-scalable=no, maximum-scale=1.0">
    <title>Selene TV Remote</title>
    <style>
        * { margin: 0; padding: 0; box-sizing: border-box; -webkit-tap-highlight-color: transparent; user-select: none; }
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
        function setStatus(ok) { indicator.className = 'power-indicator' + (ok ? '' : ' error'); }
        async function sendKey(k) {
            try {
                const r = await fetch('/api/key', { method: 'POST', body: k.toString() });
                setStatus(r.ok);
            } catch (e) { setStatus(false); }
        }
        document.querySelectorAll('[data-key]').forEach(btn => {
            const k = parseInt(btn.dataset.key);
            btn.addEventListener('touchstart', e => { e.preventDefault(); sendKey(k); if(navigator.vibrate) navigator.vibrate(10); });
            btn.addEventListener('click', e => { if(e.pointerType !== 'touch') sendKey(k); });
        });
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
            if (m[e.key]) { e.preventDefault(); sendKey(m[e.key]); }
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
