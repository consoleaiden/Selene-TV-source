package org.moontechlab.selenetv.screen.player

import android.view.KeyEvent
import java.util.concurrent.atomic.AtomicReference

/**
 * 网络遥控按键的活动接收器。
 *
 * 播放页是 androidx.compose.ui.window.Dialog 建立的独立窗口，网络遥控按键走
 * Activity.dispatchKeyEvent 只会进入主窗口，送不到 Dialog 焦点树，表现为方向键
 * 仍在控制底层首页导航。播放页挂载期间把按键分发器注册到这里；MainActivity 的
 * 网络按键回调优先走本 sink，未消费时才回退到原来的 Activity 分发路径。
 */
object RemoteKeySink {

    private val ref = AtomicReference<((KeyEvent) -> Boolean)?>(null)

    fun register(sink: (KeyEvent) -> Boolean) {
        ref.set(sink)
    }

    fun unregister(sink: (KeyEvent) -> Boolean) {
        ref.compareAndSet(sink, null)
    }

    fun hasSink(): Boolean = ref.get() != null

    /** @return true 表示已被独立窗口（播放器 Dialog）消费，主窗口不应再分发一次。 */
    fun dispatch(event: KeyEvent): Boolean = ref.get()?.invoke(event) ?: false
}
