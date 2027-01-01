package com.tilixibiesi.ui.widget

import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.BackgroundVideoView
import com.tilixibiesi.util.bestEffort

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout

import kotlin.math.abs

import java.util.Collections
import java.util.WeakHashMap

/**
 * 「液态玻璃」容器：把下层内容模糊、折射后画成圆角玻璃，盖在自己的子 View 之下。
 *
 * 渲染链路：[refreshBackdropIfNeeded] 按坐标换算把 [backdropSource] 画进缩小
 * [DOWNSCALE] 倍的离屏 Bitmap → [GlassRenderer]（[createGlassRenderer] 仅在 API 31+
 * 实例化 [Api31GlassRenderer]，外层只持接口，API 21 不加载新 API 类）做模糊与
 * [GLASS_AGSL] 着色器折射，不支持时走 `Api31GlassRenderer.drawFallback`。
 *
 * 约束：
 * - 重入保护：采样父容器会递归回到 [onDraw]，由 [captureDepth] / [capturingBackdrop]
 *   打断，命中时 [drawCaptureProxy] 画占位；[dispatchDraw] 跳过发起者自己的子 View。
 * - 失效判断：[backdropSignature] / [scrollSignature] 不变则复用旧纹理；
 *   [notifyContentChanged] 由内容变化方调用，递增 [contentVersion] 并令全部实例失效。
 * - 保持每卡自采样 + [backdropSignature] 复用；不要引入跨卡共享采样/全局快照，
 *   卡片与 [backdropSource] 不在同一坐标系（见 [refreshBackdropIfNeeded]）。
 * - [trackPress] / [updateTiltSensor] 驱动 `uPress` / `uTilt`；传感器在
 *   [onDetachedFromWindow] 注销。启用由设置项「液态玻璃」控制，能力见 [isAvailable]。
 */
class LiquidGlassLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "LiquidGlassLayout"

        private const val DOWNSCALE = 2

        private const val SAMPLE_COLS = 12
        private const val SAMPLE_ROWS = 12

        private const val CORNER_DP = 26f
        private const val BEVEL_DP = 18f

        /** 采样框四周额外扩出的 dp：覆盖模糊 sigma 与边缘折射位移，避免边缘采到玻璃自身。 */
        private const val PAD_BASE_DP = 8f
        private const val PAD_BLUR_FACTOR = 2.0f
        private const val PAD_MIN_DP = 24f
        private const val PAD_MAX_DP = 44f

        private const val TILT_SMOOTHING = 0.08f
        private const val TILT_DEADZONE = 0.02f
        private const val TILT_RANGE_RAD = 0.80f

        private const val PRESS_IN_MS = 90L
        private const val PRESS_OUT_MS = 160L
        private const val PRESS_SCALE_DOWN = 0.985f
        private const val PRESS_SCALE_OUT_MS = 220L
        private const val TOUCH_IN_MS = 120L
        private const val TOUCH_OUT_MS = 220L

        private const val ADAPT_LOWPASS = 0.35f
        private const val DARK_LUMA_THRESHOLD = 0.48f

        private var captureDepth = 0
        // 实例方法（dispatchDraw / 采样）会读写；保持 internal 避免新增 SyntheticAccessor。
        internal var captureOwner: LiquidGlassLayout? = null

        internal val capturingBackdrop: Boolean get() = captureDepth > 0

        @Volatile
        internal var contentVersion = 0

        internal val liveInstances = Collections.newSetFromMap(
            WeakHashMap<LiquidGlassLayout, Boolean>()
        )

        private val mainHandler = Handler(Looper.getMainLooper())
        internal var pendingNotify = false
        private val notifyRunnable = Runnable {
            val snapshot = synchronized(liveInstances) {
                pendingNotify = false
                liveInstances.toList()
            }
            for (glass in snapshot) {
                glass.invalidateBackdrop()
                glass.invalidate()
            }
        }

        internal val blurSupported: Boolean
            get() = Build.VERSION.SDK_INT >= 31

        /**
         * 当前设备能否走玻璃渲染路径：Android 13+ 用 AGSL 着色器，Android 12 降级为
         * `Api31GlassRenderer.drawFallback` 的模糊 + tint；Android 11 及以下返回 false，
         * [onDraw] 走 [drawSolid]/不绘制，不触碰新 API。
         */
        fun isAvailable(): Boolean = blurSupported

        /** 内容变化方主动调用：递增 [contentVersion] 并让所有已挂载实例走各自 [refreshBackdropIfNeeded] 重采。 */
        fun notifyContentChanged() {
            contentVersion++
            val shouldPost = synchronized(liveInstances) {
                if (pendingNotify) false else {
                    pendingNotify = true
                    true
                }
            }
            if (shouldPost) mainHandler.post(notifyRunnable)
        }
    }

    var backdropSource: View? = null
        set(value) {
            if (field === value) return
            detachWatcher()
            field = value
            // 换采样源后旧签名失效，避免新源要等下一次滚动才被采样。
            invalidateBackdrop()
            if (isAttachedToWindow) attachWatcher()
            invalidate()
        }

    var overlaySource: View? = null
        set(value) {
            if (field === value) return
            field = value
            invalidateBackdrop()
            invalidate()
        }

    var glassEnabled: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            invalidateBackdrop()
            updateTiltSensor()
            invalidate()
        }

    var blurRadiusDp: Float = 14f
        set(value) {
            if (field == value) return
            field = value
            // 模糊半径变了，让渲染实现丢弃缓存的模糊 RenderEffect，下次绘制重建。
            if (blurSupported) renderer?.resetBlurEffect()
            padPx = computePadPx()
            invalidateBackdrop()
            invalidate()
        }

    var cornerRadiusDp: Float = CORNER_DP
        set(value) {
            if (field == value) return
            field = value
            cornerPx = value * density
            invalidateOutline()
            invalidate()
        }

    var solidWhenDisabled: Boolean = true

    var tiltEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            updateTiltSensor()
            invalidate()
        }

    /** 是否按背景明暗映射直接画在玻璃上的子 View 颜色；自带不透明底的控件保持原样。 */
    var adaptiveContent: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            post { refreshContentTint() }
        }

    /** 背景平均亮度变化回调（0 黑 ~ 1 白），用于页面自行映射强调色/状态色等。 */
    var onBackdropLumaChanged: ((Float) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private var cornerPx = CORNER_DP * density
    private val bevelPx = BEVEL_DP * density
    private var padPx = computePadPx()

    private fun computePadPx(): Float {
        val padDp = (blurRadiusDp * PAD_BLUR_FACTOR + PAD_BASE_DP)
            .coerceIn(PAD_MIN_DP, PAD_MAX_DP)
        return padDp * density
    }

    private val clipPath = Path()
    private val boundsF = RectF()
    private var clipWidth = -1
    private var clipHeight = -1
    private var clipCorner = Float.NaN

    private val whitePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val tintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        alpha = 0x3D
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = 0x33FFFFFF
    }
    private val solidBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = 0x1F000000
    }
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePath = Path()

    private var backdrop: Bitmap? = null
    private var captureCanvas: Canvas? = null
    private var lastSignature = Int.MIN_VALUE
    private var lastPreDrawSignature = Int.MIN_VALUE

    private var backdropGeneration = 0

    /** 渲染器读取的帧状态快照，绘制前由 [syncGlassFrameState] 写入；只含 API 21 类型。 */
    private val glassFrameState = GlassFrameState(clipPath, boundsF, tintPaint)

    /** 把当前帧字段同步给渲染器快照；只在 API 31+（blurSupported）有背景可画时调用。 */
    private fun syncGlassFrameState() {
        val s = glassFrameState
        s.glassWidth = width
        s.glassHeight = height
        s.glassPadPx = padPx
        s.glassCornerPx = cornerPx
        s.glassBevelPx = bevelPx
        s.glassTiltX = tiltX
        s.glassTiltY = tiltY
        s.glassPress = press
        s.glassTouchX = touchX
        s.glassTouchY = touchY
        s.glassTouchAmt = touchAmt
        s.glassAdaptLuma = adaptLuma
        s.glassBackdropGeneration = backdropGeneration
        s.glassBlurRadiusPx = blurRadiusDp * density / DOWNSCALE
    }

    /** API 31+ 渲染实现，API 21~30 恒为 null；[createGlassRenderer] 内再判一次 SDK 版本。 */
    private val renderer: GlassRenderer? =
        if (blurSupported) createGlassRenderer(glassFrameState) else null

    private var lumaRows: IntArray? = null

    private var specGradient: LinearGradient? = null
    private var specGradientKey = 0L

    private val selfLoc = IntArray(2)
    private val srcLoc = IntArray(2)
    private val overlayLoc = IntArray(2)

    /** 可见性判据复用的矩形，避免每帧 preDraw / 通知时新建对象。 */
    private val visibleRect = Rect()

    private var tiltX = 0f
    private var tiltY = 0f
    private var sensorManager: SensorManager? = null

    private var press = 0f
    private var pressAnimator: ValueAnimator? = null
    private var scaleAnimator: ValueAnimator? = null

    private var touchX = 0.5f
    private var touchY = 0.5f

    var pressEnabled: Boolean = true
        set(value) {
            if (field == value) return
            field = value
            if (!value) {
                pressAnimator?.cancel()
                scaleAnimator?.cancel()
                press = 0f
                scaleX = 1f
                scaleY = 1f
                invalidate()
            }
        }

    // 未采样前按暗底兜底：文字用浅色、tint 用暗色，与 [hasSampledBackdrop] 语义一致。
    private var adaptLuma = 0f
    private var adaptSampledSignature = Int.MIN_VALUE
    private var adaptInitialized = false
    private var lastNotifiedLuma = -1f
    private var lastNotifiedDark: Boolean? = null

    private val rotationMatrix = FloatArray(9)
    private val orientationValues = FloatArray(3)
    private var touchAmt = 0f
    private var touchAnimator: ValueAnimator? = null

    /** 当前背景平均亮度（0 黑 ~ 1 白），供宿主决定文字/图标颜色。 */
    val backdropLuma: Float get() = adaptLuma

    val isBackdropDark: Boolean
        get() = adaptLuma < DARK_LUMA_THRESHOLD

    /** 是否已经真正采到过一帧背景亮度；未采样前调用方应按暗背景兜底。 */
    val hasSampledBackdrop: Boolean get() = adaptInitialized

    private val tiltListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
            if (event.values.size < 3) return
            val nx: Float
            val ny: Float
            val ok = runCatching {
                SensorManager.getRotationMatrixFromVector(rotationMatrix, event.values)
                SensorManager.getOrientation(rotationMatrix, orientationValues)
            }.isSuccess
            if (ok) {
                // orientation[1] 是俯仰角、orientation[2] 是横滚角，取分量会把设备朝向误当倾斜方向。
                nx = (orientationValues[2] / TILT_RANGE_RAD).coerceIn(-1f, 1f)
                ny = (-orientationValues[1] / TILT_RANGE_RAD).coerceIn(-1f, 1f)
            } else {
                nx = (-event.values[1] * 4f).coerceIn(-1f, 1f)
                ny = (-event.values[0] * 4f).coerceIn(-1f, 1f)
            }
            val sx = tiltX + (nx - tiltX) * TILT_SMOOTHING
            val sy = tiltY + (ny - tiltY) * TILT_SMOOTHING
            if (abs(sx - tiltX) < TILT_DEADZONE && abs(sy - tiltY) < TILT_DEADZONE) return
            tiltX = sx
            tiltY = sy
            if (glassEnabled) postInvalidateOnAnimation()
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    init {
        setWillNotDraw(false)
        outlineProvider = object : ViewOutlineProvider() {
            // `Outline.setPath` 为 API 30+，按 SDK 分支；API 21~29 用 setRoundRect。
            @SuppressLint("NewApi")
            override fun getOutline(view: View, outline: Outline) {
                buildSquirclePath(outlinePath, view.width.toFloat(), view.height.toFloat(), cornerPx)
                if (Build.VERSION.SDK_INT >= 30) {
                    runCatching { outline.setPath(outlinePath) }
                        .onFailure { outline.setRoundRect(0, 0, view.width, view.height, cornerPx) }
                } else {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
                }
            }
        }
    }

    fun invalidateBackdrop() {
        lastSignature = Int.MIN_VALUE
        lastPreDrawSignature = Int.MIN_VALUE
        // 换采样源或内容变化后旧采样签名可能复用，亮度必须跟着重采一次。
        adaptSampledSignature = Int.MIN_VALUE
    }

    fun refreshBackdrop() {
        invalidateBackdrop()
        invalidate()
    }

    /** 重新按当前亮度映射子 View 的文字/图标颜色。 */
    fun refreshContentTint() {
        if (adaptiveContent) {
            GlassContentTint.apply(this, adaptLuma)
        } else {
            GlassContentTint.reset(this)
        }
        onBackdropLumaChanged?.invoke(adaptLuma)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (visibility == VISIBLE) invalidateBackdrop()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (visibility == VISIBLE) invalidateBackdrop()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        pivotX = w / 2f
        pivotY = h / 2f
        padPx = computePadPx()
        invalidateBackdrop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        synchronized(liveInstances) { liveInstances.add(this) }
        updateTiltSensor()
        attachWatcher()
        refreshContentTint()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        synchronized(liveInstances) { liveInstances.remove(this) }
        sensorManager?.unregisterListener(tiltListener)
        pressAnimator?.cancel()
        pressAnimator = null
        scaleAnimator?.cancel()
        scaleAnimator = null
        touchAnimator?.cancel()
        touchAnimator = null
        press = 0f
        touchAmt = 0f
        scaleX = 1f
        scaleY = 1f
        detachWatcher()

        releaseBackdropResources()
    }

    private fun releaseBackdropResources() {
        bestEffort {
            backdrop?.let { if (!it.isRecycled) it.recycle() }
        }
        backdrop = null
        captureCanvas = null

        // RenderNode 位置重置与着色器 / RenderEffect 缓存清理交给渲染器；API 21 无渲染器。
        if (blurSupported) renderer?.release()
        invalidateBackdrop()
    }

    /**
     * 绘制前比对采样签名并强制重采：[overlaySource] 为页面 ScrollView 时，滚动不会让
     * [backdropSource] 重画，只靠 [onDraw] 会定格在首帧。
     * 只能有一个 watcher：多个 watcher 会互相覆盖 [lastPreDrawSignature]。
     */
    private val preDrawWatcher = android.view.ViewTreeObserver.OnPreDrawListener {
        val src = backdropSource
        if (src != null && glassEnabled && isAttachedToWindow) {
            val sig = backdropSignature(src)
            if (sig != lastPreDrawSignature) {
                lastPreDrawSignature = sig
                // 必须清 lastSignature：只 invalidate 仍会复用旧纹理。
                invalidateBackdrop()
                invalidate()
            }
        }
        true
    }

    private fun attachWatcher() {
        val observer = backdropSource?.viewTreeObserver ?: return
        if (!observer.isAlive) return
        observer.removeOnPreDrawListener(preDrawWatcher)
        observer.addOnPreDrawListener(preDrawWatcher)
    }

    private fun detachWatcher() {
        val observer = backdropSource?.viewTreeObserver ?: return
        if (!observer.isAlive) return
        observer.removeOnPreDrawListener(preDrawWatcher)
    }

    /** 绘制阶段的精确签名：源/overlay 子树滚动与布局摘要 + 版本号。 */
    private fun backdropSignature(src: View): Int {
        getLocationInWindow(selfLoc)
        var h = scrollSignatureTree(src, 96) * 31 + selfLoc[0] * 31 + selfLoc[1]
        h = h * 31 + contentVersion
        h = h * 31 + (padPx.toInt())
        val overlay = overlaySource
        if (overlay != null && overlay !== src) {
            overlay.getLocationInWindow(overlayLoc)
            h = h * 31 + scrollSignatureTree(overlay, 96)
            h = h * 31 + overlayLoc[0] * 31 + overlayLoc[1]
        }
        return h
    }

    private fun scrollSignatureTree(v: View, budget: Int): Int {
        var h = v.width * 31 + v.height
        h = h * 31 + v.scrollX
        h = h * 31 + v.scrollY
        if (v is android.widget.AdapterView<*>) {
            h = h * 31 + v.count
            h = h * 31 + v.firstVisiblePosition
            h = h * 31 + (v.getChildAt(0)?.top ?: 0)
        }
        if (v is ViewGroup && budget > 0) {
            for (i in 0 until v.childCount) {
                val child = v.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                h = h * 31 + child.left
                h = h * 31 + child.top
                h = h * 31 + scrollSignatureTree(child, budget - 1)
            }
        }
        return h
    }

    override fun dispatchDraw(canvas: Canvas) {
        // 采集发起者跳过自己的子 View，避免自身文字被采进自己的玻璃背景形成重影。
        if (capturingBackdrop && captureOwner === this) return
        super.dispatchDraw(canvas)
    }

    private fun ensureClipPath() {
        boundsF.set(0f, 0f, width.toFloat(), height.toFloat())
        if (clipWidth != width || clipHeight != height || clipCorner != cornerPx) {
            buildSquirclePath(clipPath, width.toFloat(), height.toFloat(), cornerPx)
            clipWidth = width
            clipHeight = height
            clipCorner = cornerPx
        }
    }

    override fun onDraw(canvas: Canvas) {
        ensureClipPath()
        updateTintPaints()

        if (capturingBackdrop) {
            drawCaptureProxy(canvas)
            return
        }

        if (!glassEnabled) {
            drawSolid(canvas)
            return
        }

        val bmp = if (blurSupported) refreshBackdropIfNeeded() else null
        if (bmp == null) {
            if (!solidWhenDisabled) return
            drawSolid(canvas)
            return
        }

        // 显式用 blurSupported 门控，保证 API 21 连 renderer 字段都不触碰。
        if (blurSupported) {
            // 在采样之后同步：本次采样可能更新 adaptLuma，uniform 与缓存判据都要用最新值。
            syncGlassFrameState()
            var drawn = false
            val r = renderer
            if (canvas.isHardwareAccelerated && r != null && r.shaderSupported) {
                drawn = try {
                    r.drawShaderPass(canvas, bmp)
                } catch (_: Throwable) {
                    AppLog.d(TAG, "shader 绘制失败，回退模糊毛玻璃")
                    r.markShaderBroken()
                    false
                }
            }
            if (!drawn) {
                updateTintPaints()
                renderer?.drawFallback(canvas, bmp)
            }
        }

        drawSpecular(canvas)
        canvas.drawPath(clipPath, borderPaint)
    }

    private fun drawSolid(canvas: Canvas) {
        if (!solidWhenDisabled) return
        canvas.drawPath(clipPath, whitePaint)
        canvas.drawPath(clipPath, solidBorderPaint)
    }

    private fun drawCaptureProxy(canvas: Canvas) {
        // 玻璃启用时把自己当透明层，采集背景时不能把自己的玻璃/文字画回去。
        if (!glassEnabled) {
            drawSolid(canvas)
        }
    }

    private fun drawSpecular(canvas: Canvas) {
        // 仅着色器路径生效时跳过纯 Canvas 高光层；其余路径保留高光渐变。
        if (blurSupported && renderer?.isShaderActive() == true) return
        if (abs(tiltX) <= 0.001f && abs(tiltY) <= 0.001f && touchAmt <= 0.001f) return

        val save = canvas.save()
        canvas.clipPath(clipPath)

        val cx = width * (0.5f + tiltX * 0.42f + (touchX - 0.5f) * touchAmt * 0.25f)
        val cy = height * (0.35f + tiltY * 0.30f + (touchY - 0.5f) * touchAmt * 0.20f)

        val key = (cx.toInt().toLong() shl 32) or (cy.toInt().toLong() and 0xFFFFFFFFL)
        val gradient = specGradient
        if (gradient == null || specGradientKey != key) {
            specGradient = LinearGradient(
                cx - width * 0.55f, cy - height,
                cx + width * 0.55f, cy + height,
                intArrayOf(Color.TRANSPARENT, 0x1AFFFFFF, Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            specGradientKey = key
        }
        specPaint.shader = specGradient
        canvas.drawRect(boundsF, specPaint)

        canvas.restoreToCount(save)
    }

    private fun updateTintPaints() {
        val dark = isBackdropDark
        tintPaint.color = if (dark) 0x1FFFFFFF else 0x33FFFFFF
        borderPaint.color = if (dark) 0x40FFFFFF else 0x26000000
        borderPaint.strokeWidth = density
    }

    /** 每卡自采样 [backdropSource] 再裁自己这块；不要改成跨卡共享采样（见类注释约束）。 */
    private fun refreshBackdropIfNeeded(): Bitmap? {
        val src = backdropSource ?: return backdrop
        if (width <= 0 || height <= 0) return backdrop
        if (capturingBackdrop) return backdrop

        // 被 HorizontalPager 非当前页 / ScrollView 视口外裁剪时不重绘、不采样亮度，复用旧 backdrop。
        // 只采信 getGlobalVisibleRect 的否定结果，避免首次布局状态未同步时吞掉首帧采样。
        if (!getGlobalVisibleRect(visibleRect)) return backdrop

        val signature = backdropSignature(src)
        if (signature == lastSignature) return backdrop

        val pad = padPx
        val paddedW = width + 2f * pad
        val paddedH = height + 2f * pad
        val bw = kotlin.math.ceil(paddedW / DOWNSCALE).toInt().coerceAtLeast(8)
        val bh = kotlin.math.ceil(paddedH / DOWNSCALE).toInt().coerceAtLeast(4)
        var bmp = backdrop
        if (bmp == null || bmp.width != bw || bmp.height != bh || bmp.isRecycled) {
            bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            backdrop = bmp
            captureCanvas = Canvas(bmp)
        }
        val c = captureCanvas ?: Canvas(bmp).also { captureCanvas = it }
        c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)

        getLocationInWindow(selfLoc)
        src.getLocationInWindow(srcLoc)
        val saveCount = c.save()
        c.clipRect(0, 0, bw, bh)
        c.scale(1f / DOWNSCALE, 1f / DOWNSCALE)
        c.translate(
            srcLoc[0] - selfLoc[0] - src.scrollX + pad,
            srcLoc[1] - selfLoc[1] - src.scrollY + pad
        )

        val previousOwner = captureOwner
        captureOwner = this
        captureDepth++
        try {
            src.draw(c)

            val overlay = overlaySource
            if (overlay != null && overlay !== src && overlay.isShown) {
                val saveOverlay = c.save()
                overlay.getLocationInWindow(overlayLoc)
                c.translate(
                    (overlayLoc[0] - srcLoc[0] - overlay.scrollX + src.scrollX).toFloat(),
                    (overlayLoc[1] - srcLoc[1] - overlay.scrollY + src.scrollY).toFloat()
                )
                try {
                    overlay.draw(c)
                } catch (_: Throwable) {
                    AppLog.d(TAG, "采样 overlay 失败")
                } finally {
                    c.restoreToCount(saveOverlay)
                }
            }
        } catch (_: Throwable) {
            AppLog.d(TAG, "采样背景失败")
        } finally {
            captureDepth--
            captureOwner = previousOwner
            c.restoreToCount(saveCount)
        }
        lastSignature = signature
        backdropGeneration++
        sampleAdaptiveLuma(bmp, signature)
        return bmp
    }

    private fun sampleAdaptiveLuma(bmp: Bitmap, signature: Int) {
        if (signature == adaptSampledSignature) return
        adaptSampledSignature = signature
        if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return

        val w = bmp.width
        val h = bmp.height
        val stepX = (w / SAMPLE_COLS).coerceAtLeast(1)
        val stepY = (h / SAMPLE_ROWS).coerceAtLeast(1)

        var row = lumaRows
        if (row == null || row.size < w) {
            row = IntArray(w)
            lumaRows = row
        }
        var sum = 0f
        var weight = 0f
        var y = stepY / 2
        while (y < h) {
            val read = runCatching { bmp.getPixels(row, 0, w, 0, y, w, 1) }
                .onFailure { AppLog.d(TAG, "backdrop 行采样失败: ${it.message}") }
                .isSuccess
            if (!read) return
            var x = stepX / 2
            while (x < w) {
                val argb = row[x]
                val a = (argb ushr 24) and 0xFF
                if (a > 8) {
                    val r = (argb ushr 16) and 0xFF
                    val g = (argb ushr 8) and 0xFF
                    val b = argb and 0xFF
                    val luma = (0.2126f * r + 0.7152f * g + 0.0722f * b) / 255f
                    sum += luma * a
                    weight += a
                }
                x += stepX
            }
            y += stepY
        }
        if (weight <= 0f) return
        val measured = (sum / weight).coerceIn(0f, 1f)
        if (!adaptInitialized) {
            adaptLuma = measured
            adaptInitialized = true
        } else {
            adaptLuma += (measured - adaptLuma) * ADAPT_LOWPASS
        }
        val dark = isBackdropDark
        if (abs(adaptLuma - lastNotifiedLuma) >= 0.04f || lastNotifiedDark != dark) {
            lastNotifiedLuma = adaptLuma
            lastNotifiedDark = dark
            post { refreshContentTint() }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        trackPress(event)
        return super.onTouchEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        trackPress(event)
        val handled = super.dispatchTouchEvent(event)
        // 无 UP/CANCEL 时立刻复位按压态，否则玻璃会一直停在按住的缩放和发光上。
        if (!handled && event.actionMasked == MotionEvent.ACTION_DOWN) releasePress()
        return handled
    }

    private fun releasePress() {
        animateTouch(0f, TOUCH_OUT_MS)
        animatePress(0f, PRESS_OUT_MS, DecelerateInterpolator())
        animateScale(1f, PRESS_SCALE_OUT_MS, OvershootInterpolator(1.6f))
    }

    private fun trackPress(event: MotionEvent) {
        if (!pressEnabled || !glassEnabled) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                updateTouchPoint(event)
                animateTouch(1f, TOUCH_IN_MS)
                animatePress(1f, PRESS_IN_MS, null)
                animateScale(PRESS_SCALE_DOWN, PRESS_IN_MS, DecelerateInterpolator())
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                releasePress()
            }
            MotionEvent.ACTION_MOVE -> {
                updateTouchPoint(event)
                if (touchAmt > 0.001f) invalidate()
                val inside = event.x >= 0 && event.y >= 0 &&
                    event.x <= width && event.y <= height
                if (!inside && press > 0f) {
                    releasePress()
                }
            }
        }
    }

    private fun updateTouchPoint(event: MotionEvent) {
        if (width <= 0 || height <= 0) return
        touchX = (event.x / width).coerceIn(0f, 1f)
        touchY = (event.y / height).coerceIn(0f, 1f)
    }

    private fun animateTouch(target: Float, durationMs: Long) {
        if (touchAmt == target) return
        touchAnimator?.cancel()
        touchAnimator = ValueAnimator.ofFloat(touchAmt, target).apply {
            duration = durationMs
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                touchAmt = (it.animatedValue as Float).coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    private fun animateScale(target: Float, durationMs: Long, easing: android.animation.TimeInterpolator) {
        scaleAnimator?.cancel()
        scaleAnimator = ValueAnimator.ofFloat(scaleX, target).apply {
            duration = durationMs
            interpolator = easing
            addUpdateListener {
                val v = it.animatedValue as Float
                scaleX = v
                scaleY = v
            }
            start()
        }
    }

    private fun animatePress(target: Float, durationMs: Long, easing: android.animation.TimeInterpolator?) {
        if (press == target) return
        pressAnimator?.cancel()
        // 仅 `shaderEffect != null || shaderSupported` 时播按压动画，其余直接设值。
        val shaderEffectReady = blurSupported && (renderer?.let {
            it.hasShaderEffect() || it.shaderSupported
        } == true)
        if (!shaderEffectReady) {
            press = target
            return
        }
        pressAnimator = ValueAnimator.ofFloat(press, target).apply {
            duration = durationMs
            interpolator = easing ?: OvershootInterpolator(1.6f)
            addUpdateListener {
                press = (it.animatedValue as Float).coerceIn(0f, 1f)
                invalidate()
            }
            start()
        }
    }

    private fun updateTiltSensor() {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        sensorManager = sm
        val sensor = sm?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (glassEnabled && tiltEnabled && isAttachedToWindow && sensor != null) {
            sm.registerListener(tiltListener, sensor, SensorManager.SENSOR_DELAY_GAME)
        } else {
            sm?.unregisterListener(tiltListener)
            tiltX = 0f
            tiltY = 0f
        }
    }
}
