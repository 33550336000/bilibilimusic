package com.tilixibiesi.ui.widget

import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build

private const val TAG = "LiquidGlassLayout"

/** 传给着色器的 uAdapt 量化步长：抑制微小亮度抖动导致的 RenderEffect 频繁重建。 */
private const val ADAPT_SHADER_QUANTUM = 0.04f

/**
 * 与原 LiquidGlassLayout companion 的 `shaderSupported` 等价：整个进程只探测一次
 * `GLASS_AGSL` 能否创建 RuntimeShader；API 31/32 直接短路为 false。
 *
 * 放文件顶层 `internal`（而不是 private companion 字段）有两个原因：保持跨实例的
 * 进程级单次探测语义；避免访问 private 成员生成合成访问器而被 lint 报新的
 * SyntheticAccessor。它所在文件只在 API 31+ 实例化 [Api31GlassRenderer] 时才会被加载。
 */
internal val glassShaderSupported: Boolean by lazy { probeGlassShader() }

@SuppressLint("NewApi")
private fun probeGlassShader(): Boolean =
    Build.VERSION.SDK_INT >= 33 && runCatching { RuntimeShader(GLASS_AGSL) }.isSuccess

/**
 * Android 12+（API 31）的液态玻璃渲染实现：从 [LiquidGlassLayout] 拆出的 RenderNode
 * 模糊、RenderEffect 着色器通道与降级毛玻璃路径，数值与缓存判据逐项保持原实现。
 *
 * **API 21 安全前提**：本类字段/方法签名里出现 `RenderNode` / `RenderEffect` /
 * `RuntimeShader`，因此只能由 [createGlassRenderer] 在 `SDK_INT >= 31` 分支里实例化；
 * 外层只持有 [GlassRenderer] 接口，不直接引用本类。
 */
