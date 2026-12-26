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
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

import java.util.Collections
import java.util.WeakHashMap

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
 * 是否启用由设置项「液态玻璃」控制；[isAvailable] 返回当前设备能否走玻璃渲染路径
 * （Android 13+ 使用 AGSL 着色器，Android 12 用 RenderNode 模糊 + 半透明 tint 降级）。
 *
 * ## ⚠️ 不建议再改这套渲染逻辑（包括"性能优化"）
 * 这里记录的是**实测过的结论**，不是保守猜测。动手改之前请先读完：
 *
 * 1. **本类的瓶颈假设不成立。** "每帧每张卡各画一遍整块源"确实看着浪费，于是做过一版
 *    同帧共享采样（一帧只画一次源，各卡从同一张快照里裁）。实测设备稳定 120 帧，
 *    渲染从来不是瓶颈，这个优化的收益接近零，而它带来的三处回归是实打实的：
 *    卡顿、背景重复绘制（同一张人物脸在每块玻璃里各复制一份）、画面定格在首帧。
 * 2. **那些回归修起来不是"补一行"的量级。** 根因分散在递归保护（[captureDepth] 必须
 *    包住 `src.draw()`，否则采样期间玻璃卡被整块跳过）、跨帧判据（按尺寸/滚动量算的
 *    签名在内容变化时不变，快照会被无限复用）、共享位图生命周期（多卡共用，谁都不能
 *    `recycle()`）。修掉这三处之后仍不如基线稳定，最终只有整体回退才收敛。
 * 3. **共享采样有一个架构级前提，本项目不满足。** 它要求"卡片与 [backdropSource] 处于
 *    同一坐标系"。而设置页/我的页的卡片挂在 [HorizontalPager] 的滚动内容里，
 *    `backdropSource`（[MainPagerActivity.backgroundLayer]）却只覆盖当前一屏：
 *    靠后的卡片算出来的取景框会指到快照之外（实测 y 到 4326，快照只有 933 高）。
 *    在这种结构下共享采样算不出正确取景框，只能退化成"越界就回退自采样"——
 *    那样优化等于没做，还多出一条只在部分卡片上出错的路径。
 * 4. **所谓"白块""玻璃里没有文字"，多半是基线既有行为，不是新 bug。** 曾经花了很多轮
 *    去追"第二张卡是白的"，最后发现是标定图接近纯白（`#F5F5FA`）+ `blurRadiusDp=5`
 *    把网格糊没了。改到这里之前，先用高饱和、粗线条的标定图复现一次，
 *    否则很容易把正常渲染当成 bug 去"修"。
 *
 * 因此：**不要再引入共享采样/全局快照一类的跨卡优化**；本类需要修改时，
 * 保持"每卡自采样 + [backdropSignature] 复用"这条基线路径，改完必须在真机上
 * 逐页（主页/歌单/设置/我的）对比滚动与转场，而不是只看编译通过。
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

        /** 背景（图片 / 视频）变化版本号，参与 [backdropSignature] 以驱动重采。 */
        @Volatile
        internal var backgroundVersion = 0

        /**
         * 背景帧序号：视频帧由 [BackgroundVideoView.captureFrame] 递增，静态图片
         * 背景由 [LiquidGlassLayout.preDrawWatcher] 按 [SpUtils.glassFrameIntervalMs]
         * 的同一节奏递增。
         *
         * 视频与静态滚动都不改 `backgroundLayer` 自身的布局/滚动，纯靠启发式
         * 签名会漏检（内层列表滚动是典型场景）。用这一个版本号让两类背景都获得
         * 逐帧心跳，由 preDrawWatcher 统一驱动重采，一帧恰好一次。
         */
        @Volatile
        internal var videoFrameVersion = 0

        /** 静态背景心跳时钟：与视频抓帧共用 [SpUtils.glassFrameIntervalMs]，懒初始化。 */
        private var lastStaticHeartbeatMs = 0L

        /** 供 [tickStaticHeartbeat] 读取刷新率：保持 internal 避免新增 SyntheticAccessor。 */
        internal var appContext: Context? = null

        /**
         * 静态图片背景的心跳：按玻璃刷新率递增 [videoFrameVersion]，只请求重画，
         * 由 [LiquidGlassLayout.preDrawWatcher] 统一驱动重采（不清缓存，避免通知与
         * watcher 把同一帧重采两遍）。
         */
        internal fun tickStaticHeartbeat() {
            val ctx = appContext ?: return
            val now = SystemClock.uptimeMillis()
            val interval = SpUtils.glassFrameIntervalMs(ctx)
            if (now - lastStaticHeartbeatMs < interval) return
            lastStaticHeartbeatMs = now
            videoFrameVersion++
            wakeLiveInstances()
        }

        internal val liveInstances = Collections.newSetFromMap(
            WeakHashMap<LiquidGlassLayout, Boolean>()
        )

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * 离散通知（内容 / 背景变化）：清掉可见玻璃的采样缓存并请求重画。
         *
         * 这是 27221b2 的基线语义：离散事件本身就应该刷新玻璃，哪怕滚动/布局签名
         * 没变（例如封面异步加载完、按钮状态变化、换图/改透明度）。只失效可见实例，
         * 避免 HorizontalPager 非当前页、滚出视口或后台 Activity 的卡片做无效软件
         * 重绘。写回 preDraw 签名避免同一版本被 watcher 再失效一次。
         * companion 内 Runnable 调用，保持 internal 避免 SyntheticAccessor。
         */
        internal fun invalidateLiveInstances() {
            val snapshot = synchronized(liveInstances) { liveInstances.toList() }
            for (glass in snapshot) {
                if (!glass.isActivelyVisible()) continue
                val src = glass.backdropSource
                glass.invalidateBackdrop()
                glass.invalidate()
                if (src != null) glass.syncPreDrawSignature(src)
            }
        }

        /**
         * 帧心跳通知（视频帧 / 静态滚动心跳）：只请求重画，不清缓存，由
         * [LiquidGlassLayout.preDrawWatcher] 比对含 [videoFrameVersion] 的签名
         * 统一驱动重采。
         *
         * 视频帧本身已由 [BackgroundVideoView.captureFrame] 的单一时钟节流，
         * 静态心跳与它共用 [SpUtils.glassFrameIntervalMs]，这里不再重复节流，
         * 否则同一帧会被通知与 watcher 各失效一次，重采翻倍。
         */
        internal fun wakeLiveInstances() {
            val snapshot = synchronized(liveInstances) { liveInstances.toList() }
            for (glass in snapshot) {
                if (!glass.isActivelyVisible()) continue
                glass.invalidate()
            }
        }

        private var pendingNotify = false
        private val notifyRunnable = Runnable {
            pendingNotify = false
            invalidateLiveInstances()
        }

        private var pendingBackgroundNotify = false
        private val backgroundNotifyRunnable = Runnable {
            pendingBackgroundNotify = false
            invalidateLiveInstances()
        }

        private val shaderSupported: Boolean by lazy {
            Build.VERSION.SDK_INT >= 33 && runCatching { RuntimeShader(AGSL) }.isSuccess
        }

        internal val blurSupported: Boolean
            get() = Build.VERSION.SDK_INT >= 31

        /**
         * 当前设备能否走玻璃渲染路径。
         *
         * Android 12（31/32）没有 AGSL，但 RenderNode 模糊可用，走 [drawFallback] 的
         * 「模糊 + 半透明 tint」毛玻璃降级；Android 13+ 走完整着色器。
         */
        fun isAvailable(): Boolean = blurSupported

        /**
         * 内容（封面、列表、文字、视频帧等）发生变化时由调用方主动通知。
         *
         * 只递增版本号并让所有已挂载的玻璃实例失效，不做任何跨卡共享采样或全局快照；
         * 每张玻璃仍然走自己的 `refreshBackdropIfNeeded` 捕获路径。
         */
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

        /**
         * 背景本身（图片 / 视频）发生变化时通知所有玻璃重采。
         *
         * 背景画在 `View.background` 上（或由视频帧承载），既不改变布局与滚动位置，
         * 也不改变 [contentVersion]，所以必须递增 [backgroundVersion] 让
         * [backdropSignature] 变化，preDrawWatcher 与 refreshBackdropIfNeeded 才会
         * 强制重新 `src.draw()`。与 [notifyContentChanged] 分开排队，避免离散
         * 内容事件被合并丢掉。
         */
        fun notifyBackgroundChanged() {
            backgroundVersion++
            val shouldPost = synchronized(liveInstances) {
                if (pendingBackgroundNotify) false else {
                    pendingBackgroundNotify = true
                    true
                }
            }
            if (shouldPost) mainHandler.post(backgroundNotifyRunnable)
        }

        /**
         * 视频帧驱动的玻璃重采通知。
         *
         * 节奏由 [com.tilixibiesi.util.BackgroundVideoView.captureFrame] 的单一
         * `SystemClock.uptimeMillis` 时钟控制，这里**不再做第二重节流**：原先抓帧
         * （`System.currentTimeMillis`）与通知各按自己的上次时间节流，中间还隔了
         * 一次主线程 post，导致相位漂移周期性地把某次玻璃更新整个丢掉，视频在动
         * 而玻璃隔帧跳变。
         *
         * 离散事件（封面、列表、设置变更）仍走 [notifyContentChanged] 立即重采。
         * 静态背景则由 [tickStaticHeartbeat] 走同一节奏，保证滚动时玻璃逐帧同步。
         */
        fun notifyVideoFrameChanged() {
            videoFrameVersion++
            wakeLiveInstances()
        }

        /**
         * 超椭圆（squircle）轮廓，与 AGSL 里的 `sdSquircle` 对齐。
         *
         * 普通 `addRoundRect` 的曲率在圆角与直边交界处是断开的，玻璃边缘的折射高光
         * 会出现一条明显的"折线"；超椭圆让曲率连续过渡，这是 iOS 26 液态玻璃的
         * 关键观感之一。
         */
        internal fun buildSquirclePath(path: Path, w: Float, h: Float, corner: Float) {
            path.reset()
            if (w <= 0f || h <= 0f) return
            val hw = w * 0.5f
            val hh = h * 0.5f
            val r = corner.coerceIn(0f, minOf(hw, hh))
            if (r <= 0.01f) {
                path.addRect(0f, 0f, w, h, Path.Direction.CW)
                return
            }
            val n = 4.5f
            val exp = 2f / n
            val steps = 8
            val lx = hw - (hw - r)      // 左侧圆角圆心 x
            val rx = hw + (hw - r)      // 右侧圆角圆心 x
            val ty = hh - (hh - r)      // 上侧圆角圆心 y
            val by = hh + (hh - r)      // 下侧圆角圆心 y

            fun u(theta: Double) = r * cos(theta).toFloat().coerceAtLeast(0f).pow(exp)
            fun v(theta: Double) = r * sin(theta).toFloat().coerceAtLeast(0f).pow(exp)

            path.moveTo(lx, ty - r)
            path.lineTo(rx, ty - r)
            // 右上角：顶边 → 右边
            for (i in 1..steps) {
                val t = PI * 0.5 * i / steps
                path.lineTo(rx + v(t), ty - u(t))
            }
            path.lineTo(rx + r, by)
            // 右下角：右边 → 底边
            for (i in 1..steps) {
                val t = PI * 0.5 * i / steps
                path.lineTo(rx + u(t), by + v(t))
            }
            path.lineTo(lx, by + r)
            // 左下角：底边 → 左边
            for (i in 1..steps) {
                val t = PI * 0.5 * i / steps
                path.lineTo(lx - v(t), by + u(t))
            }
            path.lineTo(lx - r, ty)
            // 左上角：左边 → 顶边
            for (i in 1..steps) {
                val t = PI * 0.5 * i / steps
                path.lineTo(lx - u(t), ty - v(t))
            }
            path.close()
        }

        val AGSL = """
uniform shader uBackdrop;
uniform float2 uSize;
uniform float2 uOffset;
uniform float uCorner;
uniform float uBevel;
uniform float2 uTilt;
uniform float uPress;
uniform float uAdapt;
uniform float2 uTouch;
uniform float uTouchAmt;

float sdSquircle(float2 p, float2 b, float r) {
    float n = 4.5;
    float2 q = abs(p) - b + r;
    float2 qp = max(q, float2(0.0, 0.0));
    float norm = pow(pow(qp.x, n) + pow(qp.y, n), 1.0 / n);
    return min(max(q.x, q.y), 0.0) + norm - r;
}

float2 clampSample(float2 viewPos) {
    float2 lo = float2(0.5, 0.5) - uOffset;
    float2 hi = uSize + uOffset - float2(0.5, 0.5);
    return clamp(viewPos, lo, hi) + uOffset;
}

half4 main(float2 fragCoord) {
    float2 p = fragCoord - uOffset;
    float2 halfSize = uSize * 0.5;
    float2 center = p - halfSize;
    float r = clamp(uCorner, 0.0, min(halfSize.x, halfSize.y));

    float d = sdSquircle(center, halfSize, r);
    float e = 1.25;
    float2 g = float2(
        sdSquircle(center + float2(e, 0.0), halfSize, r) - d,
        sdSquircle(center + float2(0.0, e), halfSize, r) - d
    );
    float glen = length(g);
    float2 n = glen > 0.000001 ? g / glen : float2(0.0, 0.0);

    float bevel = max(uBevel, 1.0) * mix(1.0, 0.86, uPress);
    float inward = clamp((-d) / bevel, 0.0, 1.0);
    float edge = 1.0 - inward;
    float h = sqrt(max(0.0, 1.0 - edge * edge));

    float3 N = normalize(float3(n * edge * 1.10, h + 0.32));
    float3 I = float3(0.0, 0.0, -1.0);
    float eta = 1.0 / 1.46;
    float cosi = -dot(N, I);
    float k = 1.0 - eta * eta * (1.0 - cosi * cosi);
    float3 T = k < 0.0 ? reflect(I, N) : eta * I + (eta * cosi - sqrt(k)) * N;
    float2 dir = T.xy / max(abs(T.z), 0.25);

    float shrinkBase = bevel * mix(0.050, 0.080, uPress);
    float2 centered = center / float2(max(halfSize.x, 1.0), max(halfSize.y, 1.0));
    float2 shrinkVec = -centered * shrinkBase;

    float strength = bevel * mix(0.28, 0.46, uPress) * edge * edge * edge;
    float2 basePos = p + shrinkVec + dir * strength;
    float disp = strength * mix(0.06, 0.14, uPress);
    half4 sR = uBackdrop.eval(clampSample(basePos + dir * disp));
    half4 sG = uBackdrop.eval(clampSample(basePos));
    half4 sB = uBackdrop.eval(clampSample(basePos - dir * disp));

    float3 fallback = mix(
        float3(0.06, 0.07, 0.09),
        float3(0.93, 0.94, 0.97),
        clamp(uAdapt, 0.0, 1.0)
    );
    float a = clamp(float(sG.a), 0.0, 1.0);
    float3 col = float3(float(sR.r), float(sG.g), float(sB.b)) + (1.0 - a) * fallback;

    half4 m = uBackdrop.eval(clampSample(p - n * (bevel * 1.15) * edge));
    float ma = clamp(float(m.a), 0.0, 1.0);
    float3 echo = float3(float(m.r), float(m.g), float(m.b)) + (1.0 - ma) * fallback;
    col = mix(col, echo, smoothstep(0.78, 1.0, edge) * 0.14);

    float luma = dot(col, float3(0.2126, 0.7152, 0.0722));
    col = luma + (col - luma) * 1.06;
    col = (col - 0.5) * 1.01 + 0.5;

    float darkAmt = 1.0 - smoothstep(0.05, 0.55, uAdapt);
    float lightAmt = smoothstep(0.45, 0.95, uAdapt);
    col = mix(col, col * float3(0.86, 0.88, 0.92), darkAmt * 0.35);
    col = mix(col, col * 0.96 + float3(0.04, 0.04, 0.045), lightAmt * 0.35);

    float film = smoothstep(0.78, 1.0, edge) * mix(0.015, 0.045, clamp(uAdapt, 0.0, 1.0));
    film *= mix(1.0, 1.25, uPress);
    col = mix(col, float3(1.0), clamp(film, 0.0, 1.0));

    float rimW = clamp(1.8 / max(bevel, 1.0), 0.02, 0.16);
    float rim = smoothstep(1.0 - rimW * 2.0, 1.0, edge);
    float fres = pow(1.0 - clamp(dot(N, float3(0.0, 0.0, 1.0)), 0.0, 1.0), 3.0);

    float2 lightDir = normalize(float2(-0.55, -0.83));
    float facing = clamp(dot(n, lightDir), -1.0, 1.0);
    float dirWeight = mix(0.22, 1.0, (facing + 1.0) * 0.5);
    float topBias = mix(0.85, 1.12, 1.0 - clamp(p.y / max(uSize.y, 1.0), 0.0, 1.0));
    float rimScale = mix(1.0, 0.82, clamp(uAdapt, 0.0, 1.0))
        * mix(1.0, 1.25, uPress) * topBias * dirWeight;
    col += float3(fres * 0.085 * rimScale);
    col += float3(rim * 0.15 * rimScale);
    float shadowSide = clamp(-facing, 0.0, 1.0);
    col -= float3(rim * 0.05 * shadowSide * mix(0.35, 1.0, lightAmt));

    float2 hlDefault = float2(
        uSize.x * (0.5 + uTilt.x * 0.28),
        uSize.y * (0.28 + uTilt.y * 0.20)
    );
    float2 hlTouch = float2(uTouch.x * uSize.x, uTouch.y * uSize.y);
    float2 hl = mix(hlDefault, hlTouch, clamp(uTouchAmt, 0.0, 1.0) * 0.85);
    float2 hd = (p - hl) / float2(uSize.x * 0.55, uSize.y * 1.10);
    float highlight = 1.0 - smoothstep(0.0, 0.9, length(hd));
    col += float3(highlight * mix(0.028, 0.050, uTouchAmt));

    float2 td = (p - hlTouch) / float2(
        max(uSize.x * 0.12, 1.0),
        max(uSize.y * 0.12, 1.0)
    );
    float touchCore = (1.0 - smoothstep(0.0, 1.0, length(td))) * uTouchAmt;
    col += float3(touchCore * 0.06);

    float2 c = centered;
    float core = 1.0 - smoothstep(0.0, 1.25, length(c));
    float glowGain = mix(0.06, 0.03, clamp(uAdapt, 0.0, 1.0)) * uPress;
    col += float3(core * glowGain);
    float edgeGlow = smoothstep(0.55, 1.0, edge) * uPress;
    col += float3(edgeGlow * 0.06 * mix(1.0, 0.8, clamp(uAdapt, 0.0, 1.0)));

    float topRim = (1.0 - smoothstep(0.0, 0.045, p.y / max(uSize.y, 1.0)))
        * smoothstep(0.0, 0.30, inward);
    col += float3(topRim * 0.04);

    float2 gp = p * 1.35;
    float grain = fract(sin(dot(gp, float2(12.9898, 78.233))) * 43758.5453) - 0.5;
    col += float3(grain * 0.003 * mix(1.0, 0.6, uPress));

    float mask = 1.0 - smoothstep(-1.5, 0.5, d);
    return half4(half3(clamp(col, 0.0, 1.0) * mask), mask);
}
"""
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
            blurEffect = null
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

    /**
     * 是否根据背景明暗自动映射子 View 的文字/图标颜色。
     *
     * 只影响「直接画在玻璃上」的控件（无背景或只有透明 ripple 背景），
     * 自带不透明底色的按钮、输入框保持原样，避免把黑字白底翻成白字白底。
     */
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
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val specPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val outlinePath = Path()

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
    private var shaderNodePad = Float.NaN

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
    private var effectPad = Float.NaN
    private var effectCorner = Float.NaN
    private var effectBevel = Float.NaN
    private var effectTiltX = Float.NaN
    private var effectTiltY = Float.NaN
    private var effectPress = Float.NaN
    private var effectAdapt = Float.NaN
    private var effectTouchX = Float.NaN
    private var effectTouchY = Float.NaN
    private var effectTouchAmt = Float.NaN

    private val blurNode = RenderNode("liquidGlassBlur")
    private val shaderNode = RenderNode("liquidGlassShader")
    private val blurRect = RectF()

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

    // 未采样前按暗底兜底：文字用浅色、tint 用暗色，与 hasSampledBackdrop / seekbar 语义一致。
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

    val isBackdropDark: Boolean get() = adaptLuma < DARK_LUMA_THRESHOLD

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
                // orientation[1] 是俯仰角（pitch），orientation[2] 是横滚角（roll），
                // 直接拿 rotation vector 分量会把「设备朝向」误当成「倾斜方向」。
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
        appContext = context.applicationContext
        setWillNotDraw(false)
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                buildSquirclePath(outlinePath, view.width.toFloat(), view.height.toFloat(), cornerPx)
                runCatching { outline.setPath(outlinePath) }
                    .onFailure { outline.setRoundRect(0, 0, view.width, view.height, cornerPx) }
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

    /**
     * 当前实例是否真的显示在屏幕上，供「内容变化通知」与「preDraw 预检」判断
     * 这次失效 / 重采有没有意义。
     *
     * 需同时满足：玻璃已启用且已挂载、自身与祖先可见、所在窗口在前台，并且在
     * 父链裁剪后仍与屏幕有交集。`windowVisibility` 用来排除后台 Activity 里
     * 仍挂在窗口树上的实例；`getGlobalVisibleRect` 会沿父链考虑父容器裁剪，
     * 用来排除 HorizontalPager 的非当前页、滚出 ScrollView 视口的卡片
     * （只要还有一部分可见就返回 true，不要求完整在视口内）。
     *
     * 只在主线程调用（通知、preDraw、绘制都在主线程），不额外加锁。
     */
    internal fun isActivelyVisible(): Boolean {
        if (!glassEnabled || !isAttachedToWindow) return false
        if (!isShown) return false
        if (windowVisibility != View.VISIBLE) return false
        return getGlobalVisibleRect(visibleRect)
    }

    /**
     * 离散通知已经清掉采样缓存后，把 preDraw 签名同步成当前值。
     *
     * 仅用于避免同一版本被「通知」与「preDrawWatcher」两条链路各失效一次；
     * 调用前 [invalidateBackdrop] 已把 lastSignature 清成哨兵，onDraw 仍会重采。
     * 若通知之后又发生滚动/布局变化，`backdropSignature` 会再次不同，watcher 仍能检测到。
     * 必须在 [invalidateBackdrop] 之后调用（后者会把签名清成哨兵值）。
     */
    internal fun syncPreDrawSignature(src: View) {
        lastPreDrawSignature = scrollSignature(src)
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
        shaderNodePad = Float.NaN
        shaderEffect = null
        invalidateBackdrop()
    }

    /**
     * 绘制前比对采样签名，变化就强制重采；静态背景额外按帧发出心跳。
     *
     * 设置页/我的页卡片把 overlaySource 设为页面 ScrollView，主界面播放条/底部导航
     * 的采样源 contentLayer 内部又嵌套了可滚动列表：滚动只改内层 View 的 scrollY，
     * 采样源自身签名可以长时间不变。启发式签名无法覆盖所有这类内层滚动，因此
     * 静态图片背景改用 [tickStaticHeartbeat] 按 [SpUtils.glassFrameIntervalMs]
     * 的节奏递增 [videoFrameVersion]，与视频背景的 [BackgroundVideoView.captureFrame]
     * 共用同一单一时钟，由本 watcher 逐帧驱动重采，不再依赖签名命中。
     *
     * 轻量滚动签名 [scrollSignature] 只覆盖滚动/位置/尺寸与版本号，不递归整棵
     * 视图树（[backdropSignature] 仍用于 onDraw 的精确重采判据）。离散通知
     * （[invalidateLiveInstances]）直接清缓存并同步该轻量签名，避免同版本被
     * 两条链路各失效一次。
     *
     * 注意**只能有一个 watcher**：两个 watcher 都读写 lastPreDrawSignature 时，
     * 先执行的那个会把它更新掉，后执行的永远看不到变化。
     */
    private val preDrawWatcher = android.view.ViewTreeObserver.OnPreDrawListener {
        val src = backdropSource
        if (src != null && isActivelyVisible()) {
            if (BackgroundVideoView.isMounted) {
                // 视频背景已有 captureFrame 的逐帧心跳，本 watcher 只负责签名变化。
                val sig = scrollSignature(src)
                if (sig != lastPreDrawSignature) {
                    // 必须清 lastSignature：只 invalidate 不够，refreshBackdropIfNeeded
                    // 仍会拿旧 lastSignature 比对而复用旧纹理。
                    // invalidateBackdrop 会把 lastPreDrawSignature 也清成哨兵值，所以要在
                    // 它之后再写回当前签名，否则下一帧 preDraw 会反复误判为「又变了」。
                    invalidateBackdrop()
                    lastPreDrawSignature = sig
                    invalidate()
                }
            } else {
                // 静态图片背景：按玻璃刷新率发心跳，让滚动中的玻璃与画面逐帧同步。
                tickStaticHeartbeat()
            }
        } else {
            // 不可见时不计算签名（省掉递归遍历），并把签名清成哨兵值：卡片切回当前页
            // 或滚回视口后，watcher 一定能检测到差异并立即重采，不会把离屏期间累积的
            // 旧视频帧显示出来。
            lastPreDrawSignature = Int.MIN_VALUE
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

    /**
     * 轻量签名：只取采样源/自身/overlay 的位置、滚动与版本号，不递归整棵视图树。
     *
     * 供 preDrawWatcher 每帧比对与离散通知后的签名同步使用；滚动时 scrollY /
     * selfLoc / overlay 的 scrollY 必然变化，既不会漏掉滚动帧，也不会把静止帧
     * 压成每帧整树递归。onDraw 仍用 [backdropSignature] 做精确重采判据。
     */
    private fun scrollSignature(src: View): Int {
        getLocationInWindow(selfLoc)
        var h = selfLoc[0] * 31 + selfLoc[1]
        h = h * 31 + src.width * 31 + src.height
        h = h * 31 + src.scrollX
        h = h * 31 + src.scrollY
        val overlay = overlaySource
        if (overlay != null && overlay !== src) {
            overlay.getLocationInWindow(overlayLoc)
            h = h * 31 + overlayLoc[0] * 31 + overlayLoc[1]
            h = h * 31 + overlay.scrollX
            h = h * 31 + overlay.scrollY
        }
        h = h * 31 + contentVersion
        h = h * 31 + backgroundVersion
        h = h * 31 + videoFrameVersion
        h = h * 31 + padPx.toInt()
        return h
    }

    /** 绘制阶段的精确签名：额外包含源/overlay 子树布局摘要。 */
    private fun backdropSignature(src: View): Int {
        getLocationInWindow(selfLoc)
        var h = scrollSignatureTree(src, 96) * 31 + selfLoc[0] * 31 + selfLoc[1]
        h = h * 31 + contentVersion
        h = h * 31 + backgroundVersion
        h = h * 31 + videoFrameVersion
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
        // 正在采集背景且本 View 就是采集发起者时，跳过自己的子 View：
        // 否则卡片/播放条自己的文字会被采进自己的玻璃背景，形成重影。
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

        var drawn = false
        if (canvas.isHardwareAccelerated && shaderSupported) {
            drawn = try {
                drawShaderPass(canvas, bmp)
            } catch (_: Throwable) {
                AppLog.d(TAG, "shader 绘制失败，回退模糊毛玻璃")
                shaderBroken = true
                false
            }
        }
        if (!drawn) drawFallback(canvas, bmp)

        drawSpecular(canvas)
        canvas.drawPath(clipPath, borderPaint)
    }

    private fun drawSolid(canvas: Canvas) {
        if (!solidWhenDisabled) return
        canvas.drawPath(clipPath, whitePaint)
        canvas.drawPath(clipPath, solidBorderPaint)
    }

    private fun drawCaptureProxy(canvas: Canvas) {
        // 玻璃启用时把自己当透明层：采集背景时不能把自己的玻璃/文字画回去。
        if (!glassEnabled) {
            drawSolid(canvas)
        }
    }

    private fun paddedWidth(): Float = width + 2f * padPx
    private fun paddedHeight(): Float = height + 2f * padPx

    @SuppressLint("NewApi")
    private fun drawShaderPass(canvas: Canvas, bmp: Bitmap): Boolean {
        val s = ensureShader() ?: return false

        s.setFloatUniform("uSize", width.toFloat(), height.toFloat())
        s.setFloatUniform("uOffset", padPx, padPx)
        s.setFloatUniform("uCorner", cornerPx)
        s.setFloatUniform("uBevel", bevelPx)
        s.setFloatUniform("uTilt", tiltX, tiltY)
        s.setFloatUniform("uPress", press)
        s.setFloatUniform("uAdapt", adaptLuma)
        s.setFloatUniform("uTouch", touchX, touchY)
        s.setFloatUniform("uTouchAmt", touchAmt)

        val bw = bmp.width
        val bh = bmp.height
        val nodeW = paddedWidth().toInt().coerceAtLeast(width)
        val nodeH = paddedHeight().toInt().coerceAtLeast(height)
        recordBlurNode(bmp, bw, bh)

        val reuseShaderNode = shaderNodeW == nodeW && shaderNodeH == nodeH &&
            shaderNodeBw == bw && shaderNodeBh == bh &&
            shaderNodePad == padPx &&
            shaderNodeGeneration == backdropGeneration &&
            shaderNode.hasDisplayList()
        if (!reuseShaderNode) {
            shaderNode.setPosition(0, 0, nodeW, nodeH)
            val nc = shaderNode.beginRecording(nodeW, nodeH)
            nc.scale(nodeW.toFloat() / bw, nodeH.toFloat() / bh)
            nc.drawRenderNode(blurNode)
            shaderNode.endRecording()
            shaderNodeW = nodeW
            shaderNodeH = nodeH
            shaderNodeBw = bw
            shaderNodeBh = bh
            shaderNodePad = padPx
            shaderNodeGeneration = backdropGeneration
        }
        shaderNode.setRenderEffect(ensureShaderEffect(s))

        val save = canvas.save()
        canvas.clipPath(clipPath)
        canvas.translate(-padPx, -padPx)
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
            effectPad == padPx &&
            effectCorner == cornerPx &&
            effectBevel == bevelPx &&
            effectTiltX == tiltX &&
            effectTiltY == tiltY &&
            effectPress == press &&
            effectAdapt == adaptLuma &&
            effectTouchX == touchX &&
            effectTouchY == touchY &&
            effectTouchAmt == touchAmt
        ) {
            return cached
        }
        val rebuilt = RenderEffect.createRuntimeShaderEffect(s, "uBackdrop")
        shaderEffect = rebuilt
        effectWidth = width
        effectHeight = height
        effectPad = padPx
        effectCorner = cornerPx
        effectBevel = bevelPx
        effectTiltX = tiltX
        effectTiltY = tiltY
        effectPress = press
        effectAdapt = adaptLuma
        effectTouchX = touchX
        effectTouchY = touchY
        effectTouchAmt = touchAmt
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

    /**
     * Android 12 及 shader 不可用时的降级路径：RenderNode 模糊 + 自适应半透明 tint。
     *
     * 不再退化成纯白块；采样框带 padding，所以模糊边缘也不会露黑边。
     */
    private fun drawFallback(canvas: Canvas, bmp: Bitmap) {
        val save = canvas.save()
        canvas.clipPath(clipPath)

        val ready = Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated &&
            runCatching { recordBlurNode(bmp, bmp.width, bmp.height) }.isSuccess

        val inner = canvas.save()
        val nodeW = paddedWidth()
        val nodeH = paddedHeight()
        canvas.translate(-padPx, -padPx)
        if (ready) {
            canvas.scale(nodeW / bmp.width, nodeH / bmp.height)
            canvas.drawRenderNode(blurNode)
        } else {
            canvas.scale(nodeW / bmp.width, nodeH / bmp.height)
            canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
        }
        canvas.restoreToCount(inner)

        updateTintPaints()
        canvas.drawRect(boundsF, tintPaint)
        canvas.restoreToCount(save)
    }

    private fun drawSpecular(canvas: Canvas) {
        if (shaderSupported && !shaderBroken && shader != null) return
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
        val dark = adaptLuma < DARK_LUMA_THRESHOLD
        tintPaint.color = if (dark) 0x1FFFFFFF else 0x33FFFFFF
        borderPaint.color = if (dark) 0x40FFFFFF else 0x26000000
        borderPaint.strokeWidth = density
    }

    /**
     * 每张卡各自把 [backdropSource] 重画一次再裁出自己这块 —— **这是基线路径，不要改成共享采样**。
     *
     * 曾试过"一帧只画一次源、各卡共裁一份快照"，实测三处回归（卡顿 / 背景重复绘制 /
     * 画面定格），且设置页的卡片与源不在同一坐标系，共享采样在那里必然错位。
     * 详细原因见类注释「⚠️ 不建议再改这套渲染逻辑」一节。
     */
    private fun refreshBackdropIfNeeded(): Bitmap? {
        val src = backdropSource ?: return backdrop
        if (width <= 0 || height <= 0) return backdrop
        if (capturingBackdrop) return backdrop

        // 绘制阶段的可见性保护：被 HorizontalPager 非当前页 / ScrollView 视口外
        // 裁剪的实例不必再做软件重绘与 getPixels 亮度采样，直接复用旧 backdrop。
        // 这里只采信 getGlobalVisibleRect 的否定结果（此时尺寸已确认有效）：
        // onDraw 能执行本身就说明本 View 正在参与绘制，若此刻再用 isShown /
        // windowVisibility 等完整判据，首次布局/首帧可能因状态尚未同步而把首次
        // 采样吞掉；而 getGlobalVisibleRect 明确返回 false 只表示已被父链裁剪在视口外。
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

    @SuppressLint("NewApi")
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
        val handled = super.dispatchTouchEvent(event)
        // 子 View 和自身都不消费时不会再有 UP/CANCEL 事件，立刻复位按压态，
        // 否则玻璃会一直停在"被按住"的缩放和发光上。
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
