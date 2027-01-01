package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.data.FootprintUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SettingsSchema
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.ui.widget.HsvColorPicker
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.ToastUtils

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView

import java.util.Locale

/** 「更多设置」页：由 [R.id.btn_more_settings] 进入，承载「显示 / 背景 / 数据工具」三张卡片。
 *
 * 复用 [SettingsPage] 的布局 inflate、卡片玻璃、折叠区块、弹窗与动作；
 * 本类负责字体/背景/弹窗样式/自动缓存/数据工具控件的绑定与刷新。
 */
class MoreSettingsPage(base: Context) : SettingsPage(base, R.layout.activity_more_settings) {

    /** 本页布局 [R.layout.activity_more_settings] 的三张卡片；不可沿用父类的 SETTINGS_CARD_IDS。 */
    override val cardIds: IntArray
        get() = MORE_SETTINGS_CARD_IDS

    override fun initView() {
        initFontSection()
        initMoreSliders()
        initDialogStyleSection()
        initToolsSection()
    }

    private fun initFontSection() {
        val containerFontColor = view<FrameLayout>(R.id.container_font_color)
        etFontColor = view<EditText>(R.id.et_font_color)
        val labelFontColor = view<TextView>(R.id.label_font_color)
        setupFloatingLabel(containerFontColor, labelFontColor, etFontColor)
        val containerFontSize = view<FrameLayout>(R.id.container_font_size)
        etFontSizeInput = view<EditText>(R.id.et_font_size_input)
        val labelFontSize = view<TextView>(R.id.label_font_size)
        setupFloatingLabel(containerFontSize, labelFontSize, etFontSizeInput)

        val sbFontColorHue = view<SeekBar>(R.id.sb_font_color_hue)
        tvFontColorPreview = view<TextView>(R.id.tv_font_color_preview)
        fontColorPicker = HsvColorPicker(
            sbFontColorHue,
            view(R.id.sb_font_color_saturation),
            view(R.id.sb_font_color_value),
            resources.displayMetrics.density * 18f
        )
        fontColorPicker.onColorChanged = { color ->
            applyPickedFontColor(color)
        }

        etFontColor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (etFontColorSyncing) return
                val text = s.toString().trim()
                if (text.isEmpty()) return
                try {
                    val color = Color.parseColor(text)
                    etFontColorSyncing = true
                    fontColorPicker.setColor(color)
                    etFontColorSyncing = false
                    applyPickedFontColor(color, syncInput = false)
                } catch (_: Exception) {
                    AppLog.d(TAG, "解析字体颜色失败")
                    etFontColorSyncing = false
                }
            }
        })

        sbFontSize = view<SeekBar>(R.id.sb_font_size)
        tvFontSizePreview = view<TextView>(R.id.tv_font_size_preview)
        sbBackgroundAlpha = view<SeekBar>(R.id.sb_background_alpha)
        tvAlphaValue = view<TextView>(R.id.tv_alpha_value)
        view<Button>(R.id.btn_select_default_background).setOnClickListener { showDefaultBackgroundDialog() }
    }

    /** 初始化字号、背景透明度滑块与字号输入框，拖动/输入时实时预览并保存。 */
    private fun initMoreSliders() {
        sbFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                // 仅用户拖动才改字号；程序化 setProgress 由调用方自行刷新预览。
                if (!fromUser) return
                // API21 上 SeekBar 下限恒为 0，先钳到 [SettingsSchema.FONT_SIZE_MIN] 再预览/回填/保存。
                val size = progress.coerceIn(SettingsSchema.FONT_SIZE_MIN, SettingsSchema.FONT_SIZE_MAX)
                // 低于下限时把滑块位置拉回下限（回调 fromUser=false，上面已直接返回）。
                if (size != progress) seekBar.progress = size
                tvFontSizePreview.text = LanguageUtils.getString(this@MoreSettingsPage, R.string.current_font_size, size)
                tvFontSizePreview.textSize = size.toFloat()
                etFontSizeInput.setText(String.format(Locale.getDefault(), "%d", size))
                SpUtils.saveFontSize(this@MoreSettingsPage, size)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })

        etFontSizeInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val str = s.toString().trim()
                if (TextUtils.isEmpty(str)) return
                try {
                    val size = str.toInt()
                    if (size <= 0) etFontSizeInput.error = LanguageUtils.getString(this@MoreSettingsPage, R.string.error_font_size_positive)
                    else {
                        sbFontSize.progress = size.coerceIn(SettingsSchema.FONT_SIZE_MIN, sbFontSize.max)
                        tvFontSizePreview.text = LanguageUtils.getString(this@MoreSettingsPage, R.string.current_font_size, size)
                        tvFontSizePreview.textSize = size.toFloat()
                        SpUtils.saveFontSize(this@MoreSettingsPage, size)
                    }
                } catch (e: NumberFormatException) {
                    AppLog.d(TAG, "字体大小输入非法: ${e.message}")
                    etFontSizeInput.error = LanguageUtils.getString(this@MoreSettingsPage, R.string.error_invalid_number)
                }
            }
        })

        sbBackgroundAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                tvAlphaValue.text = LanguageUtils.getString(this@MoreSettingsPage, R.string.current_brightness, progress)
                if (fromUser) {
                    SpUtils.saveBackgroundAlpha(this@MoreSettingsPage, progress)
                    applyBackground()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
    }

    private fun initDialogStyleSection() {
        val sbDialogBgHue = view<SeekBar>(R.id.sb_dialog_bg_hue)
        val tvDialogBgPreview = view<TextView>(R.id.tv_dialog_bg_preview)
        val viewDialogBgSample = view<View>(R.id.view_dialog_bg_sample)

        val sbDialogFontHue = view<SeekBar>(R.id.sb_dialog_font_hue)
        val tvDialogFontPreview = view<TextView>(R.id.tv_dialog_font_preview)
        val viewDialogFontSample = view<View>(R.id.view_dialog_font_sample)
        val btnDialogFontFollowGlobal = view<Button>(R.id.btn_dialog_font_follow_global)

        val sbDialogAlpha = view<SeekBar>(R.id.sb_dialog_alpha)
        val tvDialogAlphaPreview = view<TextView>(R.id.tv_dialog_alpha_preview)

        dialogBgColorPicker = HsvColorPicker(
            sbDialogBgHue,
            view(R.id.sb_dialog_bg_saturation),
            view(R.id.sb_dialog_bg_value),
            resources.displayMetrics.density * 18f
        )
        dialogBgColorPicker.onColorChanged = { color ->
            val hex = String.format("#%06X", 0xFFFFFF and color)
            tvDialogBgPreview.text = LanguageUtils.getString(this@MoreSettingsPage, R.string.current_color, hex)
            viewDialogBgSample.setBackgroundColor(color)
            SpUtils.saveDialogBgColor(this@MoreSettingsPage, hex)
        }

        dialogFontColorPicker = HsvColorPicker(
            sbDialogFontHue,
            view(R.id.sb_dialog_font_saturation),
            view(R.id.sb_dialog_font_value),
            resources.displayMetrics.density * 18f
        )
        dialogFontColorPicker.onColorChanged = { color ->
            val hex = String.format("#%06X", 0xFFFFFF and color)
            tvDialogFontPreview.text = LanguageUtils.getString(this@MoreSettingsPage, R.string.current_color, hex)
            viewDialogFontSample.setBackgroundColor(color)
            SpUtils.saveDialogFontColor(this@MoreSettingsPage, hex)
        }

        btnDialogFontFollowGlobal.setOnClickListener {
            SpUtils.saveDialogFontColor(this@MoreSettingsPage, "")
            val globalColor = FontUtils.color(this@MoreSettingsPage)
            dialogFontColorPicker.setColor(globalColor)
            tvDialogFontPreview.text = getString(
                R.string.current_dialog_font_global_format,
                SpUtils.getFontColor(this@MoreSettingsPage)
            )
            viewDialogFontSample.setBackgroundColor(globalColor)
        }

        sbDialogAlpha.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                tvDialogAlphaPreview.text = LanguageUtils.getString(this@MoreSettingsPage, R.string.current_alpha, progress)
                SpUtils.saveDialogAlpha(this@MoreSettingsPage, progress)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {}
            override fun onStopTrackingTouch(seekBar: SeekBar) {}
        })
    }

    /** 初始化「数据工具」卡片：自动缓存、歌单足迹、清理缓存、发送通知、导出日志。 */
    private fun initToolsSection() {
        // 自动缓存的确认文案资源不遵循 _on/_off 约定，故手写而不走 [SettingsPage.setupToggleButton]。
        val btnAutoCache = view<Button>(R.id.btn_auto_cache)
        updateAutoCacheButtonText()
        btnAutoCache.setOnClickListener {
            val current = SpUtils.isAutoCacheEnabled(this)
            val message = if (current)
                LanguageUtils.getString(this@MoreSettingsPage, R.string.dialog_msg_confirm_disable_auto_cache)
            else
                LanguageUtils.getString(this@MoreSettingsPage, R.string.dialog_msg_confirm_enable_auto_cache)
            showMaterialDialog(
                AlertDialog.Builder(this)
                    .setTitle(LanguageUtils.getString(this@MoreSettingsPage, R.string.btn_auto_cache))
                    .setMessage(message)
                    .setPositiveButton(LanguageUtils.getString(this@MoreSettingsPage, R.string.btn_ok)) { _, _ ->
                        SpUtils.setAutoCacheEnabled(this, !current)
                        updateAutoCacheButtonText()
                        ToastUtils.show(this@MoreSettingsPage,
                            if (!current) LanguageUtils.getString(this@MoreSettingsPage, R.string.toast_auto_cache_enabled)
                            else LanguageUtils.getString(this@MoreSettingsPage, R.string.toast_auto_cache_disabled)
                        )
                    }
                    .setNegativeButton(LanguageUtils.getString(this@MoreSettingsPage, R.string.btn_cancel), null)
            )
        }

        view<Button>(R.id.btn_playlist_footprint).setOnClickListener {
            storageDialogs.showFootprintDialog(
                LanguageUtils.getString(this@MoreSettingsPage, R.string.dialog_title_footprint_playlist),
                FootprintUtils.readPlaylistFootprints(this@MoreSettingsPage)
            ) {
                FootprintUtils.clearPlaylistFootprints()
                ToastUtils.show(this@MoreSettingsPage, LanguageUtils.getString(this@MoreSettingsPage, R.string.toast_playlist_footprint_cleared))
            }
        }

        view<Button>(R.id.btn_clear_cache).setOnClickListener { storageDialogs.showCacheManager() }
        view<Button>(R.id.btn_send_notification).setOnClickListener { showSendNotificationDialog() }
        view<Button>(R.id.btn_export_log).setOnClickListener { showExportLogDialog() }
    }

    override fun loadCurrentSettings() {
        loadInitialSettings { applyMoreSettingsControlsToUI() }
    }

    /** 每次显示时按偏好刷新控件并重应用卡片玻璃，与恢复默认/玻璃开关变化保持同步。 */
    override fun onPageShow() {
        super.onPageShow()
        applyMoreSettingsControlsToUI()
        applyCardGlass()
        reapplyCollapsedSections()
    }

    override fun initialFocusView(): View? = findViewById<View>(R.id.et_font_color)

    /** 刷新本页控件后将字号滑块位置钳到 [SettingsSchema.FONT_SIZE_MIN]..[SettingsSchema.FONT_SIZE_MAX]；
     * 已保存的输入框字号本身不变，仅对齐滑块显示位置（API21 无 android:min）。
     */
    private fun applyMoreSettingsControlsToUI() {
        applyMoreSettingsToUI()
        sbFontSize.progress = SpUtils.getFontSize(this)
            .coerceIn(SettingsSchema.FONT_SIZE_MIN, SettingsSchema.FONT_SIZE_MAX)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (handlePickDefaultBackgroundResult(requestCode, resultCode, data)) return
        if (handleExportLogResult(requestCode, resultCode, data)) return
    }

    private companion object {
        private const val TAG = "MoreSettingsPage"

        private val MORE_SETTINGS_CARD_IDS = intArrayOf(
            R.id.title_section_display,
            R.id.title_section_background,
            R.id.title_section_tools
        )
    }
}
