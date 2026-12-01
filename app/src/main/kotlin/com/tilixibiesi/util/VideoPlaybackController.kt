package com.tilixibiesi.util

object VideoPlaybackController {

    private const val TAG = "VideoPlaybackController"

    interface Target {
        fun isPlaying(): Boolean
        fun pause()
        fun resume()
        fun switchPrevious() {}
        fun switchNext() {}
        fun getPosition(): Int = 0
        fun getDuration(): Int = 0
        fun seekTo(positionMs: Int) {}
    }

    @Volatile
    private var target: Target? = null

    @Synchronized
    fun attach(t: Target) {
        target = t
    }

    @Synchronized
    fun detach(t: Target) {
        if (target === t) target = null
    }

    fun isAttached(): Boolean = target != null

    fun pause() {
        runCatching { target?.pause() }
            .onFailure { AppLog.d(TAG, "暂停视频失败: ${it.message}") }
    }

    fun resume() {
        runCatching { target?.resume() }
            .onFailure { AppLog.d(TAG, "恢复视频失败: ${it.message}") }
    }

    fun isPlaying(): Boolean = runCatching { target?.isPlaying() == true }.getOrDefault(false)

    fun switchPrevious() {
        runCatching { target?.switchPrevious() }
            .onFailure { AppLog.d(TAG, "切上一个视频失败: ${it.message}") }
    }

    fun switchNext() {
        runCatching { target?.switchNext() }
            .onFailure { AppLog.d(TAG, "切下一个视频失败: ${it.message}") }
    }

    fun getPosition(): Int = runCatching { target?.getPosition() ?: 0 }.getOrDefault(0)

    fun getDuration(): Int = runCatching { target?.getDuration() ?: 0 }.getOrDefault(0)

    fun seekTo(positionMs: Int) {
        runCatching { target?.seekTo(positionMs) }
            .onFailure { AppLog.d(TAG, "视频跳转失败(${positionMs}ms): ${it.message}") }
    }
}
