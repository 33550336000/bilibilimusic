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

/** 进程级单次探测 AGSL 着色器能力；API 31/32 直接短路为 false。 */
internal val glassShaderSupported: Boolean by lazy { probeGlassShader() }

@SuppressLint("NewApi")
private fun probeGlassShader(): Boolean =
    Build.VERSION.SDK_INT >= 33 && runCatching { RuntimeShader(GLASS_AGSL) }.isSuccess

/**
 * Android 12+ 液态玻璃渲染实现：RenderNode 模糊、着色器通道与降级毛玻璃路径。
 * 签名含 API>21 类型，只能由 [createGlassRenderer] 在 SDK>=31 分支实例化；
 * 外层只持 [GlassRenderer] 接口（见 [LiquidGlassLayout]）。
 */
@SuppressLint("NewApi")
internal class Api31GlassRenderer(
    private val host: GlassRendererHost
) : GlassRenderer {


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
        s.setFloatUniform("uAdapt", host.glassAdaptLuma)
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
     * 构建/复用包裹 `uBackdrop` 的 RenderEffect。`createRuntimeShaderEffect` 在创建瞬间快照 uniform，
     * 缓存判据必须包含 tilt/press/touch/adapt 等全部 uniform，否则按压动画与视差冻结（见 AGENTS.md 已知陷阱）。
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
            effectAdapt == host.glassAdaptLuma &&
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
        effectAdapt = host.glassAdaptLuma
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

    /** Android 12 及 shader 不可用时的降级路径：RenderNode 模糊 + 自适应半透明 tint；仅 API 31+ 可达。 */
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
