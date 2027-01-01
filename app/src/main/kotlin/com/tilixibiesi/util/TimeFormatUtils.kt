package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils

import android.content.Context

/** 播放进度与播放时长文案的统一格式化入口。 */
object TimeFormatUtils {

    /** 毫秒转 `mm:ss`，负值按 0 处理。 */
    fun formatPlaybackTime(ms: Int): String {
        val sec = (ms / 1000).coerceAtLeast(0)
        return String.format(java.util.Locale.ROOT, "%02d:%02d", sec / 60, sec % 60)
    }

    /**
     * 秒转「x 小时 y 分 z 秒」文案。
     * [alwaysIncludeSeconds] 为 false 时沿用定时提示的省略规则：已有小时/分钟则不再显示 0 秒。
     */
    fun formatDuration(
        seconds: Long,
        context: Context,
        alwaysIncludeSeconds: Boolean = true
    ): String {
        val h = seconds / 3600
        val m = (seconds % 3600) / 60
        val s = seconds % 60
        return buildString {
            if (h > 0) append(LanguageUtils.getString(context, R.string.duration_hours_format, h.toInt()))
            if (m > 0) append(LanguageUtils.getString(context, R.string.duration_minutes_format, m.toInt()))
            if (alwaysIncludeSeconds || s > 0 || isEmpty()) {
                append(LanguageUtils.getString(context, R.string.duration_seconds_format, s.toInt()))
            }
        }
    }
}
