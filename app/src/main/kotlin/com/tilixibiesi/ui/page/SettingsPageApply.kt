package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.util.FontUtils

import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView

import java.util.Locale

/**
 * 按当前偏好统一刷新设置页上所有「显示状态由偏好决定」的控件。
 *
 * 这是设置页控件文案的唯一刷新入口：
 * - 二态开关（自动加载默认设置、底部导航、液态玻璃总开关/卡片、主页加入/删除按钮、
 *   今日时长）由 [setupToggleButton] 注册到 [SettingsPage.toggleRefreshers] 的闭包刷新；
 * - 其余非开关项（音量键、搜索模式与调整搜索按钮可见性、播放模式、应用方向、
 *   玻璃刷新率、播放音质、自动缓存）在这里按偏好直接刷新。
 *
 * 所有查询都走可空 `findViewById`：`MoreSettingsPage` 继承 [SettingsPage] 但布局里没有
 * 这些设置页专属控件，不能用会抛异常的 [SettingsPage.view] 强取。
 */
internal fun SettingsPage.refreshSettingsControls() {
    // 二态开关：setupToggleButton 绑定时注册的 refreshLabel 闭包
    toggleRefreshers.forEach { it() }

    findViewById<Button>(R.id.btn_volume_key_switch)?.text =
        if (SpUtils.getVolumeKeySwitch(this))
            LanguageUtils.getString(this, R.string.btn_volume_key_switch_on)
        else
            LanguageUtils.getString(this, R.string.btn_volume_key_switch_off)

    val searchMode = SpUtils.getSearchMode(this)
    findViewById<Button>(R.id.btn_toggle_search_mode)?.text =
        if (searchMode)
            LanguageUtils.getString(this, R.string.btn_toggle_search_page)
        else
            LanguageUtils.getString(this, R.string.btn_toggle_search_button)
    findViewById<Button>(R.id.btn_adjust_search_button)?.visibility =
        if (searchMode) View.GONE else View.VISIBLE

    val modeText = when (SpUtils.getAudioFocusMode(this)) {
        SpUtils.AUDIO_FOCUS_CALL_LEVEL ->
            LanguageUtils.getString(this, R.string.play_mode_exclusive_strong)
        SpUtils.AUDIO_FOCUS_FULL_EXCLUSIVE ->
            LanguageUtils.getString(this, R.string.play_mode_full_medium)
        SpUtils.AUDIO_FOCUS_TRANSIENT ->
            LanguageUtils.getString(this, R.string.play_mode_transient_weak)
        else -> LanguageUtils.getString(this, R.string.play_mode_default)
    }
    findViewById<Button>(R.id.btn_switch_play_mode)?.text =
        LanguageUtils.getString(this, R.string.btn_play_mode_format, modeText)

    // 应用方向按钮没有「当前方向」动态文案，只有静态标题；这里统一重设，
    // 保证首屏/重刷与语言包覆盖结果一致。
    findViewById<Button>(R.id.btn_app_orientation)?.text =
        LanguageUtils.getString(this, R.string.btn_app_orientation)

    refreshGlassFpsLabel()

    findViewById<Button>(R.id.btn_bili_audio_quality)?.let {
        refreshBiliAudioQualityLabel(it)
    }
    // 自动缓存按钮在 MoreSettingsPage 布局里；设置页布局没有该 id，这里是空操作，
    // 更多设置页继承刷新时则能顺带刷新它（applyMoreSettingsToUI 仍会自己刷新）。
    updateAutoCacheButtonText()
}

internal fun SettingsPage.applySettingsToUI() {
    refreshSettingsControls()
    // 控件文字/可见性刷新后主动通知玻璃重新采样
    LiquidGlassLayout.notifyContentChanged()
}

/** [MoreSettingsPage] 自己的刷新入口：字体、背景透明度、弹窗样式、自动缓存按钮。 */
internal fun MoreSettingsPage.applyMoreSettingsToUI() {
    applyFontControlsFromSettings()
    applyDialogStyleFromSettings()
    updateAutoCacheButtonText()
    LiquidGlassLayout.notifyContentChanged()
}

