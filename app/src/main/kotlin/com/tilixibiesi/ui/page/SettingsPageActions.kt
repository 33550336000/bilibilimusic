package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SettingsStore
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.BackgroundHelper
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.ShareHelper
import com.tilixibiesi.util.ToastUtils
import com.tilixibiesi.util.VideoFpsProbe

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.SeekBar
import android.widget.TextView

import java.util.Locale

private const val TAG = "SettingsPageActions"

private const val SETTINGS_REQUEST_PICK_PORTRAIT_BG = 1005

private const val SETTINGS_REQUEST_PICK_LANDSCAPE_BG = 1007

private const val SETTINGS_REQUEST_EXPORT_LOG = 1006

internal fun SettingsPage.showExportLogDialog() {
    val page = this
    showMaterialDialog(
        AlertDialog.Builder(page)
            .setTitle(LanguageUtils.getString(page, R.string.btn_export_log))
            .setMessage(LanguageUtils.getString(page, R.string.dialog_msg_export_log))
            .setPositiveButton(LanguageUtils.getString(page, R.string.btn_export)) { _, _ ->
                page.exportLogToDocument()
            }
            .setNeutralButton(LanguageUtils.getString(page, R.string.now_playing_share)) { _, _ ->
                page.shareLogFile()
            }
            .setNegativeButton(LanguageUtils.getString(page, R.string.btn_cancel), null)
    )
}

private fun SettingsPage.shareLogFile() {
    if (AppLog.isEmpty()) {
        ToastUtils.show(this, LanguageUtils.getString(this, R.string.toast_log_export_failed))
        return
    }
    ShareHelper.shareLog(this, AppLog.defaultFileName())
}

private fun SettingsPage.exportLogToDocument() {
    if (AppLog.isEmpty()) {
        ToastUtils.show(this, LanguageUtils.getString(this, R.string.toast_log_export_failed))
        return
    }
    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "text/plain"
        putExtra(Intent.EXTRA_TITLE, AppLog.defaultFileName())
    }
    try {
        startActivityForResult(intent, SETTINGS_REQUEST_EXPORT_LOG)
    } catch (e: android.content.ActivityNotFoundException) {
        AppLog.d(TAG, "未找到可处理导出的应用")
        ToastUtils.show(this, LanguageUtils.getString(this, R.string.toast_no_file_picker))
    }
}

internal fun SettingsPage.handleExportLogResult(
    requestCode: Int,
    resultCode: Int,
    data: Intent?
): Boolean {
    if (requestCode != SETTINGS_REQUEST_EXPORT_LOG) return false
    if (resultCode != Activity.RESULT_OK || data == null) return true
    val uri = data.data ?: return true
    AppExecutors.io.execute {
        val ok = runCatching {
            contentResolver.openOutputStream(uri)?.use { out ->
                AppLog.writeTo(out) > 0
            } ?: false
        }.getOrDefault(false)
        runOnUiThread {
            if (activity.isDestroyed) return@runOnUiThread
            ToastUtils.show(
                this,
                LanguageUtils.getString(
                    this,
                    if (ok) R.string.toast_log_export_saved else R.string.toast_log_export_failed
                )
            )
        }
    }
    return true
}

internal fun SettingsPage.showDefaultBackgroundDialog() {
    if (pageView == null) return
    val fontColor = FontUtils.color(this)
    lateinit var dialogRef: AlertDialog
    val dialog = showMaterialDialog(
        AlertDialog.Builder(this)
            .setTitle(LanguageUtils.getString(this, R.string.btn_select_default_bg))
            .setView(
                DialogHelper.buildOptionRowsView(
                    this,
                    fontColor,
                    listOf(
                        DialogHelper.OptionRow(
                            R.string.bg_option_portrait,
                            defaultBgStateRes(portrait = true)
                        ) {
                            dialogRef.dismiss()
                            pickDefaultBackground(portrait = true)
                        },
                        DialogHelper.OptionRow(
                            R.string.bg_option_landscape,
                            defaultBgStateRes(portrait = false)
                        ) {
                            dialogRef.dismiss()
                            pickDefaultBackground(portrait = false)
                        },
                        DialogHelper.OptionRow(R.string.bg_option_unify) {
                            dialogRef.dismiss()
                            showUnifyDefaultBackgroundDialog()
                        }
                    )
                )
            )
            .setPositiveButton(LanguageUtils.getString(this, R.string.btn_close), null)
    )
    dialogRef = dialog
}

