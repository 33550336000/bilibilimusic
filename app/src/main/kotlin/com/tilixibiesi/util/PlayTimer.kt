package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/** 「播放 xx 后停止」定时器：用 [SystemClock.elapsedRealtime] 定绝对到期时刻，
 * 单次 postAtTime 唤醒并在 [timeoutRunnable] 中按剩余时长补排，不轮询。
 */
class PlayTimer(
    private val context: Context,
    private val onTimeout: () -> Unit
) {

    private val handler = Handler(Looper.getMainLooper())

    /** 到期绝对时刻（elapsedRealtime 基准，含深睡时间，不受墙上时钟跳变影响）。
     * 与 [android.os.Handler.postAtTime] 的 uptimeMillis 基准不同，[scheduleAt] 先换算剩余时长再排程；
     * 剩余为负时立即触发，由 [timeoutRunnable] 二次判定收尾。
     */
    private var endElapsedMs = 0L
    private var running = false

    /** 到期判定与补排；同一实例只存在一份，[cancel] 按它移除回调。
     * uptimeMillis 不含深睡，唤醒切换时可能提前回调，故须再判 [endElapsedMs] 并按剩余量补排。
     */
    private val timeoutRunnable = object : Runnable {
        override fun run() {
            val now = SystemClock.elapsedRealtime()
            if (now >= endElapsedMs) {
                onTimeout()
                ToastUtils.show(context, LanguageUtils.getString(context, R.string.timer_end))
                cancel(notify = false)
            } else {
                scheduleAt(endElapsedMs)
            }
        }
    }

    fun start(seconds: Int) {
        // start() 替换已有定时，不应提示「已取消」。
        cancel(notify = false)
        running = true
        endElapsedMs = SystemClock.elapsedRealtime() + seconds * 1000L
        ToastUtils.show(
            context,
            LanguageUtils.getString(context, R.string.timer_start, formatDuration(seconds))
        )
        scheduleAt(endElapsedMs)
    }

    /** 取消定时。
     * @param notify 是否提示「已取消」；start() 内部替换、到期自动结束、页面销毁清理均传 false。
     */
    fun cancel(notify: Boolean = true) {
        handler.removeCallbacks(timeoutRunnable)
        if (running) {
            running = false
            if (notify) ToastUtils.show(context, LanguageUtils.getString(context, R.string.timer_cancel))
        }
    }

    /** 把 [timeoutRunnable] 排到 [targetElapsedMs]（elapsedRealtime 基准）对应的 uptime 时刻。 */
    private fun scheduleAt(targetElapsedMs: Long) {
        handler.removeCallbacks(timeoutRunnable)
        val delayMs = (targetElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
        handler.postAtTime(timeoutRunnable, SystemClock.uptimeMillis() + delayMs)
    }

    private fun formatDuration(totalSeconds: Int): String {
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return buildString {
            if (h > 0) append(LanguageUtils.getString(context, R.string.duration_hours_format, h))
            if (m > 0) append(LanguageUtils.getString(context, R.string.duration_minutes_format, m))
            if (s > 0 || isEmpty()) append(LanguageUtils.getString(context, R.string.duration_seconds_format, s))
        }
    }
}
