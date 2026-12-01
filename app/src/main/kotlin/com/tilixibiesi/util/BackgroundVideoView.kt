package com.tilixibiesi.util

import android.content.Context
import android.media.MediaPlayer
import android.widget.VideoView

class BackgroundVideoView(context: Context) : VideoView(context) {

    companion object {
        private const val TAG = "BackgroundVideoView"
    }

    var sourcePath: String = ""
        private set

    var isActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyState()
        }

    private var prepared = false
    private var player: MediaPlayer? = null
    private var released = false

    fun bind(path: String) {
        sourcePath = path
        setOnPreparedListener { mp ->
            if (released) return@setOnPreparedListener
            prepared = true
            player = mp
            mp.isLooping = true
            applyState()
        }
        setOnErrorListener { _, _, _ -> true }
        setVideoPath(path)
    }

    private fun applyState() {
        if (released) return
        val mp = player
        if (isActive) {
            if (prepared && !isPlaying) {
                runCatching { start() }.onFailure { AppLog.d(TAG, "背景视频恢复播放失败: ${it.message}") }
            }
            runCatching { mp?.setVolume(1f, 1f) }
                .onFailure { AppLog.d(TAG, "背景视频恢复音量失败: ${it.message}") }
        } else {
            if (prepared && isPlaying) {
                runCatching { pause() }.onFailure { AppLog.d(TAG, "背景视频暂停失败: ${it.message}") }
            }
            runCatching { mp?.setVolume(0f, 0f) }
                .onFailure { AppLog.d(TAG, "背景视频静音失败: ${it.message}") }
        }
    }

    fun release() {
        released = true
        runCatching { player?.setVolume(0f, 0f) }
            .onFailure { AppLog.d(TAG, "释放时静音失败: ${it.message}") }
        runCatching { stopPlayback() }
            .onFailure { AppLog.d(TAG, "释放背景视频失败: ${it.message}") }
        player = null
        prepared = false
    }
}
