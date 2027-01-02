package com.tilixibiesi.service.playback

/**
 * 有效时长裁决：容器探测时长 → B 站元数据时长 → 播放器回报时长。
 * 播放器回报值在「已播位置明显超过它」时判为不可信返回 0（宁可未知也不让进度条按错值归一化）。
 */
object PlaybackDuration {

    /** 播放器位置允许略超过时长的误差（毫秒）。 */
    private const val POSITION_SLACK_MS = 1500L

    fun resolve(playerMs: Long, beanMs: Long, probedMs: Long, positionMs: Long): Long {
        if (probedMs > 0L) return probedMs
        if (beanMs > 0L) return beanMs
        if (playerMs <= 0L) return 0L
        return if (positionMs > playerMs + POSITION_SLACK_MS) 0L else playerMs
    }
}
