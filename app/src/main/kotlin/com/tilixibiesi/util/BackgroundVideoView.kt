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
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.ui.widget.LiquidGlassLayout

/**
 * 背景视频层：[textureView] 在硬件 Canvas 下播放视频；[fallbackView] 叠在其上，
 * 仅在软件 Canvas（[LiquidGlassLayout] 采样）下画 [frame]，硬件 Canvas 下透明。
 * [onSurfaceTextureUpdated] 调 [captureFrame] 用 [TextureView.getBitmap] 抓当前帧
 * 供玻璃采样，并通知 [LiquidGlassLayout.notifyContentChanged]。
 */
class BackgroundVideoView(context: Context) : FrameLayout(context) {

    companion object {
        private const val TAG = "BackgroundVideoView"

        /** 首帧尚未就绪时软件绘制用的暗中性底色（与 BackgroundHelper 保持一致）。 */
        private const val PLACEHOLDER_COLOR = 0xFF0B0D12.toInt()
    }

    var sourcePath: String = ""
        private set

    var isActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyState()
        }

    private val textureView = TextureView(context)
    // 匿名内部类会跨类访问，保持 internal 避免新增 SyntheticAccessor。
    internal val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    internal val frameRect = RectF()

    /** 与 TextureView 同尺寸的软件兜底帧，getBitmap 复用它，避免每帧分配。 */
    internal var frame: Bitmap? = null
    /** 抓帧与玻璃通知共用的节流时钟（uptimeMillis），避免相位漂移。 */
    private var lastCaptureMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    internal var surface: Surface? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    internal var released = false

    /** 软件 Canvas 下画 [frame]；硬件 Canvas 下透明让视频透出来。 */
    private val fallbackView = object : View(context) {
        override fun onDraw(canvas: Canvas) {
            if (canvas.isHardwareAccelerated) return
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
    }

    init {
            // 必须叠在 textureView 之上，盖住软件绘制时 TextureView 可能的空白/黑块。
        addView(
            textureView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            fallbackView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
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
    internal fun ensureFrame(w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        val old = frame
        if (old != null && !old.isRecycled && old.width == w && old.height == h) return
        old?.let { bestEffort { if (!it.isRecycled) it.recycle() } }
        frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    }

    internal fun preparePlayer() {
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
            bestEffort { mp.release() }
            AppLog.d(TAG, "背景视频准备失败: ${t.message}")
        }
    }

    internal fun releasePlayer() {
        prepared = false
        val mp = player
        bestEffort { mp?.stop() }
        bestEffort { mp?.release() }
        player = null
    }

    internal fun applyState() {
        if (released) return
        val mp = player
        if (isActive) {
            if (prepared && mp != null && !mp.isPlaying) {
                runCatching { mp.start() }
                    .onFailure { AppLog.d(TAG, "背景视频恢复播放失败: ${it.message}") }
            }
        } else {
            if (prepared && mp != null && mp.isPlaying) {
                runCatching { mp.pause() }
                    .onFailure { AppLog.d(TAG, "背景视频暂停失败: ${it.message}") }
            }
        }
    }

    /** 抓当前帧更新 [frame] 并通知玻璃重采；抓帧与通知共用 [lastCaptureMs] 单一节流时钟。 */
    internal fun captureFrame() {
        val bmp = frame
        if (bmp == null || bmp.isRecycled || released) return
        val now = SystemClock.uptimeMillis()
            // 每次读取设置，改档后下一帧立即生效。
        val intervalMs = SpUtils.glassFrameIntervalMs(context)
        if (now - lastCaptureMs < intervalMs) return
        lastCaptureMs = now
        // getBitmap(Bitmap) 失败返回 null，尺寸不足时会另建一张返回，需同步更新 [frame] 引用。
        val captured: Bitmap? = textureView.getBitmap(bmp)
        if (captured != null) {
            if (captured !== bmp) frame = captured
            mainHandler.post {
                if (released) return@post
                fallbackView.invalidate()
                LiquidGlassLayout.notifyContentChanged()
            }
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
