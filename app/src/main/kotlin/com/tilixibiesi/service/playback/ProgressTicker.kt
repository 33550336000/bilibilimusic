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
 * ### 为什么单独一个类
 * 这段循环有三个互相独立的副作用（发广播、更新会话、累计统计），却共享同一份
 * "上一次的进度"状态。留在服务里时，它和服务里另外十几个方法抢同一个
 * `progressUpdateRunnable` 字段，谁在什么时候启动/停止都不直观。
 *
 * ### 为什么用 `postAtTime` 而不是 `postDelayed(1000)`
 * 固定延迟会随每轮执行耗时累积漂移（跑一小时能偏出好几秒，进度条会跳帧）。
 * 这里保存"下一次应触发的绝对时刻"，每轮加 [TICK_INTERVAL_MS] 后用 `postAtTime`
 * 按绝对时间调度；若上一轮已超时（后台被冻结、系统卡顿），就重新以当前时间为
 * 基准，避免连发一串补帧。
 *
 * ### 统计口径
 * 只把"两轮之间**正向**推进的秒数"计入播放时长：
 * - 换歌（track 变了）重新建基准，不计入；
 * - 用户往回拖超过 [SEEK_BACK_TOLERANCE_MS] 重新建基准，不计入。
 * 这样拖动进度条不会被算成播放时长。
 */
class ProgressTicker(
    private val context: Context,
    private val handler: Handler,
    private val state: State,
    private val collectStats: Boolean = true
) {

    /**
     * 宿主提供的读取接口。
     *
     * 全部是函数而非属性：tick 每秒跑一次，宿主可能正处于"播放器已释放但状态还没
     * 落地"的瞬间，读取必须能安全返回默认值。
     */
    interface State {
        /** 是否真的在播。false 时本轮不做任何副作用。 */
        fun isPlaying(): Boolean

        /** 当前进度（毫秒）；不可读时返回 0。 */
        fun positionMs(): Long

        /** 总时长（毫秒）；不可读时返回 0。 */
        fun durationMs(): Long

        /** 用于统计的曲目标识（原始名优先）；null 表示不计。 */
        fun trackKey(): String?

        /** 用于让通知跟着歌词走。 */
        fun onTick(positionMs: Long, durationMs: Long)

        /** 是否应该向 UI 广播（App 不在前台时不广播，避免无谓唤醒）。 */
        fun shouldBroadcast(): Boolean

        /** 是否该把进度同步到媒体会话。 */
        fun shouldSyncSession(): Boolean

        /** 发一帧 UI 广播。 */
        fun broadcast(positionMs: Long, durationMs: Long)

        /** 把进度同步到媒体会话。 */
        fun syncSession(positionMs: Long)
    }

    private companion object {
        const val TAG = "ProgressTicker"

        const val TICK_INTERVAL_MS = 1000L

        /** 往回拖超过这个量就认为是 seek，不是继续播放。 */
        const val SEEK_BACK_TOLERANCE_MS = 2_000L
    }

    private var runnable: Runnable? = null

    /** 统计基准。因为 tick 循环跨"换歌"，所以由本类持有而非每轮局部变量。 */
    private var statsTrack: String? = null
    private var lastStatsPositionMs = 0L

    val isRunning: Boolean
        get() = runnable != null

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
        if (state.shouldSyncSession()) state.syncSession(current)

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
            // 用户往回拖：重建基准，不把倒退当成"播了 0 秒"
            lastStatsPositionMs = current
        }
    }
}