@SuppressLint("NewApi")
internal class Api31GlassRenderer(
    private val host: GlassRendererHost
) : GlassRenderer {

    // ---- 以下 API>21 的渲染缓存状态原先都在 LiquidGlassLayout 里，现整体迁入 ----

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

    private var shaderNodeW = -1
    private var shaderNodeH = -1
    private var shaderNodeBw = -1
    private var shaderNodeBh = -1
    private var shaderNodeGeneration = -1
    private var shaderNodePad = Float.NaN

    private var blurNodeGeneration = -1
    private var blurNodeW = -1
    private var blurNodeH = -1

    /** 最近一次写进 uAdapt 的量化值；参与 ensureShaderEffect 的缓存判据。 */
    private var shaderAdapt = Float.NaN

    private val blurNode = RenderNode("liquidGlassBlur")
    private val shaderNode = RenderNode("liquidGlassShader")
    private val blurRect = RectF()
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)

    override val shaderSupported: Boolean get() = glassShaderSupported

    override fun isShaderActive(): Boolean =
        shaderSupported && !shaderBroken && shader != null

    override fun hasShaderEffect(): Boolean = shaderEffect != null

    override fun markShaderBroken() {
        shaderBroken = true
    }

    override fun resetBlurEffect() {
        blurEffect = null
    }

    override fun release() {
        bestEffort {
            if (blurNode.hasDisplayList()) blurNode.setPosition(0, 0, 0, 0)
            if (shaderNode.hasDisplayList()) shaderNode.setPosition(0, 0, 0, 0)
        }
        blurNodeGeneration = -1
        shaderNodeGeneration = -1
        shaderAdapt = Float.NaN
        shaderNodeW = -1
        shaderNodeH = -1
        shaderNodeBw = -1
        shaderNodeBh = -1
        shaderNodePad = Float.NaN
        shaderEffect = null
    }

    private fun paddedWidth(): Float = host.glassWidth + 2f * host.glassPadPx
    private fun paddedHeight(): Float = host.glassHeight + 2f * host.glassPadPx

    override fun drawShaderPass(canvas: Canvas, bmp: Bitmap): Boolean {
        val s = ensureShader() ?: return false

        s.setFloatUniform("uSize", host.glassWidth.toFloat(), host.glassHeight.toFloat())
        s.setFloatUniform("uOffset", host.glassPadPx, host.glassPadPx)
        s.setFloatUniform("uCorner", host.glassCornerPx)
        s.setFloatUniform("uBevel", host.glassBevelPx)
        s.setFloatUniform("uTilt", host.glassTiltX, host.glassTiltY)
        s.setFloatUniform("uPress", host.glassPress)
        // 量化 uAdapt：背景明暗小幅抖动不重建 RenderEffect，避免玻璃观感闪烁。
        val adaptQuantized =
            (host.glassAdaptLuma / ADAPT_SHADER_QUANTUM).toInt() * ADAPT_SHADER_QUANTUM
        s.setFloatUniform("uAdapt", adaptQuantized)
        shaderAdapt = adaptQuantized
        s.setFloatUniform("uTouch", host.glassTouchX, host.glassTouchY)
        s.setFloatUniform("uTouchAmt", host.glassTouchAmt)

        val bw = bmp.width
        val bh = bmp.height
        val nodeW = paddedWidth().toInt().coerceAtLeast(host.glassWidth)
        val nodeH = paddedHeight().toInt().coerceAtLeast(host.glassHeight)
        recordBlurNode(bmp, bw, bh)

        val generation = host.glassBackdropGeneration
        val reuseShaderNode = shaderNodeW == nodeW && shaderNodeH == nodeH &&
            shaderNodeBw == bw && shaderNodeBh == bh &&
            shaderNodePad == host.glassPadPx &&
            shaderNodeGeneration == generation &&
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
            shaderNodePad = host.glassPadPx
            shaderNodeGeneration = generation
        }
        shaderNode.setRenderEffect(ensureShaderEffect(s))

        val save = canvas.save()
        canvas.clipPath(host.glassClipPath)
        canvas.translate(-host.glassPadPx, -host.glassPadPx)
        canvas.drawRenderNode(shaderNode)
        canvas.restoreToCount(save)
        return true
    }

    /**
     * 构建（或复用）包裹 `uBackdrop` 着色器的 RenderEffect。
     *
     * ⚠️ `createRuntimeShaderEffect` 在创建瞬间**快照** uniform，之后 `setFloatUniform`
     * 不会回写；因此缓存判据必须包含 tilt/press/touch/adapt 等所有 uniform，删掉会让
     * 按压动画与陀螺仪视差冻结（见 AGENTS.md 已知陷阱）。
     */
    private fun ensureShaderEffect(s: RuntimeShader): RenderEffect {
        val cached = shaderEffect
        if (cached != null &&
            effectWidth == host.glassWidth &&
            effectHeight == host.glassHeight &&
            effectPad == host.glassPadPx &&
            effectCorner == host.glassCornerPx &&
            effectBevel == host.glassBevelPx &&
            effectTiltX == host.glassTiltX &&
            effectTiltY == host.glassTiltY &&
            effectPress == host.glassPress &&
            effectAdapt == shaderAdapt &&
            effectTouchX == host.glassTouchX &&
            effectTouchY == host.glassTouchY &&
            effectTouchAmt == host.glassTouchAmt
        ) {
            return cached
        }
        val rebuilt = RenderEffect.createRuntimeShaderEffect(s, "uBackdrop")
        shaderEffect = rebuilt
        effectWidth = host.glassWidth
        effectHeight = host.glassHeight
        effectPad = host.glassPadPx
        effectCorner = host.glassCornerPx
        effectBevel = host.glassBevelPx
        effectTiltX = host.glassTiltX
        effectTiltY = host.glassTiltY
        effectPress = host.glassPress
        effectAdapt = shaderAdapt
        effectTouchX = host.glassTouchX
        effectTouchY = host.glassTouchY
        effectTouchAmt = host.glassTouchAmt
        return rebuilt
    }

    private fun recordBlurNode(bmp: Bitmap, bw: Int, bh: Int) {
        val radius = host.glassBlurRadiusPx

        val generation = host.glassBackdropGeneration
        val reused = blurNodeW == bw && blurNodeH == bh &&
            blurNodeGeneration == generation && blurEffectRadius == radius &&
            blurNode.hasDisplayList()
        if (!reused) {
            blurNode.setPosition(0, 0, bw, bh)
            val bc = blurNode.beginRecording(bw, bh)
            blurRect.set(0f, 0f, bw.toFloat(), bh.toFloat())
            bc.drawBitmap(bmp, null, blurRect, bitmapPaint)
            blurNode.endRecording()
            blurNodeW = bw
            blurNodeH = bh
            blurNodeGeneration = generation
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
     * 本实现只在 API 31+ 可达，因此这里不再出现 API21 无法解析的 RenderNode 调用。
     */
    override fun drawFallback(canvas: Canvas, bmp: Bitmap) {
        val save = canvas.save()
        canvas.clipPath(host.glassClipPath)

        val ready = Build.VERSION.SDK_INT >= 31 && canvas.isHardwareAccelerated &&
            runCatching { recordBlurNode(bmp, bmp.width, bmp.height) }.isSuccess

        val inner = canvas.save()
        val nodeW = paddedWidth()
        val nodeH = paddedHeight()
        canvas.translate(-host.glassPadPx, -host.glassPadPx)
        if (ready) {
            canvas.scale(nodeW / bmp.width, nodeH / bmp.height)
            canvas.drawRenderNode(blurNode)
        } else {
            canvas.scale(nodeW / bmp.width, nodeH / bmp.height)
            canvas.drawBitmap(bmp, 0f, 0f, bitmapPaint)
        }
        canvas.restoreToCount(inner)

        canvas.drawRect(host.glassBoundsF, host.glassTintPaint)
        canvas.restoreToCount(save)
    }

    private fun ensureShader(): RuntimeShader? {
        if (Build.VERSION.SDK_INT < 33) return null
        if (shaderBroken) return null
        shader?.let { return it }
        return try {
            RuntimeShader(GLASS_AGSL).also { shader = it }
        } catch (_: Throwable) {
            AppLog.d(TAG, "创建 RuntimeShader 失败，回退纯色")
            shaderBroken = true
            null
        }
    }
}
