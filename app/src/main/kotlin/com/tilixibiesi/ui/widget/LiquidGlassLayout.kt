package com.tilixibiesi.ui.widget

import com.tilixibiesi.util.AppLog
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
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.LinearLayout

import kotlin.math.abs

/**
 * 「液态玻璃」容器：把**下层内容**模糊、折射后绘制成一块圆角玻璃，盖在自己的子 View 之下。
 *
 * ## 渲染流程
 * 玻璃效果不是靠 Overlay 或系统模糊，而是每帧自己重画一次背景，链路是：
 *
 * 1. [refreshBackdropIfNeeded]：把 `backdropSource`（默认是父容器）用 `draw()` 画进一张
 *    **缩小 [DOWNSCALE] 倍**的离屏 Bitmap。缩小的目的是把模糊成本降到 1/9。
 *    绘制前要做坐标换算——`getLocationInWindow` 求两者偏移，再 `clipRect` + `scale` + `translate`，
 *    把源 View 的内容对齐到自己这块画布上（含 `scrollX/scrollY`，否则列表滚动时背景会错位）。
 * 2. [recordBlurNode] / [ensureShaderEffect]：用 `RenderNode` + `RenderEffect.createBlurEffect`
 *    对这张 Bitmap 做模糊；Android 13+ 且 AGSL 可用时才走 [RuntimeShader]。
 * 3. [drawShaderPass]：把模糊结果作为 `uBackdrop` 纹理喂给 [AGSL] 着色器，逐像素做圆角折射、
 *    边缘高光与色调适配；不支持时降级到 [drawFallback]（只有模糊 + 简单渐变）。
 *
 * ## 两个容易踩的点
 * - **重入保护**：捕获背景时会把「父容器」画一遍，而父容器里又包含本 View，
 *   于是 `draw()` 会递归回到 [onDraw]。用 [captureDepth] / [capturingBackdrop] 打断递归，
 *   命中时由 [drawCaptureProxy] 画占位内容而不是再捕获一次。
 * - **失效判断**：不是每帧都重新捕获。用 [backdropSignature] 与 [scrollSignature]
 *   （源 View 尺寸、滚动位置等的轻量摘要）与上次比较，没变就复用旧纹理，
 *   否则滚动时每帧全量重绘会直接掉帧。
 *
 * ## 与前台的交互
 * [trackPress] 跟踪按压、[updateTiltSensor] 依据陀螺仪做倾斜视差，
 * 按压时着色器里的 `uPress` / `uTilt` 会变化，表现为玻璃被压薄与反光位移。
 * 传感器在 [onDetachedFromWindow] 中注销，避免页面销毁后继续收数据。
 *
 * 是否启用由设置项「液态玻璃」控制；[isAvailable] 返回当前设备能否走着色器路径。
 */
class LiquidGlassLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : LinearLayout(context, attrs, defStyleAttr) {