internal fun SettingsPage.applyFontControlsFromSettings() {
    val savedColor = SpUtils.getFontColor(this)
    val parsedColor = runCatching { Color.parseColor(savedColor) }
        .getOrElse { Color.parseColor(SpUtils.DEFAULT_FONT_COLOR) }

    beginFontColorSync()
    findViewById<EditText>(R.id.et_font_color)?.let {
        it.setText(savedColor)
        it.setTextColor(parsedColor)
    }
    endFontColorSync()
    applyFontColorToPicker(parsedColor)
    findViewById<TextView>(R.id.tv_font_color_preview)?.text =
        LanguageUtils.getString(this, R.string.current_color, savedColor)

    val fontSize = SpUtils.getFontSize(this)
    findViewById<SeekBar>(R.id.sb_font_size)?.progress = fontSize
    findViewById<EditText>(R.id.et_font_size_input)?.setText(
        String.format(Locale.getDefault(), "%d", fontSize)
    )
    findViewById<TextView>(R.id.tv_font_size_preview)?.apply {
        text = LanguageUtils.getString(
            this@applyFontControlsFromSettings,
            R.string.current_font_size,
            fontSize
        )
        textSize = fontSize.toFloat()
    }

    val alpha = SpUtils.getBackgroundAlpha(this)
    findViewById<SeekBar>(R.id.sb_background_alpha)?.progress = alpha
    findViewById<TextView>(R.id.tv_alpha_value)?.text =
        LanguageUtils.getString(this, R.string.current_brightness, alpha)
}

internal fun SettingsPage.applyDialogStyleFromSettings() {
    val dialogBgColor = SpUtils.getDialogBgColor(this)
    runCatching { Color.parseColor(dialogBgColor) }.getOrNull()?.let { color ->
        applyDialogBgColorToPicker(color)
        findViewById<TextView>(R.id.tv_dialog_bg_preview)?.text =
            LanguageUtils.getString(this, R.string.current_color, dialogBgColor)
        findViewById<View>(R.id.view_dialog_bg_sample)?.setBackgroundColor(color)
    }

    val dialogFontColor = SpUtils.getDialogFontColor(this)
    if (dialogFontColor.isEmpty()) {
        val globalColor = FontUtils.color(this)
        applyDialogFontColorToPicker(globalColor)
        findViewById<TextView>(R.id.tv_dialog_font_preview)?.text =
            LanguageUtils.getString(
                this,
                R.string.current_dialog_font_global_format,
                SpUtils.getFontColor(this)
            )
        findViewById<View>(R.id.view_dialog_font_sample)?.setBackgroundColor(globalColor)
    } else {
        runCatching { Color.parseColor(dialogFontColor) }.getOrNull()?.let { color ->
            applyDialogFontColorToPicker(color)
            findViewById<TextView>(R.id.tv_dialog_font_preview)?.text =
                LanguageUtils.getString(this, R.string.current_color, dialogFontColor)
            findViewById<View>(R.id.view_dialog_font_sample)?.setBackgroundColor(color)
        }
    }

    val dialogAlpha = SpUtils.getDialogAlpha(this)
    findViewById<SeekBar>(R.id.sb_dialog_alpha)?.progress = dialogAlpha
    findViewById<TextView>(R.id.tv_dialog_alpha_preview)?.text =
        LanguageUtils.getString(this, R.string.current_alpha, dialogAlpha)
}

internal fun SettingsPage.updateAutoCacheButtonText() {
    findViewById<Button>(R.id.btn_auto_cache)?.text =
        if (SpUtils.isAutoCacheEnabled(this))
            LanguageUtils.getString(this, R.string.btn_auto_cache_on)
        else
            LanguageUtils.getString(this, R.string.btn_auto_cache_off)
}
