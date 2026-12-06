package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

class PlayTimer(
    private val context: Context,
    private val onTimeout: () -> Unit
) {

    private val handler = Handler(Looper.getMainLooper())
    private var runnable: Runnable? = null

    /**
     * 用 [SystemClock.elapsedRealtime] 而不是墙上时钟：用户改系统时间或 NTP 校时
     * 会让 `currentTimeMillis` 跳变，定时器会提前或延后触发。
     */
    private var endElapsedMs = 0L
    private var running = false

    fun start(seconds: Int) {
        // start() 里先 cancel 一次是"替换已有定时"，不该再吼一句"已取消"
        cancel(notify = false)
        running = true
        endElapsedMs = SystemClock.elapsedRealtime() + seconds * 1000L
        ToastUtils.show(
            context,
            LanguageUtils.getString(context, R.string.timer_start, formatDuration(seconds))
        )
        runnable = object : Runnable {
            override fun run() {
                if (SystemClock.elapsedRealtime() >= endElapsedMs) {
                    onTimeout()
                    ToastUtils.show(context, LanguageUtils.getString(context, R.string.timer_end))
                    cancel(notify = false)
                } else {
                    handler.postDelayed(this, 1000L)
                }
            }
        }
        handler.post(runnable!!)
    }

    /**
     * 取消定时。
     *
     * @param notify 是否提示"已取消"。`start()` 内部的替换、到期自动结束、
     *   页面销毁时的清理都不该弹这句。
     */
    fun cancel(notify: Boolean = true) {
        runnable?.let { handler.removeCallbacks(it) }
        runnable = null
        if (running) {
            running = false
            if (notify) ToastUtils.show(context, LanguageUtils.getString(context, R.string.timer_cancel))
        }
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
