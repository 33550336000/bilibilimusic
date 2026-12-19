package com.tilixibiesi.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.Surface
import android.view.TextureView
import com.tilixibiesi.ui.widget.LiquidGlassLayout

/**
 * 背景视频层。
 *
 * 用 [TextureView] 而不是 VideoView（SurfaceView）：SurfaceView 的像素在独立硬件
 * Surface 上，液态玻璃用软件 Canvas（`Canvas(bitmap)`）重采样背景时画不出视频，
 * 只能拿到一张静态首帧，表现为"玻璃里视频永远停在第一帧"。
 * TextureView 既把视频合成进普通 View 树（用户看到的画面不变），又能通过
 * [getBitmap] 逐帧抓取当前画面，喂给下面的软件兜底绘制。
 *
 * 两条绘制路径：
 * - 硬件 Canvas：走 TextureView 默认实现，正常显示视频；
 * - 软件 Canvas（玻璃采样）：画 [frame]，它由 [captureFrame] 周期性从视频当前帧刷新。
 *
 * 抓帧节流到约 25fps（[CAPTURE_INTERVAL_MS]），避免每帧 getBitmap + 全局通知玻璃
 * 带来卡顿。
 */
class BackgroundVideoView(context: Context) : TextureView(context) {

    companion object {
        private const val TAG = "BackgroundVideoView"

        /** 首帧尚未就绪时软件绘制用的暗中性底色（与 BackgroundHelper 保持一致）。 */
        private const val PLACEHOLDER_COLOR = 0xFF0B0D12.toInt()

        /** 抓帧节流：约 25fps。 */
        private const val CAPTURE_INTERVAL_MS = 40L
    }

    var sourcePath: String = ""
        private set

    var isActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyState()
        }

    private var surface: Surface? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    private var released = false

    /** 与 TextureView 同尺寸的软件兜底帧，getBitmap 直接复用它，避免每帧分配。 */
    private var frame: Bitmap? = null
    private val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val frameRect = RectF()
    private var lastCaptureMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        surfaceTextureListener = object : SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                if (released) return
                surface = Surface(st)
                ensureFrame(w, h)
                preparePlayer()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                ensureFrame(w, h)
            }

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                releasePlayer()
                surface?.release()
                surface = null
                return true
            }

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                captureFrame()
            }
        }
    }

    fun bind(path: String) {
        sourcePath = path
        if (surface != null) preparePlayer()
    }

    /** getBitmap(Bitmap) 要求目标不小于 TextureView 尺寸，这里按 View 实际尺寸建帧。 */
    private fun ensureFrame(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val old = frame
        if (old != null && !old.isRecycled && old.width == w && old.height == h) return
        old?.let { bestEffort { if (!it.isRecycled) it.recycle() } }
        frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    private fun preparePlayer() {
        val s = surface ?: return
        val path = sourcePath
        if (path.isEmpty() || released) return
        releasePlayer()
        val mp = MediaPlayer()
        try {
            mp.setDataSource(path)
            mp.setSurface(s)
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            mp.setOnPreparedListener {
                if (released) return@setOnPreparedListener
                prepared = true
                player = mp
                applyState()
            }
            mp.setOnErrorListener { _, _, _ -> true }
            mp.prepareAsync()
        } catch (t: Throwable) {
            runCatching { mp.release() }
            AppLog.d(TAG, "背景视频准备失败: ${t.message}")
        }
    }

    private fun releasePlayer() {
        prepared = false
        val mp = player
        runCatching { mp?.stop() }
        runCatching { mp?.release() }
        player = null
    }

    private fun applyState() {
        if (released) return
        val mp = player
        if (isActive) {
            if (prepared && mp != null && !mp.isPlaying) {
                runCatching { mp.start() }
                    .onFailure { AppLog.d(TAG, "背景视频恢复播放失败: ${it.message}") }
            }
            runCatching { mp?.setVolume(1f, 1f) }
                .onFailure { AppLog.d(TAG, "背景视频恢复音量失败: ${it.message}") }
        } else {
            if (prepared && mp != null && mp.isPlaying) {
                runCatching { mp.pause() }
                    .onFailure { AppLog.d(TAG, "背景视频暂停失败: ${it.message}") }
            }
            runCatching { mp?.setVolume(0f, 0f) }
                .onFailure { AppLog.d(TAG, "背景视频静音失败: ${it.message}") }
        }
    }

    /** 从 TextureView 当前帧抓图更新 [frame]，并通知玻璃重采背景。 */
    private fun captureFrame() {
        val bmp = frame
        if (bmp == null || bmp.isRecycled || released) return
        val now = System.currentTimeMillis()
        if (now - lastCaptureMs < CAPTURE_INTERVAL_MS) return
        lastCaptureMs = now
        // TextureView.getBitmap(Bitmap) 返回写入的 Bitmap（失败为 null）；
        // 当传入 bitmap 尺寸不足时它会另建一张返回，这里同步更新引用。
        val captured = getBitmap(bmp)
        if (captured != null) {
            if (captured !== bmp) frame = captured
            mainHandler.post {
                if (released) return@post
                invalidate()
                LiquidGlassLayout.notifyContentChanged()
            }
        }
    }

    /**
     * 硬件 Canvas 走 TextureView 默认实现显示视频；软件 Canvas（玻璃采样）画兜底帧。
     *
     * TextureView 在软件 Canvas 上画不出视频内容，所以这里必须自己画 [frame]，
     * 否则玻璃采样到的背景是空的。
     */
    override fun draw(canvas: Canvas) {
        if (canvas.isHardwareAccelerated) {
            super.draw(canvas)
            return
        }
        drawFrame(canvas)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (canvas.isHardwareAccelerated) {
            super.dispatchDraw(canvas)
            return
        }
        drawFrame(canvas)
    }

    private fun drawFrame(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val bmp = frame
        if (bmp != null && !bmp.isRecycled) {
            frameRect.set(0f, 0f, w.toFloat(), h.toFloat())
            canvas.drawBitmap(bmp, null, frameRect, framePaint)
        } else {
            canvas.drawColor(PLACEHOLDER_COLOR)
        }
    }

    fun release() {
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        releasePlayer()
        surface?.release()
        surface = null
        val old = frame
        frame = null
        bestEffort { if (old != null && !old.isRecycled) old.recycle() }
    }
}
