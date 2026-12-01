package com.tilixibiesi.bili

import com.tilixibiesi.data.VideoProgressStore
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog

import android.content.Context
import android.os.Handler

class BiliProgressSaver(
    private val context: Context,
    private val handler: Handler,
    private val positionProvider: () -> Int?,
    private val bvidProvider: () -> String?,
    private val playingProvider: () -> Boolean,
    private val intervalMs: Long = 2_000L
) {

    private var runnable: Runnable? = null

    fun start() {
        stop()
        val r = object : Runnable {
            override fun run() {
                if (playingProvider()) {
                    saveCurrent()
                    flush(sync = false)
                }
                handler.postDelayed(this, intervalMs)
            }
        }
        runnable = r
        handler.postDelayed(r, intervalMs)
    }

    fun stop() {
        runnable?.let { handler.removeCallbacks(it) }
        runnable = null
    }

    fun saveCurrent() {
        val position = positionProvider() ?: return
        val bvid = bvidProvider() ?: return
        if (position > 0) put(bvid, position)
    }

    fun put(bvid: String, position: Int) {
        VideoProgressStore.put(context, bvid, position)
    }

    fun load(bvid: String): Int =
        runCatching { VideoProgressStore.get(context, bvid) }.getOrDefault(0)

    fun remove(bvid: String) {
        VideoProgressStore.remove(context, bvid)
    }

    fun flush(sync: Boolean) {
        AppExecutors.io.execute {
            runCatching { VideoProgressStore.flush(context, sync) }
                .onFailure { AppLog.d("BiliProgressSaver", "播放进度落盘失败(sync=$sync): ${it.message}") }
        }
    }
}
