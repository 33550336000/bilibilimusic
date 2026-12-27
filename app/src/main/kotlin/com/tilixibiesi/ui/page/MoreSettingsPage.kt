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

/**
 * 「更多设置」页：从设置页“其他设置”卡片里的 [R.id.btn_more_settings] 进入，
 * 承载原来的「显示 / 背景 / 数据工具」三张卡片。
 *
 * 复用 [SettingsPage] 的布局 inflate、卡片玻璃、折叠区块、弹窗与动作；
 * 本类只负责自己布局里多出来的控件（字体/背景/弹窗样式/自动缓存/数据工具）的绑定与刷新。
 * 左上角标题仍是“设置”，返回键回到设置页。
 */
class MoreSettingsPage(base: Context) : SettingsPage(base, R.layout.activity_more_settings) {

    /**
     * 本页布局 [R.layout.activity_more_settings] 里的三张卡片。
     *
     * 不能沿用父类的 `SETTINGS_CARD_IDS`：`title_section_music / ui_nav / other`
     * 只存在于 `activity_settings.xml`，在本页会全部查找不到，卡片玻璃就不会生效。
     */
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

    /**
     * 初始化字号、背景透明度滑块与字号输入框。
     *
     * 拖动/输入时实时预览并保存，写法与原设置页一致。
     */
    private fun initMoreSliders() {
        sbFontSize.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                // 只有用户拖动才改字号；程序化 setProgress（恢复界面/输入框同步）由调用方自己刷新预览，
                // 这里不能覆盖已保存的字号预览。
                if (!fromUser) return
                // XML 的 android:min 是 API26，API21 上 SeekBar 的下限恒为 0；
                // 字体大小下限 12，先钳制再预览/回填/保存，避免拖到 0..11 把字号改坏。
                val size = progress.coerceIn(SettingsSchema.FONT_SIZE_MIN, SettingsSchema.FONT_SIZE_MAX)
                // 拖到 12 以下时把滑块位置也拉回 12，模拟 API26+ 有 min 时的“拖不动”手感。
                // setProgress 会再回调一次 onProgressChanged(fromUser=false)，上面已直接返回。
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
                        // 输入框保留原有语义：>0 的原值照存；滑块只负责显示，位置钳到 12..24。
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
        // 唯一没有接入 setupToggleButton 的二态开关：它的两个提示串叫
        // dialog_msg_confirm_disable_auto_cache / _enable_auto_cache，
        // 既不是 _on/_off 也不是问句，套进 helper 会看不出该传哪个参数，
        // 所以保留手写。想统一的话需要先改这两个资源名。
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

    /**
     * 每次显示时重新自偏好刷新一遍：从设置页恢复默认设置后回到本页，
     * 以及玻璃卡片开关变化后，界面都要与存储一致。
     */
    override fun onPageShow() {
        super.onPageShow()
        applyMoreSettingsControlsToUI()
        applyCardGlass()
        reapplyCollapsedSections()
    }

    /**
     * 刷新本页控件后，把字号滑块位置钳到有效区间 12..24。
     *
     * [applyMoreSettingsToUI] 里的 [applyFontControlsFromSettings] 会直接
     * `progress = SpUtils.getFontSize()`；API21 上 SeekBar 没有 `android:min`，
     * 若已保存字号是输入框允许的 1..11，滑块会停在 0..11 那一档。
     * 已保存值本身保持不变，只把滑块显示位置对齐到 12 起。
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
