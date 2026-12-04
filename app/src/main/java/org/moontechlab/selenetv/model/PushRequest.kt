package org.moontechlab.selenetv.model

import kotlinx.serialization.Serializable

/**
 * 手机端（late-show-app）「一键推送」过来的播放请求。
 *
 * 链路：手机 POST /api/push → [org.moontechlab.selenetv.server.RemoteControlServer] 解析 →
 * [org.moontechlab.selenetv.screen.player.PlaybackBus] → 首页覆盖层合成单源单集的
 * [org.moontechlab.selenetv.screen.player.PlayerLaunch] 强制起播。
 *
 * 所有字段都给默认值：手机端与电视端版本可能不一致，缺字段不应导致解析失败
 * （再配合 Json { ignoreUnknownKeys = true }，多出来的字段也不会失败）。
 */
@Serializable
data class PushRequest(
    /** 要播放的 m3u8 直链（手机端 decorate 之后的真实地址）。空串视为无效请求。 */
    val url: String = "",
    /** 标题，用于播放页顶部标题条；为空时回退「手机推送」。 */
    val title: String = "",
    /** 海报地址。当前播放页不展示，保留给后续「推送记录」等扩展。 */
    val poster: String = "",
    /**
     * 续播起点（毫秒）。当前产品策略是「总是从头播」，手机端恒传 0。
     * 字段保留：将来要开「手机上看到 12:34，电视从 12:34 接着播」时，
     * 只需手机端开始填值，电视端这里已就绪。
     */
    val positionMs: Long = 0L,
    /**
     * 播放请求头。源站常见 UA 防盗链（手机端 PlayHeaders 注释里有实测：默认 UA 直接 403），
     * 所以手机端会把自身的浏览器 UA 一起带过来。
     */
    val headers: Map<String, String> = emptyMap(),
    /** 来源标识。用于区分推送内容与站内内容，避免污染播放记录/收藏。 */
    val source: String = "late-show",
    /**
     * 手机端时间戳。为 0 时电视端补当前时间 —— 保证 StateFlow 每次收到的都是新值，
     * 否则「同一个链接推两次」会被 StateFlow 的去重逻辑吞掉第二次。
     */
    val ts: Long = 0L,
) {
    /** 从 headers 里取 User-Agent（大小写不敏感），取不到或为空返回 null，回退播放器默认 UA。 */
    val userAgent: String?
        get() = headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }

    /** 是否为一条可播放的请求。 */
    val isValid: Boolean
        get() = url.isNotBlank() && (url.startsWith("http://") || url.startsWith("https://"))
}