private fun SettingsPage.defaultBgStateRes(portrait: Boolean): Int {
    val path = BackgroundHelper.resolveDefaultBackgroundPath(this, landscape = !portrait)
    return if (path.isEmpty()) R.string.bg_state_unset else R.string.bg_state_set
}

internal fun SettingsPage.showUnifyDefaultBackgroundDialog() {
    if (pageView == null) return
    val fontColor = FontUtils.color(this)
    lateinit var dialogRef: AlertDialog
    val dialog = showMaterialDialog(
        AlertDialog.Builder(this)
            .setTitle(LanguageUtils.getString(this, R.string.dialog_title_unify_bg))
            .setView(
                DialogHelper.buildOptionRowsView(
                    this,
                    fontColor,
                    listOf(
                        DialogHelper.OptionRow(
                            R.string.bg_unify_portrait,
                            showChevron = false
                        ) {
                            dialogRef.dismiss()
                            unifyDefaultBackground(usePortraitForBoth = true)
                        },
                        DialogHelper.OptionRow(
                            R.string.bg_unify_landscape,
                            showChevron = false
                        ) {
                            dialogRef.dismiss()
                            unifyDefaultBackground(usePortraitForBoth = false)
                        },
                        DialogHelper.OptionRow(
                            R.string.btn_cancel,
                            showChevron = false
                        ) {
                            dialogRef.dismiss()
                            // 取消只关掉这一层，回到上一个选项弹窗
                            showDefaultBackgroundDialog()
                        }
                    )
                )
            )
            .setOnCancelListener {
                // 返回键取消同样回到选项弹窗，不要全部关掉
                pageView?.post { showDefaultBackgroundDialog() }
            }
    )
    dialogRef = dialog
}

private fun SettingsPage.unifyDefaultBackground(usePortraitForBoth: Boolean) {
    val page = this
    AppExecutors.io.execute {
        val newName = BackgroundHelper.unifyDefaultBackground(page, usePortraitForBoth)
        page.runOnUiThread {
            if (page.pageView == null) return@runOnUiThread
            if (newName != null) {
                page.applyBackground()
                LiquidGlassLayout.notifyContentChanged()
                ToastUtils.show(
                    page,
                    LanguageUtils.getString(
                        page,
                        if (usePortraitForBoth) R.string.toast_bg_unified_portrait
                        else R.string.toast_bg_unified_landscape
                    )
                )
            } else {
                ToastUtils.show(page, LanguageUtils.getString(page, R.string.toast_bg_unify_missing))
            }
            // 回到选项弹窗，方便立刻看到两个方向的「已设置」状态
            page.showDefaultBackgroundDialog()
        }
    }
}

internal fun SettingsPage.pickDefaultBackground(portrait: Boolean) {
    val intents = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = "*/*"
        putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("image/*", "video/*"))
        putExtra(Intent.EXTRA_ALLOW_MULTIPLE, false)
    }
    try {
        startActivityForResult(
            intents,
            if (portrait) SETTINGS_REQUEST_PICK_PORTRAIT_BG else SETTINGS_REQUEST_PICK_LANDSCAPE_BG
        )
    } catch (e: android.content.ActivityNotFoundException) {
        AppLog.d(TAG, "未找到可用的文件选择器")
        ToastUtils.show(this, LanguageUtils.getString(this, R.string.toast_no_file_picker))
    }
}

