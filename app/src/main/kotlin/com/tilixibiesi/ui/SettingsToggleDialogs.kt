package com.tilixibiesi.ui

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliAudioQuality
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SettingsStore
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.util.ContextUtils
import com.tilixibiesi.util.ToastUtils

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.widget.Button

class SettingsToggleDialogs(
    private val context: Context,
    private val showDialog: (AlertDialog.Builder) -> AlertDialog,
    private val onSearchModeChanged: () -> Unit,
    private val onClickFxChanged: () -> Unit,
    private val onSearchBtnStyleChanged: () -> Unit
) {

    private fun str(resId: Int, vararg args: Any): String =
        LanguageUtils.getString(context, resId, *args)

    fun showSaveAsDefaultDialog() {
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.btn_save_as_default))
                .setMessage(str(R.string.dialog_msg_save_default))
                .setPositiveButton(str(R.string.btn_ok)) { _, _ ->
                    SettingsStore.saveToFile(context)
                }
                .setNegativeButton(str(R.string.btn_cancel), null)
        )
    }

    fun showSearchBtnStyleDialog() {
        val isTransparent = SpUtils.isSearchBtnTransparentStyle(context)
        val message = if (isTransparent) str(R.string.dialog_msg_search_btn_restore)
        else str(R.string.dialog_msg_search_btn_transparent)
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.dialog_title_search_btn_style))
                .setMessage(message)
                .setPositiveButton(str(R.string.btn_ok)) { _, _ ->
                    SpUtils.setSearchBtnTransparentStyle(context, !isTransparent)
                    onSearchBtnStyleChanged()
                    ToastUtils.show(
                        context,
                        if (!isTransparent) str(R.string.toast_search_style_transparent)
                        else str(R.string.toast_search_style_restored)
                    )
                }
                .setNegativeButton(str(R.string.btn_cancel), null)
        )
    }

    fun showClickFxDialog() {
        val current = SpUtils.getClickFxEnabled(context)
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.dialog_title_click_fx))
                // 文案按「即将变成的状态」取：当前开着 -> 问是否关闭（已关闭的陈述）。
                .setMessage(
                    if (current) str(R.string.dialog_msg_click_fx_off)
                    else str(R.string.dialog_msg_click_fx_on)
                )
                .setPositiveButton(str(R.string.btn_ok)) { _, _ ->
                    SpUtils.setClickFxEnabled(context, !current)
                    onClickFxChanged()
                    ToastUtils.show(context, str(R.string.toast_click_fx_changed))
                }
                .setNegativeButton(str(R.string.btn_cancel), null)
        )
    }

    fun showAppOrientationDialog() {
        val orientations = intArrayOf(
            SpUtils.APP_ORIENTATION_FOLLOW_SYSTEM,
            SpUtils.APP_ORIENTATION_LANDSCAPE,
            SpUtils.APP_ORIENTATION_PORTRAIT
        )
        val labels = arrayOf(
            str(R.string.orientation_follow_system),
            str(R.string.orientation_landscape),
            str(R.string.orientation_portrait)
        )
        val messages = intArrayOf(
            R.string.dialog_msg_orientation_follow_system,
            R.string.dialog_msg_orientation_landscape,
            R.string.dialog_msg_orientation_portrait
        )
        val checked = orientations.indexOf(SpUtils.getAppOrientation(context)).coerceAtLeast(0)

        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.btn_app_orientation))
                .setSingleChoiceItems(labels, checked) { listDialog, which ->
                    listDialog.dismiss()
                    val target = orientations[which]
                    showDialog(
                        AlertDialog.Builder(context)
                            .setTitle(str(R.string.btn_app_orientation))
                            .setMessage(str(messages[which]))
                            .setPositiveButton(str(R.string.btn_ok)) { _, _ ->
                                SpUtils.saveAppOrientation(context, target)
                                ContextUtils.unwrapActivity(context)?.requestedOrientation =
                                    SpUtils.getScreenOrientation(context)
                                ToastUtils.show(context, str(R.string.toast_orientation_changed))
                            }
                            .setNegativeButton(str(R.string.btn_cancel), null)
                    )
                }
                .setNegativeButton(str(R.string.btn_cancel), null)
        )
    }

    fun showSearchModeDialog(btn: Button) {
        val current = SpUtils.getSearchMode(context)
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.dialog_title_switch_search_mode))
                .setMessage(
                    if (current) str(R.string.dialog_msg_search_mode_page)
                    else str(R.string.dialog_msg_search_mode_button)
                )
                .setPositiveButton(str(R.string.btn_ok)) { _, _ ->
                    SpUtils.saveSearchMode(context, !current)
                    btn.text = if (!current) str(R.string.btn_toggle_search_page)
                    else str(R.string.btn_toggle_search_button)
                    onSearchModeChanged()
                    ToastUtils.show(context, str(R.string.toast_click_fx_changed))
                }
                .setNegativeButton(str(R.string.btn_cancel), null)
        )
    }

    fun showVolumeKeySwitchDialog(btn: Button) {
        val current = SpUtils.getVolumeKeySwitch(context)
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.dialog_title_volume_key_switch))
                .setMessage(
                    if (current) str(R.string.dialog_msg_volume_key_on)
                    else str(R.string.dialog_msg_volume_key_off)
                )
                .setPositiveButton(str(R.string.btn_ok)) { _, _ ->
                    val newMode = !current
                    SpUtils.saveVolumeKeySwitch(context, newMode)
                    btn.text = if (newMode) str(R.string.btn_volume_key_switch_on)
                    else str(R.string.btn_volume_key_switch_off)
                    ToastUtils.show(
                        context,
                        if (newMode) str(R.string.toast_volume_key_enabled)
                        else str(R.string.toast_volume_key_disabled)
                    )
                }
                .setNegativeButton(str(R.string.btn_cancel), null)
        )
    }

    fun showBiliAudioQualityDialog(btn: Button) {
        val qualities = BiliAudioQuality.entries
        val labels = qualities.map { str(it.labelRes) }.toTypedArray()
        val current = BiliAudioQuality.fromSetting(SpUtils.getBiliAudioQuality(context))
        val checked = qualities.indexOf(current).coerceAtLeast(0)

        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.dialog_title_bili_audio_quality))
                .setSingleChoiceItems(labels, checked) { dialog, which ->
                    val quality = qualities[which]
                    SpUtils.saveBiliAudioQuality(context, quality.id)
                    updateBiliAudioQualityButtonText(btn)
                    dialog.dismiss()
                    ToastUtils.show(
                        context,
                        str(R.string.toast_bili_audio_quality_changed, str(quality.labelRes))
                    )
                    MusicPlayerService.refreshAudioQuality(context)
                }
                .setNegativeButton(str(R.string.btn_cancel), null)
        )
    }

    fun updateBiliAudioQualityButtonText(btn: Button) {
        val quality = BiliAudioQuality.fromSetting(SpUtils.getBiliAudioQuality(context))
        btn.text = str(R.string.btn_bili_audio_quality, str(quality.labelRes))
    }

    fun showSwitchPlayModeDialog(btn: Button) {
        val modes = context.resources.getStringArray(R.array.audio_focus_modes).toList()
        val checked = when (SpUtils.getAudioFocusMode(context)) {
            SpUtils.AUDIO_FOCUS_CALL_LEVEL -> 0
            SpUtils.AUDIO_FOCUS_FULL_EXCLUSIVE -> 1
            else -> 2
        }
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.dialog_title_audio_focus))
                .setSingleChoiceItems(modes.toTypedArray(), checked) { dialog, which ->
                    val newMode = when (which) {
                        0 -> SpUtils.AUDIO_FOCUS_CALL_LEVEL
                        1 -> SpUtils.AUDIO_FOCUS_FULL_EXCLUSIVE
                        else -> SpUtils.AUDIO_FOCUS_TRANSIENT
                    }
                    SpUtils.saveAudioFocusMode(context, newMode)
                    btn.text = str(R.string.btn_play_mode_format, modes[which])
                    dialog.dismiss()
                    ToastUtils.show(context, str(R.string.toast_play_mode_changed, modes[which]))
                    context.startService(Intent(context, MusicPlayerService::class.java).apply {
                        action = MusicPlayerService.ACTION_UPDATE_FOCUS_MODE
                    })
                }
                .setNegativeButton(str(R.string.btn_cancel), null)
        )
    }
}
