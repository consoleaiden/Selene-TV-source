package org.moontechlab.selenetv.screen.player

import android.util.Log

/**
 * 当前活跃的播放器引用（进程内单例）。
 *
 * 遥控器长按快进由服务端 RemoteControlServer 驱动：服务端收到 seekhold 心跳后，
 * 按倍速表定时调用本单例的 [relativeSeek]。播放页挂载时注册自己的 controller，
 * 离开时注销。这样长按逻辑完全不进 Compose 组合层，不引入任何 LaunchedEffect，
 * 不影响播放页已验证正常的焦点/全屏行为。
 */
object ActivePlayer {

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    @Volatile
    private var player: VideoPlayer? = null

    @Volatile
    private var onSeekWake: (() -> Unit)? = null

    fun register(p: VideoPlayer, wake: () -> Unit) {
        player = p
        onSeekWake = wake
    }

    fun unregister(p: VideoPlayer) {
        if (player === p) {
            player = null
            onSeekWake = null
        }
    }

    /** 当前视频总时长（毫秒）。直播/未起播返回 0。 */
    fun durationMs(): Long = player?.durationMs ?: 0L

    /**
     * 相对 seek。服务端倍速 ticker 调用，必须在主线程执行（播放器 API 要求）。
     * @return true 表示有活跃播放器并执行了 seek
     */
    fun relativeSeek(deltaMs: Long): Boolean {
        val p = player ?: run {
            Log.d("ActivePlayer", "relativeSeek ignored: no active player")
            return false
        }
        mainHandler.post {
            val dur = p.durationMs.coerceAtLeast(0L)
            val target = (p.positionMs + deltaMs).coerceIn(0L, dur)
            Log.d("ActivePlayer", "relativeSeek delta=$deltaMs pos=${p.positionMs} dur=$dur target=$target")
            p.seekTo(target)
            onSeekWake?.invoke()
        }
        return true
    }
}

/**
 * 长按快进/快退倍速表：视频总时长 × 已长按时长 → 每秒跳过的视频秒数。
 *
 * 原表后几行「视频时长」列有复制粘贴笔误（写成 601~1800s / 601~7200s），
 * 按递进规律修正为 1801~3600 / 3601~7200 / 7201+。
 *
 * 列（已长按）：<1s / 1~2s / 2~3s / >=3s
 * 行（视频总时长）：<=600 / <=1800 / <=3600 / <=7200 / 其余
 */
object SeekSpeedTable {

    private val SPEEDS: List<LongArray> = listOf(
        longArrayOf(5, 20, 40, 60),        // 1 ~ 600s
        longArrayOf(5, 30, 60, 120),       // 601 ~ 1800s
        longArrayOf(5, 30, 80, 240),       // 1801 ~ 3600s
        longArrayOf(5, 30, 100, 360),      // 3601 ~ 7200s
        longArrayOf(5, 30, 120, 720),      // 7201s 及以上
    )

    fun speedPerSec(durationSec: Long, heldSec: Long): Long {
        val row = when {
            durationSec <= 600L -> 0
            durationSec <= 1800L -> 1
            durationSec <= 3600L -> 2
            durationSec <= 7200L -> 3
            else -> 4
        }
        val col = when {
            heldSec < 1L -> 0
            heldSec < 2L -> 1
            heldSec < 3L -> 2
            else -> 3
        }
        return SPEEDS[row][col]
    }
}