internal fun SettingsPage.handlePickDefaultBackgroundResult(
    requestCode: Int,
    resultCode: Int,
    data: Intent?
): Boolean {
    val portrait = when (requestCode) {
        SETTINGS_REQUEST_PICK_PORTRAIT_BG -> true
        SETTINGS_REQUEST_PICK_LANDSCAPE_BG -> false
        else -> return false
    }
    if (resultCode != Activity.RESULT_OK || data == null) return true
    val uri = data.data ?: return true
    // copyDefaultBackground 会把用户选的图完整复制进存储根（可能几十 MB），
    // 放在结果回调的主线程上做会直接卡住界面。
    val page = this
    val prefix = if (portrait) AppPaths.DEFAULT_BG_PORTRAIT_PREFIX else AppPaths.DEFAULT_BG_LANDSCAPE_PREFIX
    val strRes = if (portrait) R.string.toast_bg_portrait_set else R.string.toast_bg_landscape_set
    AppExecutors.io.execute {
        val newPath = SettingsStore.copyDefaultBackground(page, uri, prefix)
        // 视频背景：按帧率自动设置玻璃刷新率（图片不处理）。
        // MediaMetadataRetriever 有文件 I/O，和复制背景一起放在 IO 线程，
        // 只把探测结果带回 UI，避免在主线程上再卡一次。
        val videoFps = if (newPath != null && (
                page.contentResolver.getType(uri)?.startsWith("video/") == true ||
                    newPath.substringAfterLast('.', "").lowercase() in
                    setOf("mp4", "mkv", "webm", "3gp", "mov")
                )) {
            VideoFpsProbe.probe(java.io.File(AppPaths.defaultBackgroundDir(), newPath).absolutePath)
        } else null
        page.runOnUiThread {
            if (page.pageView == null) return@runOnUiThread
            if (newPath != null) {
                if (portrait) SpUtils.saveDefaultBackgroundPortraitPath(page, newPath)
                else SpUtils.saveDefaultBackgroundLandscapePath(page, newPath)
                page.applyBackground()
                LiquidGlassLayout.notifyContentChanged()
                ToastUtils.show(page, LanguageUtils.getString(page, strRes))
                videoFps?.let { fps ->
                    SpUtils.setGlassRefreshFps(page, fps)
                    page.refreshGlassFpsLabel()
                    ToastUtils.show(
                        page,
                        LanguageUtils.getString(page, R.string.toast_glass_fps_from_video)
                    )
                }
            }
        }
    }
    return true
}

internal fun SettingsPage.restoreDefaultSettings() {
    val page = this
    page.showMaterialDialog(
        AlertDialog.Builder(page)
            .setTitle(LanguageUtils.getString(page, R.string.btn_restore_default))
            .setMessage(LanguageUtils.getString(page, R.string.dialog_msg_restore_default))
            .setPositiveButton(LanguageUtils.getString(page, R.string.btn_ok)) { _, _ ->
                val defaultBg = SpUtils.getDefaultBackgroundPath(page)
                SpUtils.clearAll(page)
                if (defaultBg.isNotEmpty()) SpUtils.saveDefaultBackgroundPath(page, defaultBg)

                SettingsStore.deleteSettingsFile()

                page.resetFontAndBackgroundControls()
                page.resetDialogStyleControls()
                page.resetToggleButtonLabels()

                page.applyBackground()
                LiquidGlassLayout.notifyContentChanged()
                page.activity.requestedOrientation = SpUtils.getScreenOrientation(page)
                ToastUtils.show(page, LanguageUtils.getString(page, R.string.toast_settings_restored))
            }
            .setNegativeButton(LanguageUtils.getString(page, R.string.btn_cancel), null)
    )
}

