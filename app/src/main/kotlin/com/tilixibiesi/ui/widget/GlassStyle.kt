package com.tilixibiesi.ui.widget

import com.tilixibiesi.R

import android.graphics.drawable.ColorDrawable
import android.view.View

/**
 * 一块液态玻璃容器的外观配置。
 *
 * 各站点的玻璃外观此前是散落在 MainPagerActivity（底栏）/ PlaybackBar /
 * SettingsPage（含 MoreSettingsPage）/ MePage 里的同一组赋值，抽成数据类后由
 * [applyGlassStyle] 统一应用，避免改一个站点漏一个。
 *
 * @property cornerDp 圆角半径（dp）
 * @property blurDp 模糊半径（dp）
 * @property adaptiveContent 是否按背景明暗自动映射文字/图标颜色
 * @property tiltEnabled 是否启用陀螺仪视差
 * @property pressEnabled 是否启用按压反馈
 * @property solidWhenDisabled 无法绘制玻璃时是否画实色底
 * @property fallbackBgRes 关闭玻璃时使用的背景资源
 * @property disabledBackgroundColor 关闭玻璃时改用该纯色背景；非 null 时覆盖 [fallbackBgRes]。
 *   底部导航栏关闭玻璃时用的是 `0xCC000000` 纯色而不是半透明卡片底，保留这一差异。
 */
data class GlassStyle(
    val cornerDp: Float,
    val blurDp: Float,
    val adaptiveContent: Boolean,
    val tiltEnabled: Boolean = true,
    val pressEnabled: Boolean = true,
    val solidWhenDisabled: Boolean = false,
    val fallbackBgRes: Int = R.drawable.card_background_semi,
    val disabledBackgroundColor: Int? = null
)

/** 按 [style] 配置玻璃外观；赋值顺序保证 setter 副作用可控：
 * [LiquidGlassLayout.backdropSource] detach/attach 采样 watcher，
 * [LiquidGlassLayout.adaptiveContent] post [LiquidGlassLayout.refreshContentTint]，
 * [LiquidGlassLayout.glassEnabled] invalidate 并更新倾斜传感器。
 *
 * 调用方仍各自负责其后的 refreshContentTint() / invalidateGlassBackdrop() / notifyContentChanged()。
 * @param enabled 是否启用玻璃（调用方按设置与 [LiquidGlassLayout.isAvailable] 计算）
 * @param backdrop 采样源；null 时保持 [LiquidGlassLayout.backdropSource] 不变
 * @param overlay 叠加层采样源；null 时不修改 [LiquidGlassLayout.overlaySource]
 * @param styleWhenDisabled 关闭玻璃时是否仍应用 tilt/press/corner/blur/backdrop/overlay：
 *   底栏与播放条为 true，设置页/我的页卡片为 false（只切回卡片底）
 */
fun LiquidGlassLayout.applyGlassStyle(
    enabled: Boolean,
    backdrop: View?,
    overlay: View?,
    style: GlassStyle,
    styleWhenDisabled: Boolean = true
) {
    if (enabled) {
        if (backdrop != null) backdropSource = backdrop
        if (overlay != null) overlaySource = overlay
        tiltEnabled = style.tiltEnabled
        pressEnabled = style.pressEnabled
        cornerRadiusDp = style.cornerDp
        blurRadiusDp = style.blurDp
        solidWhenDisabled = style.solidWhenDisabled
        background = null
        glassEnabled = true
        adaptiveContent = style.adaptiveContent
        return
    }

    if (styleWhenDisabled) {
        if (backdrop != null) backdropSource = backdrop
        if (overlay != null) overlaySource = overlay
        tiltEnabled = style.tiltEnabled
        pressEnabled = style.pressEnabled
        cornerRadiusDp = style.cornerDp
        blurRadiusDp = style.blurDp
    }
    solidWhenDisabled = style.solidWhenDisabled
    background = style.disabledBackgroundColor?.let { ColorDrawable(it) }
        ?: resources.getDrawable(style.fallbackBgRes, null)
    glassEnabled = false
    adaptiveContent = false
}
