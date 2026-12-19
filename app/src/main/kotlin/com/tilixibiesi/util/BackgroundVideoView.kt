package com.tilixibiesi.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.os.Handler
import android.os.Looper
import android.widget.VideoView
import com.tilixibiesi.ui.widget.LiquidGlassLayout

/**
 * 背景视频层。
 *
 * VideoView 基于 SurfaceView，视频画面在独立硬件 Surface 上；液态玻璃用软件
 * Canvas（`Canvas(bitmap)`）采样背景时画不出视频，只能靠 [draw]/[dispatchDraw]
 * 里的 [poster] 兜底。原来的 poster 只在 bind 时抓一次首帧，于是玻璃里的视频
 * 永远停在第一帧。
 *
 * 这里在视频播放期间周期性用 [MediaMetadataRetriever] 按当前播放位置抓帧更新
 * poster，抓到后 invalidate + [LiquidGlassLayout.notifyContentChanged]，玻璃重采
 * 就能拿到动态画面。用户看到的视频仍由 SurfaceView 硬件播放，流畅度不受影响；
 * 抓帧在 IO 线程做并节流到约 10fps，避免阻塞主线程。
 */
class BackgroundVideoView(context: Context) : VideoView(context) {

    companion object {
        private const val TAG = "BackgroundVideoView"

        /** 兜底帧最长边上限，避免大图长期占用多块内存。 */
        private const val MAX_POSTER_EDGE = 720

        /** 首帧尚未就绪时软件绘制用的暗中性底色（与 BackgroundHelper 保持一致）。 */
        private const val PLACEHOLDER_COLOR = 0xFF0B0D12.toInt()

        /** 抓帧节流：约 10fps。getFrameAtTime 开销较大，不宜每帧都抓。 */
        private const val CAPTURE_INTERVAL_MS = 100L
    }

    var sourcePath: String = ""
        private set

    var isActive: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            applyState()
        }

    private var retriever: MediaMetadataRetriever? = null
    private var poster: Bitmap? = null
    private val posterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val posterRect = RectF()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var released = false
    private var capturing = false
    private var lastCaptureMs = 0L

    /** 周期性抓帧：IO 线程抓，调度回主线程排下一次。 */
    private val captureRunnable = object : Runnable {
        override fun run() {
            if (!capturing || released) return
            AppExecutors.io.execute {
                captureCurrentFrame()
                mainHandler.post {
                    if (capturing && !released) mainHandler.postDelayed(this, CAPTURE_INTERVAL_MS)
                }
            }
        }
    }

    fun bind(path: String) {
        sourcePath = path
        setOnPreparedListener { mp ->
            if (released) return@setOnPreparedListener
            mp.isLooping = true
            mp.setVolume(0f, 0f)
            applyState()
            startCapture()
        }
        setOnErrorListener { _, _, _ -> true }
        setVideoPath(path)
        initRetriever(path)
        captureFrameAt(0L)
    }

    private fun initRetriever(path: String) {
        retriever?.let { bestEffort { it.release() } }
        retriever = try {
            MediaMetadataRetriever().apply { setDataSource(path) }
        } catch (t: Throwable) {
            AppLog.d(TAG, "初始化抓帧器失败: ${t.message}")
            null
        }
    }

    private fun startCapture() {
        if (capturing || released) return
        capturing = true
        mainHandler.removeCallbacks(captureRunnable)
        mainHandler.post(captureRunnable)
    }

    private fun stopCapture() {
        capturing = false
        mainHandler.removeCallbacks(captureRunnable)
    }

    // 匿名 Runnable / IO lambda 会跨类访问，保持 internal 避免 SyntheticAccessor。
    internal fun captureCurrentFrame() {
        val now = System.currentTimeMillis()
        if (now - lastCaptureMs < CAPTURE_INTERVAL_MS) return
        lastCaptureMs = now
        val posMs = runCatching { currentPosition }.getOrDefault(0)
        captureFrameAt(posMs.toLong() * 1000L)
    }

    /** 抓指定时间点的帧，缩放后更新 poster 并通知玻璃重采。 */
    private fun captureFrameAt(timeUs: Long) {
        val r = retriever ?: return
        val frame = runCatching {
            r.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        }.onFailure { AppLog.d(TAG, "抓帧失败: ${it.message}") }.getOrNull() ?: return
        val scaled = runCatching { downscalePoster(frame) }.getOrElse {
            bestEffort { if (!frame.isRecycled) frame.recycle() }
            null
        } ?: return
        mainHandler.post {
            if (released) {
                bestEffort { if (!scaled.isRecycled) scaled.recycle() }
                return@post
            }
            val old = poster
            poster = scaled
            old?.let { bestEffort { if (!it.isRecycled) it.recycle() } }
            invalidate()
            LiquidGlassLayout.notifyContentChanged()
        }
    }

    /** 最长边超过 [MAX_POSTER_EDGE] 时等比缩小，缩放后回收原图。 */
    private fun downscalePoster(source: Bitmap): Bitmap {
        val longest = maxOf(source.width, source.height)
        if (longest <= MAX_POSTER_EDGE) return source
        val scale = MAX_POSTER_EDGE.toFloat() / longest
        val newWidth = (source.width * scale).toInt().coerceAtLeast(1)
        val newHeight = (source.height * scale).toInt().coerceAtLeast(1)
        val scaled = Bitmap.createScaledBitmap(source, newWidth, newHeight, true)
        if (scaled !== source) {
            bestEffort { if (!source.isRecycled) source.recycle() }
        }
        return scaled
    }

    private fun applyState() {
        if (released) return
        if (isActive) {
            if (!isPlaying) {
                runCatching { start() }.onFailure { AppLog.d(TAG, "背景视频恢复播放失败: ${it.message}") }
            }
            // 从暂停恢复时把抓帧循环重新拉起来。
            startCapture()
        } else {
            stopCapture()
            if (isPlaying) {
                runCatching { pause() }.onFailure { AppLog.d(TAG, "背景视频暂停失败: ${it.message}") }
            }
        }
    }

    /**
     * SurfaceView 在软件 Canvas（液态玻璃重绘 backdrop 采样）下画不出画面，
     * 用 poster 兜底；`setWillNotDraw(true)` 时父容器可能走 dispatchDraw 而不调
     * draw，所以两处都接管。
     */
    override fun draw(canvas: Canvas) {
        if (canvas.isHardwareAccelerated) {
            super.draw(canvas)
            return
        }
        drawPoster(canvas)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (canvas.isHardwareAccelerated) {
            super.dispatchDraw(canvas)
            return
        }
        drawPoster(canvas)
    }

    private fun drawPoster(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        val bmp = poster
        if (bmp != null && !bmp.isRecycled) {
            posterRect.set(0f, 0f, w.toFloat(), h.toFloat())
            canvas.drawBitmap(bmp, null, posterRect, posterPaint)
        } else {
            canvas.drawColor(PLACEHOLDER_COLOR)
        }
    }

    fun release() {
        released = true
        stopCapture()
        mainHandler.removeCallbacksAndMessages(null)
        retriever?.let { bestEffort { it.release() } }
        retriever = null
        val old = poster
        poster = null
        bestEffort { if (old != null && !old.isRecycled) old.recycle() }
    }
}