    companion object {
        private const val TAG = "LiquidGlassLayout"

        private const val DOWNSCALE = 3

        private const val SAMPLE_COLS = 12
        private const val SAMPLE_ROWS = 12

        private const val CORNER_DP = 26f
        private const val BEVEL_DP = 18f

        /**
         * 同一帧内、同一采样源的卡片共享一份离屏采样。
         *
         * 设置页有 6 个卡片各自挂 OnPreDraw 采样父容器，此前每帧要分配并绘制
         * 6 张 Bitmap；它们画的其实是同一块背景，只是取景偏移不同。
         * 这里把"整块采样源"缓存一帧，各卡片统一从同一份缓存里裁。
         *
         * **按源分槽**：不同 Activity/页面的采样源不同，若共用一个槽位，
         * 两个界面交替绘制时会不断把对方挤掉，每张卡都退化成重画整块源
         * （比不优化还慢）。弱引用键保证界面销毁后槽位自然消失。
         */
        private val sharedFrames =
            java.util.WeakHashMap<android.view.View, SharedBackdrop>()

        private fun frameSlotFor(src: android.view.View): SharedBackdrop =
            synchronized(sharedFrames) {
                sharedFrames.getOrPut(src) { SharedBackdrop() }
            }

        private const val TILT_SMOOTHING = 0.08f
        private const val TILT_DEADZONE = 0.02f

        private const val PRESS_IN_MS = 90L
        private const val PRESS_OUT_MS = 160L

        private const val ADAPT_LOWPASS = 0.35f

        private var captureDepth = 0

        internal val capturingBackdrop: Boolean get() = captureDepth > 0

        private val shaderSupported: Boolean by lazy {
            Build.VERSION.SDK_INT >= 33 && runCatching { RuntimeShader(AGSL) }.isSuccess
        }

        fun isAvailable(): Boolean = shaderSupported

        val AGSL = """
uniform shader uBackdrop;
uniform float2 uSize;
uniform float uCorner;
uniform float uBevel;
uniform float2 uTilt;
uniform float uPress;
uniform float uAdapt;

float sdRoundBox(float2 p, float2 b, float r) {
    float2 q = abs(p) - b + r;
    return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

float2 clampSample(float2 q) {
    return clamp(q, float2(0.5, 0.5), uSize - float2(0.5, 0.5));
}

half4 main(float2 fragCoord) {
    float2 halfSize = uSize * 0.5;
    float2 p = fragCoord;

    float d = sdRoundBox(p - halfSize, halfSize, uCorner);
    float e = 1.5;
    float2 g = float2(
        sdRoundBox(p + float2(e, 0.0) - halfSize, halfSize, uCorner) - d,
        sdRoundBox(p + float2(0.0, e) - halfSize, halfSize, uCorner) - d
    );
    float glen = length(g);
    float2 n = glen > 0.000001 ? g / glen : float2(0.0);

    float bevel = max(uBevel, 1.0);
    bevel *= mix(1.0, 0.72, uPress);
    float inward = clamp((-d) / bevel, 0.0, 1.0);
    float edge = 1.0 - inward;
    float h = sqrt(max(0.0, 1.0 - edge * edge));

    float3 N = normalize(float3(n * edge * 1.20, h + 0.28));

    float3 I = float3(0.0, 0.0, -1.0);
    float eta = 1.0 / 1.48;
    float cosi = -dot(N, I);
    float k = 1.0 - eta * eta * (1.0 - cosi * cosi);
    float3 T = k < 0.0 ? reflect(I, N) : eta * I + (eta * cosi - sqrt(k)) * N;

    float2 dir = T.xy / max(abs(T.z), 0.20);

    float shrinkBase = bevel * mix(0.055, 0.075, uPress);
    float2 centered = (p - halfSize) / halfSize;
    float2 shrinkVec = -centered * shrinkBase;

    float strength = bevel * mix(0.34, 0.52, uPress) * edge * edge * edge;

    float2 base = p + shrinkVec + dir * strength;

    float disp = strength * mix(0.10, 0.16, uPress);
    half4 sR = uBackdrop.eval(clampSample(base + dir * disp));
    half4 sG = uBackdrop.eval(clampSample(base));
    half4 sB = uBackdrop.eval(clampSample(base - dir * disp));

    float3 neutral = float3(0.86, 0.87, 0.90);
    float a = clamp(float(sG.a), 0.0, 1.0);
    float3 col = float3(float(sR.r), float(sG.g), float(sB.b)) + (1.0 - a) * neutral;

    half4 m = uBackdrop.eval(clampSample(p - n * (bevel * 1.35) * edge));
    float ma = clamp(float(m.a), 0.0, 1.0);
    float3 echo = float3(float(m.r), float(m.g), float(m.b)) + (1.0 - ma) * neutral;
    col = mix(col, echo, smoothstep(0.72, 1.0, edge) * 0.22);

    float luma = dot(col, float3(0.2126, 0.7152, 0.0722));
    col = luma + (col - luma) * 1.50;
    col = (col - 0.5) * 1.06 + 0.5;

    float filmScale = mix(1.55, 0.55, uAdapt);
    float film = mix(0.02, 0.075, smoothstep(0.72, 1.0, edge)) * filmScale;
    film *= mix(1.0, 1.35, uPress);
    col = mix(col, float3(1.0), clamp(film, 0.0, 1.0));

    float rimW = clamp(2.0 / max(bevel, 1.0), 0.0, 0.12);
    float rim = smoothstep(1.0 - rimW * 3.0, 1.0, edge);
    float fres = pow(1.0 - clamp(dot(N, float3(0.0, 0.0, 1.0)), 0.0, 1.0), 3.0);

    float2 lightDir = normalize(float2(-0.55, -0.83));
    float facing = clamp(dot(n, lightDir), -1.0, 1.0);
    float dirWeight = mix(0.35, 1.0, (facing + 1.0) * 0.5);

    float topBias = mix(0.90, 1.15, 1.0 - clamp(p.y / uSize.y, 0.0, 1.0));
    float rimScale = mix(1.15, 0.85, uAdapt) * mix(1.0, 1.5, uPress)
        * topBias * dirWeight;
    col += float3(fres * 0.16 * rimScale);
    col += float3(rim * 0.30 * rimScale);

    float2 hl = float2(uSize.x * (0.5 + uTilt.x * 0.30), uSize.y * (0.30 + uTilt.y * 0.22));
    float hd = length((p - hl) / float2(uSize.x * 0.55, uSize.y * 1.10));
    col += float3(smoothstep(0.85, 0.0, hd) * 0.035);

    float2 c = (p - halfSize) / halfSize;
    float core = 1.0 - smoothstep(0.0, 1.25, length(c));
    float glowGain = mix(0.085, 0.045, uAdapt) * uPress;
    col += float3(core * glowGain);
    float edgeGlow = smoothstep(0.55, 1.0, edge) * uPress;
    col += float3(edgeGlow * 0.10 * mix(1.0, 0.7, uAdapt));

    float topRim = (1.0 - smoothstep(0.0, 0.045, p.y / uSize.y)) * smoothstep(0.0, 0.30, inward);
    col += float3(topRim * 0.05);

    float2 gp = p * 1.35;
    float grain = fract(sin(dot(gp, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
    col += float3(grain * 0.016 * mix(1.0, 0.6, uPress));

    col *= 0.99;

    float mask = 1.0 - smoothstep(-1.5, 0.5, d);
    return half4(half3(clamp(col, 0.0, 1.0) * mask), mask);
}
"""
    
        /**
         * 一帧内共享的采样源快照。
         *
         * `source` 用弱引用：这个对象挂在 companion（静态）上，直接持有 View 会
         * 让已经销毁的界面整棵树无法回收（lint 的 StaticFieldLeak 报的就是这个）。
         * 它唯一的用途是"判断本帧的采样源是不是同一个 View"，弱引用足够。
         */
        private class SharedBackdrop {
            var sourceRef: java.lang.ref.WeakReference<android.view.View>? = null
            var gen: Int = -1

            /** 整块采样源（含 overlay）画好的快照，尺寸为源 × [DOWNSCALE] 缩小。 */
            var bitmap: Bitmap? = null
            var canvas: Canvas? = null
            var widthAtCapture: Int = 0
            var heightAtCapture: Int = 0

            /** 当前快照属于哪个源。只比较身份，不阻止回收。 */
            fun isFrom(src: android.view.View): Boolean = sourceRef?.get() === src

            fun attach(src: android.view.View) {
                sourceRef = java.lang.ref.WeakReference(src)
            }

            /**
             * 共享快照作废（源变化、裁剪越界、显存回收）时放弃使用：
             * 让调用方回退到自采样，避免整块玻璃变透明。
             */
            fun invalidate() {
                sourceRef = null
                gen = -1
            }
        }

        /**
         * 把 [src] 整块画进共享快照。只在"本帧还没有快照"或"源变了"时执行一次。
         */
        private fun captureShared(src: android.view.View, overlay: android.view.View?, gen: Int): Boolean {
            val cache = frameSlotFor(src)
            if (cache.bitmap != null && cache.isFrom(src) && cache.gen == gen) return true

            val w = src.width
            val h = src.height
            if (w <= 0 || h <= 0) return false
            val bw = (w / DOWNSCALE).coerceAtLeast(8)
            val bh = (h / DOWNSCALE).coerceAtLeast(4)

            var bmp = cache.bitmap
            if (bmp == null || bmp.isRecycled || bw != cache.widthAtCapture || bh != cache.heightAtCapture) {
                // 不要 recycle 旧位图：这个对象是静态共享的，别的卡片这一帧可能
                // 还在读它，recycle 会让它们直接崩溃。交给 GC 回收即可。
                bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                cache.bitmap = bmp
                cache.canvas = Canvas(bmp)
                cache.widthAtCapture = bw
                cache.heightAtCapture = bh
            }
            val c = cache.canvas ?: return false
            c.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR)
            val saveCount = c.save()
            c.scale(1f / DOWNSCALE, 1f / DOWNSCALE)

            // 递归保护：src.draw() 会再次走到玻璃卡的 onDraw，此时靠
            // captureDepth 让它们画"背面代理"而不是无限递归。
            // 这一步原先写在 refreshBackdropIfNeeded 里，抽到本方法时漏掉了，
            // 结果是采样期间玻璃卡被静默跳过（内容凭空消失），
            // 且整块源每帧被重绘一次（120Hz 下直接卡死）。
            captureDepth++
            try {
                src.draw(c)
                if (overlay != null && overlay !== src && overlay.isShown) {
                    overlay.draw(c)
                }
            } catch (_: Throwable) {
                AppLog.d(TAG, "采样背景失败")
            } finally {
                captureDepth--
                c.restoreToCount(saveCount)
            }

            cache.attach(src)
            cache.gen = gen
            return true
        }
}

    var backdropSource: View? = null
        set(value) {
            if (field === value) return
            detachWatcher()
            field = value
            invalidateBackdrop()
            if (isAttachedToWindow) value?.viewTreeObserver?.addOnPreDrawListener(preDrawWatcher)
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

    var blurRadiusDp: Float = 6f
        set(value) {
            if (field == value) return
            field = value
            blurEffect = null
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
        }

    private val density = resources.displayMetrics.density
    private var cornerPx = CORNER_DP * density
    private val bevelPx = BEVEL_DP * density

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
        color = 0x59FFFFFF
    }
    private val solidBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density
        color = 0x1F000000
    }
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val captureProxyPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x33EEEDF4
    }

    private var backdrop: Bitmap? = null
    private var captureCanvas: Canvas? = null
    private var lastSignature = Int.MIN_VALUE
    private var lastPreDrawSignature = Int.MIN_VALUE

    private var backdropGeneration = 0

    private var lumaRows: IntArray? = null

    private var specGradient: LinearGradient? = null
    private var specGradientKey = 0L

    private var shaderNodeW = -1
    private var shaderNodeH = -1
    private var shaderNodeBw = -1
    private var shaderNodeBh = -1
    private var shaderNodeGeneration = -1

    private var blurNodeGeneration = -1
    private var blurNodeW = -1
    private var blurNodeH = -1

    private var shader: RuntimeShader? = null
    private var shaderBroken = false
    private var blurEffect: RenderEffect? = null
    private var blurEffectRadius = Float.NaN
    private var shaderEffect: RenderEffect? = null

    private var effectWidth = -1
    private var effectHeight = -1
    private var effectCorner = Float.NaN
    private var effectBevel = Float.NaN
    private var effectTiltX = Float.NaN
    private var effectTiltY = Float.NaN
    private var effectPress = Float.NaN
    private var effectAdapt = Float.NaN

    private val blurNode = RenderNode("liquidGlassBlur")
    private val shaderNode = RenderNode("liquidGlassShader")
    private val blurRect = RectF()

    private val selfLoc = IntArray(2)
    private val srcLoc = IntArray(2)
    private val overlayLoc = IntArray(2)

    private var tiltX = 0f
    private var tiltY = 0f
    private var sensorManager: SensorManager? = null

    private var press = 0f
    private var pressAnimator: ValueAnimator? = null

    var pressEnabled: Boolean = true

    private var adaptLuma = 0.5f
    private var adaptSampledSignature = Int.MIN_VALUE

    private val tiltListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
            val nx = (-event.values[1] * 4f).coerceIn(-1f, 1f)
            val ny = (-event.values[0] * 4f).coerceIn(-1f, 1f)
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
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, cornerPx)
            }
        }
    }

    fun invalidateBackdrop() {
        lastSignature = Int.MIN_VALUE
        lastPreDrawSignature = Int.MIN_VALUE
        // 背景/主题/布局变化时共享快照也必须作废，否则同帧内的其它卡片
        // 会继续从旧的源快照里裁。只清当前采样源的槽位。
        backdropSource?.let { src ->
            synchronized(sharedFrames) { sharedFrames[src]?.invalidate() }
        }
    }

    fun refreshBackdrop() {
        invalidateBackdrop()
        invalidate()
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
        invalidateBackdrop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateTiltSensor()
        backdropSource?.viewTreeObserver?.addOnPreDrawListener(preDrawWatcher)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        sensorManager?.unregisterListener(tiltListener)
        pressAnimator?.cancel()
        pressAnimator = null
        press = 0f
        detachWatcher()

        releaseBackdropResources()
    }

    private fun releaseBackdropResources() {
        bestEffort {
            backdrop?.let { if (!it.isRecycled) it.recycle() }
        }
        backdrop = null
        captureCanvas = null

        bestEffort {
            if (blurNode.hasDisplayList()) blurNode.setPosition(0, 0, 0, 0)
            if (shaderNode.hasDisplayList()) shaderNode.setPosition(0, 0, 0, 0)
        }
        blurNodeGeneration = -1
        shaderNodeGeneration = -1
        shaderNodeW = -1
        shaderNodeH = -1
        shaderNodeBw = -1
        shaderNodeBh = -1
        invalidateBackdrop()
    }

    private val preDrawWatcher = android.view.ViewTreeObserver.OnPreDrawListener {
        val src = backdropSource
        if (src != null && glassEnabled) {
            val sig = backdropSignature(src)
            if (sig != lastPreDrawSignature) {
                lastPreDrawSignature = sig
                invalidate()
            }
        }
        true
    }

    private fun detachWatcher() {
        val observer = backdropSource?.viewTreeObserver ?: return
        if (!observer.isAlive) return
        observer.removeOnPreDrawListener(preDrawWatcher)
    }

    private fun backdropSignature(src: View): Int {
        getLocationInWindow(selfLoc)
        var h = scrollSignature(src, 96) * 31 + selfLoc[0] * 31 + selfLoc[1]
        val overlay = overlaySource
        if (overlay != null && overlay !== src) {
            overlay.getLocationInWindow(overlayLoc)
            h = h * 31 + scrollSignature(overlay, 96)
            h = h * 31 + overlayLoc[0] * 31 + overlayLoc[1]
        }
        return h
    }

    private fun scrollSignature(v: View, budget: Int): Int {
        var h = v.width * 31 + v.height
        h = h * 31 + v.scrollX
        h = h * 31 + v.scrollY
        if (v is android.widget.AdapterView<*>) {
            h = h * 31 + v.count
            h = h * 31 + v.firstVisiblePosition
            h = h * 31 + (v.getChildAt(0)?.top ?: 0)
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val child = v.getChildAt(i)
                if (child.visibility != View.VISIBLE) continue
                h = h * 31 + child.left
                h = h * 31 + child.top
                if (budget > 0) h = h * 31 + scrollSignature(child, budget - 1)
            }
        }
        return h
    }

    override fun onDraw(canvas: Canvas) {
        boundsF.set(0f, 0f, width.toFloat(), height.toFloat())
        if (clipWidth != width || clipHeight != height || clipCorner != cornerPx) {
            clipPath.reset()
            clipPath.addRoundRect(boundsF, cornerPx, cornerPx, Path.Direction.CW)
            clipWidth = width
            clipHeight = height
            clipCorner = cornerPx
        }

        if (capturingBackdrop) {
            drawCaptureProxy(canvas)
            return
        }

        if (!glassEnabled) {
            drawSolid(canvas)
            return
        }

        val bmp = if (shaderSupported) refreshBackdropIfNeeded() else null
        if (bmp == null) {
            if (!shaderSupported && !solidWhenDisabled) return
            drawSolid(canvas)
            return
        }

        var drawn = false
        if (canvas.isHardwareAccelerated) {
            drawn = try {
                drawShaderPass(canvas, bmp)
            } catch (_: Throwable) {
                AppLog.d(TAG, "shader 绘制失败，回退纯色")
                shaderBroken = true
                false
            }
        }
        if (!drawn && !solidWhenDisabled) return
        if (!drawn) drawFallback(canvas, bmp)

        drawSpecular(canvas)
        canvas.drawRoundRect(boundsF, cornerPx, cornerPx, borderPaint)
    }

    private fun drawSolid(canvas: Canvas) {
        if (!solidWhenDisabled) return
        canvas.drawRoundRect(boundsF, cornerPx, cornerPx, whitePaint)
        canvas.drawRoundRect(boundsF, cornerPx, cornerPx, solidBorderPaint)
    }

    private fun drawCaptureProxy(canvas: Canvas) {
        if (!glassEnabled) {
            drawSolid(canvas)
            return
        }
        val bmp = backdrop
        val save = canvas.save()
        canvas.clipPath(clipPath)
        if (bmp != null && !bmp.isRecycled && bmp.width > 0 && bmp.height > 0) {
            canvas.drawBitmap(bmp, null, boundsF, bitmapPaint)
        } else {
            canvas.drawRect(boundsF, captureProxyPaint)
        }
        canvas.restoreToCount(save)
    }

    @SuppressLint("NewApi")
    private fun drawShaderPass(canvas: Canvas, bmp: Bitmap): Boolean {
        val s = ensureShader() ?: return false

        s.setFloatUniform("uSize", width.toFloat(), height.toFloat())
        s.setFloatUniform("uCorner", cornerPx)
        s.setFloatUniform("uBevel", bevelPx)
        s.setFloatUniform("uTilt", tiltX, tiltY)
        s.setFloatUniform("uPress", press)
        s.setFloatUniform("uAdapt", adaptLuma)

        val bw = bmp.width
        val bh = bmp.height
        recordBlurNode(bmp, bw, bh)

        val reuseShaderNode = shaderNodeW == width && shaderNodeH == height &&
            shaderNodeBw == bw && shaderNodeBh == bh &&
            shaderNodeGeneration == backdropGeneration &&
            shaderNode.hasDisplayList()
        if (!reuseShaderNode) {
            shaderNode.setPosition(0, 0, width, height)
            val nc = shaderNode.beginRecording(width, height)
            nc.scale(width.toFloat() / bw, height.toFloat() / bh)
            nc.drawRenderNode(blurNode)
            shaderNode.endRecording()
            shaderNodeW = width
            shaderNodeH = height
            shaderNodeBw = bw
            shaderNodeBh = bh
            shaderNodeGeneration = backdropGeneration
        }
        shaderNode.setRenderEffect(ensureShaderEffect(s))

        val save = canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRenderNode(shaderNode)
        canvas.restoreToCount(save)
        return true
    }

    @SuppressLint("NewApi")
    private fun ensureShaderEffect(s: RuntimeShader): RenderEffect {
        val cached = shaderEffect
        if (cached != null &&
            effectWidth == width &&
            effectHeight == height &&
            effectCorner == cornerPx &&
            effectBevel == bevelPx &&
            effectTiltX == tiltX &&
            effectTiltY == tiltY &&
            effectPress == press &&
            effectAdapt == adaptLuma
        ) {
            return cached
        }
        val rebuilt = RenderEffect.createRuntimeShaderEffect(s, "uBackdrop")
        shaderEffect = rebuilt
        effectWidth = width
        effectHeight = height
        effectCorner = cornerPx
        effectBevel = bevelPx
        effectTiltX = tiltX
        effectTiltY = tiltY
        effectPress = press
        effectAdapt = adaptLuma
        return rebuilt
    }

    @SuppressLint("NewApi")
    private fun recordBlurNode(bmp: Bitmap, bw: Int, bh: Int) {
        val radius = blurRadiusDp * density / DOWNSCALE

        val reused = blurNodeW == bw && blurNodeH == bh &&
            blurNodeGeneration == backdropGeneration && blurEffectRadius == radius &&
            blurNode.hasDisplayList()
        if (!reused) {
            blurNode.setPosition(0, 0, bw, bh)
            val bc = blurNode.beginRecording(bw, bh)
            blurRect.set(0f, 0f, bw.toFloat(), bh.toFloat())
            bc.drawBitmap(bmp, null, blurRect, bitmapPaint)
            blurNode.endRecording()
            blurNodeW = bw
            blurNodeH = bh
            blurNodeGeneration = backdropGeneration
        }
        if (blurEffect == null || blurEffectRadius != radius) {
            blurEffect = RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
            blurEffectRadius = radius
        }
        if (!reused) blurNode.setRenderEffect(blurEffect)
    }

    private fun drawFallback(canvas: Canvas, bmp: Bitmap) {
        val save = canvas.save()
        canvas.clipPath(clipPath)
        val inner = canvas.save()
        canvas.scale(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        val ready = Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated &&
            runCatching { recordBlurNode(bmp, bmp.width, bmp.height) }.isSuccess
        if (ready) canvas.drawRenderNode(blurNode) else canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
        canvas.restoreToCount(inner)
        canvas.drawRect(boundsF, tintPaint)
        canvas.restoreToCount(save)
    }

    private fun drawSpecular(canvas: Canvas) {
        if (Build.VERSION.SDK_INT >= 33 && !shaderBroken && shader != null) return
        if (abs(tiltX) <= 0.001f && abs(tiltY) <= 0.001f) return

        val save = canvas.save()
        canvas.clipPath(clipPath)

        val cx = width * (0.5f + tiltX * 0.42f)
        val cy = height * (0.35f + tiltY * 0.30f)

        val key = (cx.toInt().toLong() shl 32) or (cy.toInt().toLong() and 0xFFFFFFFFL)
        val gradient = specGradient
        if (gradient == null || specGradientKey != key) {
            specGradient = LinearGradient(
                cx - width * 0.55f, cy - height,
                cx + width * 0.55f, cy + height,
                intArrayOf(Color.TRANSPARENT, 0x24FFFFFF, Color.TRANSPARENT),
                floatArrayOf(0f, 0.5f, 1f),
                Shader.TileMode.CLAMP
            )
            specGradientKey = key
        }
        specPaint.shader = specGradient
        canvas.drawRect(boundsF, specPaint)

        canvas.restoreToCount(save)
    }

    /**
     * 按需刷新离屏采样。
     *
     * 采样源（父容器）在同一帧里对所有卡片是同一个东西，区别只在取景偏移。
     * 所以不是"每张卡各画一遍源"，而是：
     * 1. 每帧第一次调用时把**整块源**画进本源的共享槽位（一次离屏绘制）
     * 2. 其余卡片直接从快照里裁自己那一小块（一次 Bitmap 拷贝）
     *
     * 旧实现对每张卡都 `src.draw(c)` 一遍，设置页 6 张卡 = 每帧 6 次整树绘制。
     */
    /**
     * 当前所处的绘制轮次。
     *
     * 要求极其简单：**同一次 draw pass 内的所有卡片拿到同一个值，不同 pass 之间
     * 一定不同**。
     *
     * 用 `ViewTreeObserver` 的 `OnDrawListener` 计数会引入额外回调；用反射读
     * `ViewRootImpl.mFrameCount` 是隐藏 API，不适合长期维护。这里直接用
     * `System.nanoTime()` 按一帧的时长切片：同一帧内的几次调用（微秒级）落在
     * 同一个 8ms 片里，跨帧必然不同。
     *
     * 代价是极端情况下同一帧被切成两片（多画一次整块源），远好于"永远复用旧快照"。
     */
    private fun frameGeneration(): Int = (System.nanoTime() / 8_000_000L).toInt()

    private fun refreshBackdropIfNeeded(): Bitmap? {
        val src = backdropSource ?: return backdrop
        if (width <= 0 || height <= 0) return backdrop
        if (capturingBackdrop) return backdrop

        val signature = backdropSignature(src)
        if (signature == lastSignature) return backdrop

        val bw = (width / DOWNSCALE).coerceAtLeast(8)
        val bh = (height / DOWNSCALE).coerceAtLeast(4)

        // "同一帧"的判据。之前用 (宽度 shl 16) xor 高度 xor scrollY 拼了个伪帧号：
        // 它在内容变化（滚动、背景图切换、文字重排）时不变，于是快照被无限复用——
        // 表现为玻璃里永远停着第一次画的那一帧。
        val gen = frameGeneration()
        if (!captureShared(src, overlaySource, gen)) return backdrop

        val shared = frameSlotFor(src)
        val sharedBmp = shared.bitmap
        if (sharedBmp == null || sharedBmp.isRecycled) {
            shared.invalidate()
            return backdrop
        }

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
        // 本卡片左上角在源坐标系里的位置（按 DOWNSCALE 缩放）
        val offsetX = ((selfLoc[0] - srcLoc[0] - src.scrollX) / DOWNSCALE.toFloat())
        val offsetY = ((selfLoc[1] - srcLoc[1] - src.scrollY) / DOWNSCALE.toFloat())
        val srcRect = Rect(
            offsetX.toInt(),
            offsetY.toInt(),
            offsetX.toInt() + bw,
            offsetY.toInt() + bh
        )
        val dstRect = Rect(0, 0, bw, bh)
        // 卡片位于源之外（例如已被滚出屏幕）时裁剪框会越界，这时放弃共享快照，
        // 保持旧的一帧采样，不要画出一块空白。
        val outOfBounds = srcRect.left < 0 || srcRect.top < 0 ||
            srcRect.right > sharedBmp.width || srcRect.bottom > sharedBmp.height
        if (outOfBounds) {
            shared.invalidate()
            return backdrop
        }
        val saveCount = c.save()
        try {
            c.drawBitmap(sharedBmp, srcRect, dstRect, null)
        } catch (_: Throwable) {
            AppLog.d(TAG, "裁剪共享采样失败")
        } finally {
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
        adaptLuma += (measured - adaptLuma) * ADAPT_LOWPASS
    }

    private fun ensureShader(): RuntimeShader? {
        if (Build.VERSION.SDK_INT < 33) return null
        if (shaderBroken) return null
        shader?.let { return it }
        return try {
            RuntimeShader(AGSL).also { shader = it }
        } catch (_: Throwable) {
            AppLog.d(TAG, "创建 RuntimeShader 失败，回退纯色")
            shaderBroken = true
            null
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        trackPress(event)
        return super.onTouchEvent(event)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        trackPress(event)
        return super.dispatchTouchEvent(event)
    }

    private fun trackPress(event: MotionEvent) {
        if (!pressEnabled || !glassEnabled) return
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> animatePress(1f, PRESS_IN_MS, null)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                animatePress(0f, PRESS_OUT_MS, DecelerateInterpolator())
            MotionEvent.ACTION_MOVE -> {
                val inside = event.x >= 0 && event.y >= 0 &&
                    event.x <= width && event.y <= height
                if (!inside && press > 0f) animatePress(0f, PRESS_OUT_MS, DecelerateInterpolator())
            }
        }
    }

    private fun animatePress(target: Float, durationMs: Long, easing: android.animation.TimeInterpolator?) {
        if (press == target) return
        pressAnimator?.cancel()
        if (shaderEffect == null && !shaderSupported) {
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
