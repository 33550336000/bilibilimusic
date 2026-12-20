package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils

import android.widget.Button

/**
 * 玻璃刷新率按钮标签的统一刷新入口。
 *
 * 帧率可能被多处修改：刷新率对话框（预设档 / 自定义输入）、设置视频背景时按视频
 * 帧率自动设置。这些地方都调用这里，避免各自复制一份 `text = ...` 而漏改或不一致。
 */
internal fun SettingsPage.refreshGlassFpsLabel(button: Button? = null) {
    val target = button ?: pageView?.findViewById(R.id.btn_glass_refresh_fps) ?: return
    val fps = SpUtils.getGlassRefreshFps(this)
        .coerceIn(SpUtils.GLASS_FPS_MIN, SpUtils.GLASS_FPS_144)
    target.text = LanguageUtils.getString(this, R.string.btn_glass_refresh_fps, fps)
}
