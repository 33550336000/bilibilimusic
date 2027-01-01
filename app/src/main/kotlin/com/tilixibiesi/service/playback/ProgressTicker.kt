package com.tilixibiesi.service.playback

import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.PlaybackStatsWriter

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.SystemClock

/**
 * 每秒一次的进度 tick：广播、媒体会话上报、播放时长统计。
 *
 * 按 [TICK_INTERVAL_MS] 以 `postAtTime` 绝对时刻调度，避免固定延迟累积漂移；
 * 若上一轮已超时则以当前时间为基准重排，不补发连帧。
 * 统计只计入两轮间正向推进的秒数：换歌或往回拖超过 [SEEK_BACK_TOLERANCE_MS] 时重建基准。
 * 调用顺序：广播 → 会话同步 → 统计 → [State.onTick]。
 */
class ProgressTicker(
    private val context: Context,
    private val handler: Handler,
    private val state: State,
    private val collectStats: Boolean = true
) {


    interface State {

        fun isPlaying(): Boolean


        fun positionMs(): Long


        fun durationMs(): Long


        fun trackKey(): String?


        fun onTick(positionMs: Long, durationMs: Long)


        fun shouldBroadcast(): Boolean


        fun broadcast(positionMs: Long, durationMs: Long)


        fun syncSession(positionMs: Long)
    }

    private companion object {
        const val TAG = "ProgressTicker"

        const val TICK_INTERVAL_MS = 1000L


        const val SEEK_BACK_TOLERANCE_MS = 2_000L
    }

    private var runnable: Runnable? = null


    private var statsTrack: String? = null
    private var lastStatsPositionMs = 0L

    fun start() {
        stop()
        var tickPhase = SystemClock.uptimeMillis()

        val r = object : Runnable {
            override fun run() {
                try {
                    tick()
                } catch (e: IllegalStateException) {
                    AppLog.d(TAG, "进度轮询时播放器状态异常: ${e.message}")
                } finally {
                    tickPhase += TICK_INTERVAL_MS
                    val delayMs = tickPhase - SystemClock.uptimeMillis()
                    if (delayMs > 0L) {
                        handler.postAtTime(this, tickPhase)
                    } else {
                        tickPhase = SystemClock.uptimeMillis() + TICK_INTERVAL_MS
                        handler.postAtTime(this, tickPhase)
                    }
                }
            }
        }
        runnable = r
        handler.post(r)
    }

    fun stop() {
        runnable?.let { handler.removeCallbacks(it) }
        runnable = null
        statsTrack = null
    }

    private fun tick() {
        if (!state.isPlaying()) return
        val current = state.positionMs()
        val duration = state.durationMs()

        if (state.shouldBroadcast()) state.broadcast(current, duration)
        state.syncSession(current)

        if (collectStats) accumulate(current)
        state.onTick(current, duration)
    }

    private fun accumulate(current: Long) {
        val track = state.trackKey()
        if (track == null) {
            statsTrack = null
            return
        }
        if (track != statsTrack) {
            statsTrack = track
            lastStatsPositionMs = current
            return
        }
        val advance = current - lastStatsPositionMs
        if (advance > 0L) {
            val seconds = advance / 1000L
            if (seconds > 0L) {
                PlaybackStatsWriter.addSeconds(track, seconds)
                lastStatsPositionMs += seconds * 1000L
            }
        } else if (advance < -SEEK_BACK_TOLERANCE_MS) {

            lastStatsPositionMs = current
        }
    }
}
