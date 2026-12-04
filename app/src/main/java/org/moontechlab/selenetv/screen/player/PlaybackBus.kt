package org.moontechlab.selenetv.screen.player

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.moontechlab.selenetv.model.PushRequest

/**
 * 手机推送的「待播请求」总线（进程内单例）。
 *
 * 为什么需要它：推送回调发生在 Ktor 的 IO 线程，而真正要弹播放页的是 Compose 组合里的
 * HomeScreen —— 两者之间没有直接引用（MainActivity 也拿不到 HomeScreen 的局部状态）。
 * 用一条全局状态把「收到请求」和「谁去播」解耦：RemoteControlServer 只管 post，
 * HomeScreen 观察后消费。
 *
 * 用 StateFlow 而非 SharedFlow：推送到达时 HomeScreen 可能还没组合（电视停在登录页、
 * 或首页正在重建），SharedFlow 会把这个事件丢掉，而 StateFlow 的当前值能保证组合起来后
 * 立刻读到。代价是「相同值不重发」—— 由 [PushRequest.ts] 保证每次 post 都是新值。
 */
object PlaybackBus {

    private val _request = MutableStateFlow<PushRequest?>(null)

    /** 当前待播请求；null 表示没有待处理的推送。 */
    val request: StateFlow<PushRequest?> = _request.asStateFlow()

    /**
     * 收到推送：写入待播请求。
     * ts 为 0 时补当前时间，避免「同一链接重复推送」被 StateFlow 的值去重吞掉。
     */
    fun post(req: PushRequest) {
        _request.value = if (req.ts == 0L) req.copy(ts = System.currentTimeMillis()) else req
    }

    /** 已开始播放（或已判定无效）：清空，避免返回首页/重建组合时重复起播。 */
    fun consume() {
        _request.value = null
    }
}
