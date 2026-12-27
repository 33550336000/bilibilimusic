package com.tilixibiesi.util

/**
 * 下载进度节流与确定性兜底，纯 JVM 逻辑，便于单测。
 *
 * 后台下载的 `Content-Length` 可能缺失，此时百分比只能按已下载字节数平滑推进；
 * 而进度通知每收到一个 16KB 缓冲区就重发一次的话，会把 NotificationManager 打满
 * （系统对通知更新频率有限流，反而出现进度条不动）。因此统一用本类决定
 * 「什么时候该发一条通知」以及「进度值应该是多少」。
 */
object DownloadProgress {

    /** 通知更新的最小间隔，避免高频 notify 被系统限流。 */
    const val MIN_INTERVAL_MS = 250L

    /** 长度未知时的虚拟总长度：64MB 一个循环，避免 1MB 取模导致进度条周期性倒退。 */
    private const val UNKNOWN_TOTAL_BYTES = 64L * 1024 * 1024

    /**
     * 计算当前百分比，并保证单调不倒退。
     *
     * @param downloaded 已下载字节数
     * @param total 响应声明的总长度，<=0 表示未知
     * @param lastPercent 上一次发出的百分比，首次传 -1
     * @param fromPercent 本段下载在整体进度中的起点（如视频下载 0~40）
     * @param toPercent 本段下载在整体进度中的终点
     */
    fun percent(
        downloaded: Long,
        total: Long,
        lastPercent: Int,
        fromPercent: Int = 0,
        toPercent: Int = 100
    ): Int {
        val span = (toPercent - fromPercent).coerceAtLeast(0)
        val raw = if (total > 0) {
            (span * downloaded / total).toInt()
        } else {
            (span * (downloaded % UNKNOWN_TOTAL_BYTES) / UNKNOWN_TOTAL_BYTES).toInt()
        }
        return (fromPercent + raw).coerceAtLeast(lastPercent).coerceIn(fromPercent, toPercent)
    }

    /** 是否应该向通知栏推送这次进度。 */
    fun shouldEmit(
        percent: Int,
        lastPercent: Int,
        nowMs: Long,
        lastEmitMs: Long,
        minIntervalMs: Long = MIN_INTERVAL_MS
    ): Boolean = percent != lastPercent && (nowMs - lastEmitMs >= minIntervalMs || percent >= 100)
}
