package com.tilixibiesi.ui.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build

/**
 * [LiquidGlassLayout] 向 API 31+ 渲染实现提供帧状态的只读接口；
 * 由可复用的 [GlassFrameState] 实现，每帧只写字段不分配对象。
 * 只出现 API 21 已有类型，API 21 加载安全。
 */
internal interface GlassRendererHost {
    /** 与 `View.width` 等价；独立命名避免与 View 的 final getWidth 冲突。 */
    val glassWidth: Int
    val glassHeight: Int
    val glassPadPx: Float
    val glassCornerPx: Float
    val glassBevelPx: Float
    val glassTiltX: Float
    val glassTiltY: Float
    val glassPress: Float
    val glassTouchX: Float
    val glassTouchY: Float
    val glassTouchAmt: Float
    val glassAdaptLuma: Float
    val glassBackdropGeneration: Int

    /** 已换算成像素的模糊半径：`blurRadiusDp * density / DOWNSCALE`。 */
    val glassBlurRadiusPx: Float

    /** 当前裁剪用 squircle 路径（外层 [LiquidGlassLayout.ensureClipPath] 每帧保证最新）。 */
    val glassClipPath: Path

    /** 当前玻璃边界矩形（供 `drawFallback` 画 tint 矩形）。 */
    val glassBoundsF: RectF

    /** 当前自适应 tint 画笔（供 `drawFallback` 叠加半透明底色）。 */
    val glassTintPaint: Paint
}

/** [GlassRendererHost] 的唯一实现：由 [LiquidGlassLayout] 每帧写入的可复用帧状态快照。 */
internal class GlassFrameState(
    override val glassClipPath: Path,
    override val glassBoundsF: RectF,
    override val glassTintPaint: Paint
) : GlassRendererHost {
    override var glassWidth: Int = 0
    override var glassHeight: Int = 0
    override var glassPadPx: Float = 0f
    override var glassCornerPx: Float = 0f
    override var glassBevelPx: Float = 0f
    override var glassTiltX: Float = 0f
    override var glassTiltY: Float = 0f
    override var glassPress: Float = 0f
    override var glassTouchX: Float = 0.5f
    override var glassTouchY: Float = 0.5f
    override var glassTouchAmt: Float = 0f
    override var glassAdaptLuma: Float = 0f
    override var glassBackdropGeneration: Int = 0
    override var glassBlurRadiusPx: Float = 0f
}

/**
 * Android 12+（API 31）渲染实现接口；所有 API>21 类型与缓存状态隔离在 [Api31GlassRenderer]。
 * 外层 [LiquidGlassLayout] 只持本接口；实现类只在 [createGlassRenderer] 的 SDK>=31 分支实例化。
 */
internal interface GlassRenderer {
    /** API 33+ 且 `RuntimeShader(GLASS_AGSL)` 创建成功。 */
    val shaderSupported: Boolean

    /** 着色器路径是否已真正生效（决定 `drawSpecular` 是否跳过纯 Canvas 高光层）。 */
    fun isShaderActive(): Boolean

    /** `shaderEffect` 是否已建立（[LiquidGlassLayout.animatePress] 用它决定是否播动画）。 */
    fun hasShaderEffect(): Boolean

    /** 着色器通道：返回 true 表示已画完，false 交给降级路径。 */
    fun drawShaderPass(canvas: Canvas, bmp: Bitmap): Boolean

    /** 降级路径：RenderNode 模糊 + 自适应半透明 tint（仅 API 31+ 可达）。 */
    fun drawFallback(canvas: Canvas, bmp: Bitmap)

    /** 着色器绘制抛异常时由外层通知，后续不再尝试 shader 路径。 */
    fun markShaderBroken()

    /** `blurRadiusDp` 变化后丢弃缓存的模糊 RenderEffect，下次绘制重建。 */
    fun resetBlurEffect()

    /** 卸载时清理 RenderNode 位置与着色器节点/effect 缓存。 */
    fun release()
}

/** 创建 API 31+ 渲染实现；API 21–30 返回 null。唯一实例化 [Api31GlassRenderer] 处，保证 API 21 不加载新 API 类。 */
internal fun createGlassRenderer(host: GlassRendererHost): GlassRenderer? {
    if (Build.VERSION.SDK_INT >= 31) {
        return Api31GlassRenderer(host)
    }
    return null
}
