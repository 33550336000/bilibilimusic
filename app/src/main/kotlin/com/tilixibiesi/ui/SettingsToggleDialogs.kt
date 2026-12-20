package com.tilixibiesi.ui

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliAudioQuality
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SettingsStore
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.util.ContextUtils
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.ToastUtils

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.text.InputType
import android.widget.Button
import android.widget.EditText

class SettingsToggleDialogs(
    private val context: Context,
    /** 展示一个已装配好的对话框。返回值刻意不暴露：调用方几乎都不需要它，
     *  暴露出来只会让 7 处调用点各自产生"返回值未使用"的噪音。 */
    private val showDialog: (AlertDialog.Builder) -> Unit,
    private val onSearchModeChanged: () -> Unit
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

    /** 选择液态玻璃视频背景的抓帧/刷新目标帧率。 */
    fun showGlassRefreshFpsDialog(btn: Button) {
        val fpsOptions = intArrayOf(
            SpUtils.GLASS_FPS_30,
            SpUtils.GLASS_FPS_60,
            SpUtils.GLASS_FPS_10,
            SpUtils.GLASS_FPS_120,
            SpUtils.GLASS_FPS_144
        )
        val labels = arrayOf(
            str(R.string.glass_fps_30),
            str(R.string.glass_fps_60),
            str(R.string.glass_fps_10),
            str(R.string.glass_fps_120),
            str(R.string.glass_fps_144),
            str(R.string.glass_fps_custom)
        )
        val current = SpUtils.getGlassRefreshFps(context)
        // 自定义值不在预设列表里时，默认高亮末尾的「自定义…」项。
        val checked = fpsOptions.indexOf(current).takeIf { it >= 0 } ?: labels.lastIndex
        showDialog(
            AlertDialog.Builder(context)
                .setTitle(str(R.string.dialog_title_glass_refresh_fps))
                .setSingleChoiceItems(labels, checked) { listDialog, which ->
                    listDialog.dismiss()
                    if (which == labels.lastIndex) {
                        val input = EditText(context).apply {
                            inputType = InputType.TYPE_CLASS_NUMBER
                            hint = str(R.string.hint_glass_fps_custom)
                            setTextColor(FontUtils.color(context))
                            setHintTextColor(FontUtils.dimmed(context))
                            background = context.resources.getDrawable(R.drawable.edittext_bg, null)
                            setPadding(12, 12, 12, 12)
                        }
                        showDialog(
                            AlertDialog.Builder(context)
                                .setTitle(str(R.string.dialog_title_glass_fps_custom))
                                .setView(input)
                                .setPositiveButton(str(R.string.btn_ok)) { _, _ ->
                                    val value = input.text.toString().trim().toIntOrNull()
                                    if (value == null || value !in SpUtils.GLASS_FPS_MIN..SpUtils.GLASS_FPS_144) {
                                        ToastUtils.show(
                                            context,
                                            str(R.string.toast_glass_fps_custom_invalid)
                                        )
                                        return@setPositiveButton
                                    }
                                    SpUtils.setGlassRefreshFps(context, value)
                                    btn.text = str(R.string.btn_glass_refresh_fps, value)
                                    ToastUtils.show(
                                        context,
                                        str(R.string.toast_glass_refresh_fps_changed)
                                    )
                                }
                                .setNegativeButton(str(R.string.btn_cancel), null)
                        )
                    } else {
                        val target = fpsOptions[which]
                        SpUtils.setGlassRefreshFps(context, target)
                        btn.text = str(R.string.btn_glass_refresh_fps, target)
                        ToastUtils.show(context, str(R.string.toast_glass_refresh_fps_changed))
                    }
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
                    ToastUtils.show(context, str(R.string.toast_search_mode_changed))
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
