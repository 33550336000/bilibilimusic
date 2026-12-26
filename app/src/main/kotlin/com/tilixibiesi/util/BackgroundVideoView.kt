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
 * 背景视频层。
 *
 * 用 [TextureView] 显示视频：像素合成进普通 View 树，硬件 Canvas 下正常播放；
 * 同时借助 [TextureView.getBitmap] 在 [onSurfaceTextureUpdated] 里逐帧抓取当前
 * 显示帧，供液态玻璃的软件 Canvas 采样路径使用。
 *
 * 为什么不用 VideoView（SurfaceView）：它的画面在独立硬件 Surface 上，玻璃用
 * 软件 Canvas 重采样时画不出视频，只能靠一张静态首帧兜底，表现为"玻璃里视频
 * 停在第一帧"。之前用 MediaMetadataRetriever 按时间抓帧要每秒 seek+解码一次，
 * 5 秒才更新一帧。TextureView.getBitmap 是直接拷贝已渲染的帧，跟随屏幕刷新率，
 * 单次几毫秒，且拿到的就是当前显示帧，不会和播放进度错位。
 *
 * 结构（[FrameLayout] 容器）：
 * - [textureView]：硬件 Canvas 下显示视频；
 * - [fallbackView]：叠在 textureView 之上，硬件 Canvas 下透明不画，软件 Canvas
 *   （玻璃采样）下画 [frame]。TextureView.draw 是 final 不能覆写，所以用独立子 View
 *   接管软件绘制路径。
 */
class BackgroundVideoView(context: Context) : FrameLayout(context) {

    companion object {
        private const val TAG = "BackgroundVideoView"

        /** 首帧尚未就绪时软件绘制用的暗中性底色（与 BackgroundHelper 保持一致）。 */
        private const val PLACEHOLDER_COLOR = 0xFF0B0D12.toInt()

        /**
         * 当前是否存在已挂载的视频背景层（静态心跳与视频逐帧心跳互斥）。
         *
         * 由 [onAttachedToWindow] / [onDetachedFromWindow] 维护；卸载时归 false，
         * 确保换回静态图片背景后 [LiquidGlassLayout] 立即恢复静态心跳。
         */
        @Volatile
        var isMounted: Boolean = false
            private set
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
    // 匿名 fallbackView / surfaceTextureListener 会跨类访问，保持 internal 避免新增 SyntheticAccessor。
    internal val framePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    internal val frameRect = RectF()

    /** 与 TextureView 同尺寸的软件兜底帧，getBitmap 复用它，避免每帧分配。 */
    internal var frame: Bitmap? = null
    /** 单一节流时钟（uptimeMillis），抓帧与玻璃通知共用，杜绝相位漂移。 */
    private var lastCaptureMs = 0L
    private val mainHandler = Handler(Looper.getMainLooper())

    internal var surface: Surface? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    internal var released = false

    /** 软件 Canvas（玻璃采样）下画当前帧；硬件 Canvas 下完全透明，让视频透出来。 */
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
        // fallbackView 必须叠在 textureView 之上：软件采样时它要盖住 TextureView
        // 在软件 Canvas 下可能画出的空白/黑块。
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        isMounted = true
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        isMounted = false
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

    /**
     * 从 TextureView 当前帧抓图更新 [frame]，并通知玻璃重采背景。
     *
     * 抓帧与玻璃通知由这一个方法、这一个 [SystemClock.uptimeMillis] 时钟节流：
     * 之前玻璃侧还有第二重独立节流，两次 post 之间的相位漂移会周期性吞掉整次
     * 重采，导致视频在动而玻璃隔帧跳变。
     */
    internal fun captureFrame() {
        val bmp = frame
        if (bmp == null || bmp.isRecycled || released) return
        val now = SystemClock.uptimeMillis()
        // 每次读取设置，改档后下一帧立即生效，无需重启视频或通知。
        val intervalMs = SpUtils.glassFrameIntervalMs(context)
        if (now - lastCaptureMs < intervalMs) return
        lastCaptureMs = now
        // TextureView.getBitmap(Bitmap) 返回写入的 Bitmap（失败为 null）；
        // 当传入 bitmap 尺寸不足时它会另建一张返回，这里同步更新引用。
        // SDK 37 的注解是 @NonNull，但运行时仍可能失败返回 null，
        // 显式按可空类型接收以保留判空（否则 SENSELESS_COMPARISON）。
        val captured: Bitmap? = textureView.getBitmap(bmp)
        if (captured != null) {
            if (captured !== bmp) frame = captured
            mainHandler.post {
                if (released) return@post
                fallbackView.invalidate()
                // 一次抓帧对应一次玻璃重采通知，不再有第二重节流。
                LiquidGlassLayout.notifyVideoFrameChanged()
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