private fun SettingsPage.resetFontAndBackgroundControls() {
    SpUtils.saveBackgroundAlpha(this, 100)
    findViewById<SeekBar>(R.id.sb_background_alpha)?.progress = 100
    findViewById<TextView>(R.id.tv_alpha_value)?.text =
        LanguageUtils.getString(this, R.string.current_brightness, 100)

    val defaultColor = Color.parseColor(SpUtils.DEFAULT_FONT_COLOR)
    beginFontColorSync()
    findViewById<EditText>(R.id.et_font_color)?.let {
        it.setText(SpUtils.DEFAULT_FONT_COLOR)
        it.setTextColor(defaultColor)
    }
    endFontColorSync()
    SpUtils.saveFontColor(this, SpUtils.DEFAULT_FONT_COLOR)
    applyFontColorToPicker(defaultColor)
    findViewById<TextView>(R.id.tv_font_color_preview)?.text =
        LanguageUtils.getString(this, R.string.current_color, SpUtils.DEFAULT_FONT_COLOR)

    SpUtils.saveFontSize(this, 15)
    findViewById<SeekBar>(R.id.sb_font_size)?.progress = 15
    findViewById<EditText>(R.id.et_font_size_input)?.setText(
        String.format(Locale.getDefault(), "%d", 15)
    )
    findViewById<TextView>(R.id.tv_font_size_preview)?.apply {
        text = LanguageUtils.getString(this@resetFontAndBackgroundControls, R.string.current_font_size, 15)
        textSize = 15f
    }
}

private fun SettingsPage.resetDialogStyleControls() {
    SpUtils.saveDialogBgColor(this, "#FFFFFF")
    SpUtils.saveDialogFontColor(this, "")
    SpUtils.saveDialogAlpha(this, 100)

    val white = Color.WHITE
    applyDialogBgColorToPicker(white)
    findViewById<TextView>(R.id.tv_dialog_bg_preview)?.text =
        LanguageUtils.getString(this, R.string.current_color, "#FFFFFF")
    findViewById<View>(R.id.view_dialog_bg_sample)?.setBackgroundColor(white)

    val globalFontColor = FontUtils.color(this)
    applyDialogFontColorToPicker(globalFontColor)
    findViewById<TextView>(R.id.tv_dialog_font_preview)?.text =
        LanguageUtils.getString(
            this,
            R.string.current_dialog_font_global_format,
            SpUtils.getFontColor(this)
        )
    findViewById<View>(R.id.view_dialog_font_sample)?.setBackgroundColor(globalFontColor)

    findViewById<SeekBar>(R.id.sb_dialog_alpha)?.progress = 100
    findViewById<TextView>(R.id.tv_dialog_alpha_preview)?.text =
        LanguageUtils.getString(this, R.string.current_alpha, 100)
}

private fun SettingsPage.resetToggleButtonLabels() {
    findViewById<Button>(R.id.btn_volume_key_switch)?.text =
        LanguageUtils.getString(this, R.string.btn_volume_key_switch_off)
    findViewById<Button>(R.id.btn_toggle_search_mode)?.text =
        LanguageUtils.getString(this, R.string.btn_toggle_search_page)
    findViewById<Button>(R.id.btn_switch_play_mode)?.text =
        LanguageUtils.getString(
            this,
            R.string.btn_play_mode_format,
            LanguageUtils.getString(this, R.string.play_mode_exclusive_strong)
        )
    findViewById<Button>(R.id.btn_bili_audio_quality)?.let {
        refreshBiliAudioQualityLabel(it)
    }
    MusicPlayerService.refreshAudioQuality(this)

    updateBottomNavButtonText()
    updateLiquidGlassButtonText()
    updateAutoCacheButtonText()
    updateToggleStyleLabels()
}

private fun SettingsPage.updateToggleStyleLabels() {
    refreshToggleLabel(
        R.id.btn_liquid_glass_cards,
        R.string.btn_liquid_glass_cards_on,
        R.string.btn_liquid_glass_cards_off,
        SpUtils.getLiquidGlassCardsEnabled(this)
    )
    refreshToggleLabel(
        R.id.btn_main_add_button,
        R.string.btn_main_add_button_on,
        R.string.btn_main_add_button_off,
        SpUtils.isMainAddButtonVisible(this)
    )
    refreshToggleLabel(
        R.id.btn_main_delete_button,
        R.string.btn_main_delete_button_on,
        R.string.btn_main_delete_button_off,
        SpUtils.isMainDeleteButtonVisible(this)
    )
}

private fun SettingsPage.refreshToggleLabel(buttonId: Int, onRes: Int, offRes: Int, enabled: Boolean) {
    findViewById<Button>(buttonId)?.text =
        LanguageUtils.getString(this, if (enabled) onRes else offRes)
}
