package com.tilixibiesi.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.widget.VideoView
import com.tilixibiesi.ui.widget.LiquidGlassLayout

class BackgroundVideoView(context: Context) : VideoView(context) {

    companion object {
        private const val TAG = "BackgroundVideoView"

        /** 首帧兜底图的最长边上限，避免 4K 视频帧长期占用大块内存。 */
        private const val MAX_POSTER_EDGE = 720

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

    private var prepared = false
    private var player: MediaPlayer? = null
    private var released = false

    private var poster: Bitmap? = null
    private var posterRequestId = 0
    private val mainHandler = Handler(Looper.getMainLooper())
    private val posterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val posterRect = RectF()

    fun bind(path: String) {
        val sameSource = sourcePath == path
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
        // 同一路径重复 bind 且已有可用首帧时不必重新解码。
        val existingPoster = poster
        if (!sameSource || existingPoster == null || existingPoster.isRecycled) {
            loadPoster(path)
        }
    }

    /**
     * 在后台取视频首帧作为软件绘制兜底。
     * VideoView 在软件 Canvas（液态玻璃重绘 backdrop 采样）下无法画出画面，
     * 因此需要一张静态 Bitmap 供 [draw] 使用，并在就绪时通知玻璃重新采样。
     */
    private fun loadPoster(path: String) {
        val requestId = ++posterRequestId
        runCatching {
            AppExecutors.io.execute {
                val frame = try {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(path)
                        runCatching {
                            retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        }.getOrNull() ?: runCatching { retriever.getFrameAtTime() }.getOrNull()
                    } finally {
                        bestEffort { retriever.release() }
                    }
                } catch (t: Throwable) {
                    AppLog.d(TAG, "读取背景视频首帧失败: ${t.message}")
                    null
                }

                val posterBitmap = frame?.let { bitmap ->
                    runCatching { downscalePoster(bitmap) }
                        .onFailure { AppLog.d(TAG, "背景视频首帧缩放失败: ${it.message}") }
                        .getOrElse {
                            runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
                            null
                        }
                }

                mainHandler.post {
                    if (released || requestId != posterRequestId) {
                        posterBitmap?.let { bmp ->
                            runCatching { if (!bmp.isRecycled) bmp.recycle() }
                        }
                        return@post
                    }
                    if (posterBitmap == null) return@post
                    val old = poster
                    poster = posterBitmap
                    old?.let { bmp ->
                        runCatching { if (!bmp.isRecycled) bmp.recycle() }
                    }
                    invalidate()
                    LiquidGlassLayout.notifyContentChanged()
                }
            }
        }.onFailure { AppLog.d(TAG, "提交背景视频首帧任务失败: ${it.message}") }
    }

    /** 最长边超过 [MAX_POSTER_EDGE] 时等比缩小，缩放后回收原图。 */
    private fun downscalePoster(source: Bitmap): Bitmap? {
        val longest = maxOf(source.width, source.height)
        if (longest <= MAX_POSTER_EDGE) return source
        val scale = MAX_POSTER_EDGE.toFloat() / longest
        val newWidth = (source.width * scale).toInt().coerceAtLeast(1)
        val newHeight = (source.height * scale).toInt().coerceAtLeast(1)
        val scaled: Bitmap? = Bitmap.createScaledBitmap(source, newWidth, newHeight, true)
        if (scaled !== source) {
            runCatching { if (!source.isRecycled) source.recycle() }
        }
        return scaled
    }

    /**
     * 硬件绘制走 SurfaceView 自己的视频表面；软件 Canvas（液态玻璃重绘 backdrop 采样）
     * 时画首帧兜底图。
     *
     * SurfaceView 会 `setWillNotDraw(true)`，软件路径下父容器可能直接走 [dispatchDraw]
     * 而不调用 [draw]，所以两处都接管才能保证采样一定拿到画面。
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
        posterRequestId++
        released = true
        mainHandler.removeCallbacksAndMessages(null)
        runCatching { player?.setVolume(0f, 0f) }
            .onFailure { AppLog.d(TAG, "释放时静音失败: ${it.message}") }
        runCatching { stopPlayback() }
            .onFailure { AppLog.d(TAG, "释放背景视频失败: ${it.message}") }
        player = null
        prepared = false
        val old = poster
        poster = null
        runCatching { if (old != null && !old.isRecycled) old.recycle() }
    }
}
