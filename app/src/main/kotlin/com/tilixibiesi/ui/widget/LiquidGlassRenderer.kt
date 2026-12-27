package com.tilixibiesi.ui.widget

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Build

/**
 * [LiquidGlassLayout] 向 API 31+ 渲染实现提供帧状态的只读接口。
 *
 * 之所以用接口 + 可复用的 [GlassFrameState] 快照取值，而不是每帧传一长串参数：
 * - 缓存判据（宽度、padding、圆角、tilt/press/touch/adapt、backdropGeneration）
 *   直接取自原字段，数值语义与原实现逐项一致；
 * - 快照对象只建一次，每帧只写字段，不产生额外对象分配，保持原有性能特征。
 *
 * 本接口只出现 API 21 已有的类型（Int/Float/Path/RectF/Paint），API 21 加载安全。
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

/**
 * [GlassRendererHost] 的唯一实现：一块可复用的帧状态快照，由 [LiquidGlassLayout] 在
 * 每次绘制前写入当前字段值。
 *
 * 为什么不让外层用匿名对象实现 host：匿名类访问外层 `private` 成员会生成合成访问器，
 * 在 `warningsAsErrors` + baseline 下新增 `SyntheticAccessor` 告警。这里只用 API 21
 * 已有类型，按帧复用同一个实例，不做额外分配。
 */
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
 * Android 12+（API 31）液态玻璃的渲染实现接口。
 *
 * 所有 API>21 的渲染类型（`RenderNode` / `RenderEffect` / `RuntimeShader`）及其缓存状态
 * 都隔离在实现类 [Api31GlassRenderer] 中。外层 [LiquidGlassLayout] 只持有本接口，
 * 字段/方法签名里不出现任何 API>21 的类；实现类只在 [createGlassRenderer] 的
 * `Build.VERSION.SDK_INT >= 31` 分支里才被实例化，API 21 不会解析或初始化它。
 */
internal interface GlassRenderer {
    /** 与原 companion 的懒加载探测等价：API 33+ 且 `RuntimeShader(GLASS_AGSL)` 创建成功。 */
    val shaderSupported: Boolean

    /** 着色器路径是否已真正生效（决定 `drawSpecular` 是否跳过纯 Canvas 高光层）。 */
    fun isShaderActive(): Boolean

    /** `shaderEffect` 是否已建立（`animatePress` 用它复刻原先 `shaderEffect == null` 的判断）。 */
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

/**
 * 创建 API 31+ 的渲染实现；API 21–30 返回 null。
 *
 * 这是整个工程里唯一实例化 [Api31GlassRenderer] 的地方，且 `new` 只出现在
 * `SDK_INT >= 31` 分支内：API 21 上该类不会被解析/加载，从而不会触发
 * `RenderNode` / `RenderEffect` / `RuntimeShader` 的 NoClassDefFoundError。
 */
internal fun createGlassRenderer(host: GlassRendererHost): GlassRenderer? {
    if (Build.VERSION.SDK_INT >= 31) {
        return Api31GlassRenderer(host)
    }
    return null
}
