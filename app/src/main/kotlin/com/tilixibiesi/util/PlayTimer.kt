package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * 「播放 xx 后停止」定时器。
 *
 * 调度方式是一次性绝对时刻唤醒，而不是每秒轮询：
 * 旧实现 `postDelayed(1000)` 每秒醒一次主线程来比对时间，一小时的定时器要醒 3600 次；
 * 进 Doze 或被系统推迟时，`postDelayed` 的延迟会被顺延，醒来还要再等下一轮，
 * 误差会累积到秒级。现在只排一个 `postAtTime` 到到期时刻，正常运行下单个定时器
 * 最多触发 2 次 Runnable（首次 + 极少数被提前唤醒后的一次补排）。
 */
class PlayTimer(
    private val context: Context,
    private val onTimeout: () -> Unit
) {

    private val handler = Handler(Looper.getMainLooper())

    /**
     * 用 [SystemClock.elapsedRealtime] 而不是墙上时钟：用户改系统时间或 NTP 校时
     * 会让 `currentTimeMillis` 跳变，定时器会提前或延后触发。
     *
     * 它包含深睡时间，所以「屏幕熄灭半小时后自动停止」的语义依然正确。
     *
     * ### 为什么调度要换算而不是直接用它
     * 本字段是 **elapsedRealtime** 基准，而 `Handler.postAtTime` 吃的是 **uptimeMillis**
     * （不含深睡）。两者不能混用，所以 [scheduleAt] 一律先算出"还剩多久"
     * （`endElapsedMs - elapsedRealtime()`），再叠加到当前 uptime 上。这样两条基准
     * 之间的差值关系始终成立，深睡期间被推迟的那部分会被"剩余时长变小"自然抵消；
     * 若剩余已经为负，消息会立刻触发，由 [timeoutRunnable] 的二次判定收尾。
     */
    private var endElapsedMs = 0L
    private var running = false

    /**
     * 到期判定与重新排程。同一个实例只存在一份，[cancel] 时按它移除回调。
     *
     * 必须再判一次时间：`postAtTime` 用的是 [SystemClock.uptimeMillis]，它不含深睡，
     * 系统唤醒/休眠切换时 Handler 可能提前把我们叫醒。提前到了就按剩余量补排到
     * 新的绝对时刻，绝不退回秒级轮询。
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
        // start() 里先 cancel 一次是"替换已有定时"，不该再吼一句"已取消"
        cancel(notify = false)
        running = true
        endElapsedMs = SystemClock.elapsedRealtime() + seconds * 1000L
        ToastUtils.show(
            context,
            LanguageUtils.getString(context, R.string.timer_start, formatDuration(seconds))
        )
        scheduleAt(endElapsedMs)
    }

    /**
     * 取消定时。
     *
     * @param notify 是否提示"已取消"。`start()` 内部的替换、到期自动结束、
     *   页面销毁时的清理都不该弹这句。
     */
    fun cancel(notify: Boolean = true) {
        handler.removeCallbacks(timeoutRunnable)
        if (running) {
            running = false
            if (notify) ToastUtils.show(context, LanguageUtils.getString(context, R.string.timer_cancel))
        }
    }

    /**
     * 把 [timeoutRunnable] 排到 [targetElapsedMs] 这个绝对时刻。
     *
     * `postAtTime` 吃的是 uptime 基准，所以要换算成
     * `uptimeMillis() + (targetElapsedMs - elapsedRealtime())`：两者差值即剩余时长，
     * 只有把「还剩多久」换成「到点时的 uptime」才能保证中途被打断后重排依然准确。
     */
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
