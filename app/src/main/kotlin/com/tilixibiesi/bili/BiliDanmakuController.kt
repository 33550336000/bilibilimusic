package com.tilixibiesi.bili

import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.ui.widget.DanmakuView
import com.tilixibiesi.util.AppExecutors

import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.view.View
import android.widget.ImageButton

class BiliDanmakuController(
    private val context: Context,
    private val handler: Handler,
    private val positionProvider: () -> Int?,
    private val syncAllowedProvider: () -> Boolean,
    private val requestIdProvider: () -> Int,
    private val onToggle: (Boolean) -> Unit = {}
) {

    companion object {
        private const val SYNC_INTERVAL_MS = 50L

        private const val COLOR_ENABLED = "#2196F3"
    }

    var view: DanmakuView? = null

    private var toggleButton: ImageButton? = null
    private var requestId = 0
    private var request: BiliDanmakuLoader.Request? = null
    private var syncRunnable: Runnable? = null
    private var cid: Long = 0L
    private var hasData = false
    private var hostVisible = true

    var enabled: Boolean = true
        private set

    fun attach(danmakuView: DanmakuView?, danmakuToggleBtn: ImageButton?) {
        view = danmakuView
        toggleButton = danmakuToggleBtn
        enabled = SpUtils.isDanmakuEnabled(context)
        applyVisibility()
        toggleButton?.setColorFilter(if (enabled) Color.parseColor(COLOR_ENABLED) else Color.WHITE)
        danmakuToggleBtn?.setOnClickListener {
            setEnabled(!enabled)
            onToggle(enabled)
        }
    }

    fun setEnabled(value: Boolean) {
        if (value == enabled) return
        enabled = value
        SpUtils.setDanmakuEnabled(context, value)
        applyVisibility()
        toggleButton?.setColorFilter(if (value) Color.parseColor(COLOR_ENABLED) else Color.WHITE)
        if (!value) {
            view?.stop()
            view?.clear()
            return
        }
        val target = view ?: return
        if (cid > 0 && !hasData) {
            load(cid, SpUtils.getBiliCookie(context), requestIdProvider())
            return
        }
        val expectedCid = cid
        target.post {
            // post 出去的这一帧可能迟到：期间可能已经切歌（cid 变了 / 被 reset 清成 0），
            // 那时再 start() 会把上一支视频的弹幕叠到新画面上。
            if (expectedCid != cid) return@post
            target.seek((positionProvider() ?: 0).toLong())
            target.start()
            if (!syncAllowedProvider()) target.setPaused(true)
        }
    }

    private fun applyVisibility() {
        view?.visibility = if (enabled) View.VISIBLE else View.GONE
    }

    fun load(cid: Long, cookie: String, playRequestId: Int) {
        val target = view ?: return
        val myId = ++requestId
        this.cid = cid
        hasData = false
        target.clear()
        if (!enabled) return
        cancelRequest()
        val pending = BiliDanmakuLoader.Request()
        request = pending
        AppExecutors.io.execute {
            val items = BiliDanmakuLoader.fetch(cid, cookie, pending)
            handler.post {
                if (request === pending) request = null
                if (myId != requestId) return@post
                if (playRequestId != requestIdProvider()) return@post
                if (pending.cancelled) return@post
                if (items == null) {
                    hasData = false
                    return@post
                }
                target.setData(items)
                hasData = true
                if (!enabled) return@post
                target.seek((positionProvider() ?: 0).toLong())
                target.start()
            }
        }
    }

    private fun cancelRequest() {
        request?.cancel()
        request = null
    }

    fun startSync() {
        stopSync()
        val r = object : Runnable {
            override fun run() {
                // 播放器可能短暂为空（切歌时 stopPlaybackAndClear 会先置空再重建）。
                // 这里只是本轮跳过，循环本身必须继续，否则同步会永久停摆，
                // 只能等下一次 startSync() 偶然把它救回来。
                val pos = positionProvider()
                if (pos != null && syncAllowedProvider()) view?.updatePosition(pos.toLong())
                handler.postDelayed(this, SYNC_INTERVAL_MS)
            }
        }
        syncRunnable = r
        handler.postDelayed(r, SYNC_INTERVAL_MS)
    }

    fun stopSync() {
        syncRunnable?.let { handler.removeCallbacks(it) }
        syncRunnable = null
    }

    fun syncTo(posMs: Int) {
        view?.updatePosition(posMs.toLong())
    }

    fun seekTo(posMs: Long) {
        view?.seek(posMs)
    }

    fun setPlaybackSpeed(speed: Float) {
        view?.setPlaybackSpeed(speed)
    }

    fun onHostPause() {
        hostVisible = false
        if (positionProvider() == null) return
        view?.setPaused(true)
    }

    fun onHostResume() {
        hostVisible = true
        val pos = positionProvider() ?: return
        view?.setPaused(!syncAllowedProvider() || pos < 0)
    }

    fun onPlaybackPaused() {
        view?.setPaused(true)
    }

    fun onPlaybackResumed(positionMs: Int) {
        view?.updatePosition(positionMs.toLong())
        view?.setPaused(false)
    }

    fun resumeIfPlaying() {
        if (hostVisible && syncAllowedProvider()) view?.setPaused(false)
    }

    fun reset() {
        requestId++
        cancelRequest()
        hasData = false
        cid = 0L
        stopSync()
        view?.stop()
        view?.clear()
    }
}
