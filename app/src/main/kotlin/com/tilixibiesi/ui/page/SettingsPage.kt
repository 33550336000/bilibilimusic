package com.tilixibiesi.ui.page
import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SettingsStore
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.ui.SettingsToggleDialogs
import com.tilixibiesi.ui.StorageDialogs
import com.tilixibiesi.ui.widget.HsvColorPicker
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.FontUtils

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.os.Bundle
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*

/**
 * 主页面 5「设置」。功能按主题拆到同包的几个扩展文件里，本文件只剩装配与状态。
 *
 * 「显示 / 背景 / 数据工具」三张卡片在 [MoreSettingsPage] 里，本类作为共同基类
 * 提供布局 inflate、卡片玻璃、折叠区块与弹窗等两页都要用的能力。
 *
 * | 文件 | 负责 |
 * |---|---|
 * | `SettingsPage.kt` | 控件绑定、分段折叠、开关/滑块区块的初始化 |
 * | `SettingsPageApply.kt` | 把 [SpUtils] 里的值刷到界面上 |
 * | `SettingsPageActions.kt` | 导出日志、选默认背景、恢复默认设置等动作 |
 * | `SettingsPageWidgets.kt` | 可折叠卡片、悬浮标签、开关按钮等自定义控件 |
 * | `SettingsPageLanguage.kt` | 语言选择与语言包下载 |
 * | `SettingsPageNotification.kt` | 自定义通知测试 |
 *
 * 设置项的**真实存储**在 [SpUtils]（立即写文件），本页面只负责展示和触发修改。
 * 需要"导出/恢复默认"的项还要同步登记到 [SettingsStore]，否则不会生效。
 */
open class SettingsPage(
    base: Context,
    private val layoutRes: Int = R.layout.activity_settings
) : BasePage(base) {
    companion object {
        private const val CARD_CORNER_DP = 32f
        private const val CARD_BLUR_DP = 12f
        private const val CARD_TILT_ENABLED = true
        private const val CARD_PRESS_ENABLED = true

        private val CARD_IDS = intArrayOf(
            R.id.title_section_display,
            R.id.title_section_background,
            R.id.title_section_music,
            R.id.title_section_ui_nav,
            R.id.title_section_tools,
            R.id.title_section_other
        )
    }

    internal lateinit var etFontColor: EditText
    internal lateinit var sbFontSize: SeekBar
    internal lateinit var tvFontSizePreview: TextView
    internal lateinit var etFontSizeInput: EditText
    internal lateinit var sbBackgroundAlpha: SeekBar
    internal lateinit var tvAlphaValue: TextView
    protected lateinit var rootView: View
    internal lateinit var tvFontColorPreview: TextView
    internal lateinit var fontColorPicker: HsvColorPicker
    internal lateinit var dialogBgColorPicker: HsvColorPicker
    internal lateinit var dialogFontColorPicker: HsvColorPicker
    internal var etFontColorSyncing = false

    /**
     * 取一个"布局里必然存在"的视图。
     *
     * 之前这里全用 `findViewById<T>(id)!!`（本文件 47 处）：布局改一行、删一个 id，
     * 崩的就是唯一的主界面，而且堆栈只显示 NPE、看不出是哪个 id。
     * 统一走这里后，异常信息里带 id 名，成本也只有一行。
     */
    protected fun <T : View> view(id: Int): T =
        findViewById<T>(id) ?: error("设置页布局缺少视图: ${resources.getResourceName(id)}")

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        setContentView(layoutRes)
        findViewById<TextView>(R.id.title_settings_page)?.text = LanguageUtils.getString(this@SettingsPage, R.string.settings_title)
        rootView = view<View>(R.id.settings_root)
        rootView.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val x = event.rawX.toInt()
                val y = event.rawY.toInt()
                val onFontSize = ::etFontSizeInput.isInitialized && isTouchInRect(x, y, etFontSizeInput)
                val onFontColor = ::etFontColor.isInitialized && isTouchInRect(x, y, etFontColor)
                val sizeFocused = ::etFontSizeInput.isInitialized && etFontSizeInput.hasFocus()
                val colorFocused = ::etFontColor.isInitialized && etFontColor.hasFocus()
                if (!onFontSize && !onFontColor && (sizeFocused || colorFocused)) {
                    if (::etFontSizeInput.isInitialized) etFontSizeInput.clearFocus()
                    if (::etFontColor.isInitialized) etFontColor.clearFocus()
                    (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                        ?.hideSoftInputFromWindow(pageView?.windowToken, 0)
                }
            }
            false
        }
        applyBoldItalicGlobally()
        initView()
        loadCurrentSettings()
        applyBackground()
        applyCardGlass()
        setupCollapsibleSections()
    }

    internal fun applyCardGlass() {
        val host = activity as? MainPagerActivity ?: return
        val enabled = SpUtils.getLiquidGlassCardsEnabled(this) && LiquidGlassLayout.isAvailable()
        for (id in CARD_IDS) {
            val card = findViewById<LiquidGlassLayout>(id) ?: continue
            if (!enabled) {
                card.solidWhenDisabled = false
                card.background = resources.getDrawable(R.drawable.card_background_semi, null)
                card.glassEnabled = false
                card.adaptiveContent = false
                continue
            }
            card.background = null
            card.solidWhenDisabled = false
            card.tiltEnabled = CARD_TILT_ENABLED
            card.pressEnabled = CARD_PRESS_ENABLED
            card.cornerRadiusDp = CARD_CORNER_DP
            card.blurRadiusDp = CARD_BLUR_DP
            card.backdropSource = host.backgroundLayer
            card.overlaySource = rootView
            card.adaptiveContent = true
            card.glassEnabled = true
        }
        host.invalidateGlassBackdrop()
        LiquidGlassLayout.notifyContentChanged()
    }

    /** 折叠/展开卡片或切换字体颜色后，玻璃后面的内容变了，通知所有玻璃重采。 */
    internal fun onGlassContentChanged() {
        LiquidGlassLayout.notifyContentChanged()
    }

    internal fun refreshBottomNav() {
        (activity as? MainPagerActivity)?.refreshBottomNav()
    }

    private fun isTouchInRect(x: Int, y: Int, view: View): Boolean {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return x in loc[0] until loc[0] + view.width && y in loc[1] until loc[1] + view.height
    }

    protected open fun initView() {
        initDefaultSettingsSection()
        initSwitchSection()
        initOtherSection()
    }

    private fun initDefaultSettingsSection() {
        view<Button>(R.id.btn_save_default).setOnClickListener {
            toggleDialogs.showSaveAsDefaultDialog()
        }

        view<Button>(R.id.btn_more_settings).setOnClickListener {
            (activity as? MainPagerActivity)?.openMoreSettingsPage()
        }

        setupToggleButton(
            buttonId = R.id.btn_auto_load_default,
            titleRes = R.string.btn_auto_load_default,
            enabledLabelRes = R.string.btn_auto_load_default_on,
            disabledLabelRes = R.string.btn_auto_load_default_off,
            // 两个 message 资源都是「确定…吗？」问句，_on 表示当前已开（问是否关闭）
            messageWhenTurningOff = R.string.dialog_msg_auto_load_default_on,
            messageWhenTurningOn = R.string.dialog_msg_auto_load_default_off,
            toastWhenTurnedOff = R.string.toast_auto_load_default_disabled,
            toastWhenTurnedOn = R.string.toast_auto_load_default_enabled,
            isEnabled = { SpUtils.isAutoLoadDefaultEnabled(this) },
            setEnabled = { SpUtils.setAutoLoadDefaultEnabled(this, it) },
            onConfirm = { enabled ->
                // 只有「开启」时才需要立即把配置文件里的设置套到界面上。
                if (enabled) {
                    SettingsStore.loadFromFileAsync(this) {
                        if (activity.isDestroyed || pageView == null) return@loadFromFileAsync
                        applySettingsToUI()
                        reapplyCollapsedSections()
                        applyBackground()
                    }
                }
            }
        )
    }

    /**
     * 初始化「开关类」设置项：音质、音量键切歌、底部导航、液态玻璃等等。
     *
     * 每个开关都是同一个套路：取控件 → 按当前偏好设置文案 → 挂点击弹选择框。
     * 真正的持久化在 [SettingsToggleDialogs] 里，这里只负责装配。
     */
    private fun initSwitchSection() {
        val btnBiliAudioQuality = view<Button>(R.id.btn_bili_audio_quality)
        toggleDialogs.updateBiliAudioQualityButtonText(btnBiliAudioQuality)
        btnBiliAudioQuality.setOnClickListener {
            toggleDialogs.showBiliAudioQualityDialog(btnBiliAudioQuality)
        }

        val btnVolumeKeySwitch = view<Button>(R.id.btn_volume_key_switch)
        btnVolumeKeySwitch.text = if (SpUtils.getVolumeKeySwitch(this))
            LanguageUtils.getString(this@SettingsPage, R.string.btn_volume_key_switch_on)
        else
            LanguageUtils.getString(this@SettingsPage, R.string.btn_volume_key_switch_off)
        btnVolumeKeySwitch.setOnClickListener { toggleDialogs.showVolumeKeySwitchDialog(btnVolumeKeySwitch) }
        view<Button>(R.id.btn_blocked_words).setOnClickListener { storageDialogs.showBlockedWordsManager() }

        setupToggleButton(
            buttonId = R.id.btn_bottom_nav,
            titleRes = R.string.btn_bottom_nav,
            enabledLabelRes = R.string.btn_bottom_nav_on,
            disabledLabelRes = R.string.btn_bottom_nav_off,
            messageWhenTurningOff = R.string.dialog_msg_bottom_nav_off,
            messageWhenTurningOn = R.string.dialog_msg_bottom_nav_on,
            toastWhenTurnedOff = R.string.toast_bottom_nav_disabled,
            toastWhenTurnedOn = R.string.toast_bottom_nav_enabled,
            isEnabled = { SpUtils.getBottomNavEnabled(this) },
            setEnabled = { SpUtils.setBottomNavEnabled(this, it) },
            onConfirm = { refreshBottomNav() }
        )

        setupToggleButton(
            buttonId = R.id.btn_liquid_glass,
            titleRes = R.string.dialog_title_liquid_glass,
            enabledLabelRes = R.string.btn_liquid_glass_on,
            disabledLabelRes = R.string.btn_liquid_glass_off,
            messageWhenTurningOff = R.string.dialog_msg_liquid_glass_off,
            messageWhenTurningOn = R.string.dialog_msg_liquid_glass_on,
            toastWhenTurnedOff = R.string.toast_liquid_glass_disabled,
            toastWhenTurnedOn = R.string.toast_liquid_glass_enabled,
            isEnabled = { SpUtils.getLiquidGlassEnabled(this) },
            setEnabled = { SpUtils.setLiquidGlassEnabled(this, it) },
            onConfirm = {
                (activity as? MainPagerActivity)?.refreshFloatingPlayerBar()
                // 卡片开关默认跟随总开关；总开关变化时设置页卡片也要立即跟着更新。
                applyCardGlass()
            }
        )

        setupToggleButton(
            buttonId = R.id.btn_liquid_glass_cards,
            titleRes = R.string.btn_liquid_glass_cards,
            enabledLabelRes = R.string.btn_liquid_glass_cards_on,
            disabledLabelRes = R.string.btn_liquid_glass_cards_off,
            // "是否关闭…？"（关掉时问） / "是否开启…？"（开启时问）
            messageWhenTurningOff = R.string.dialog_msg_liquid_glass_cards_off,
            messageWhenTurningOn = R.string.dialog_msg_liquid_glass_cards_on,
            toastWhenTurnedOff = R.string.toast_liquid_glass_cards_disabled,
            toastWhenTurnedOn = R.string.toast_liquid_glass_cards_enabled,
            isEnabled = { SpUtils.getLiquidGlassCardsEnabled(this) },
            setEnabled = { SpUtils.setLiquidGlassCardsEnabled(this, it) },
            onConfirm = { applyCardGlass() }
        )

        setupToggleButton(
            buttonId = R.id.btn_main_add_button,
            titleRes = R.string.btn_main_add_button,
            enabledLabelRes = R.string.btn_main_add_button_on,
            disabledLabelRes = R.string.btn_main_add_button_off,
            messageWhenTurningOff = R.string.dialog_msg_main_add_button_off,
            messageWhenTurningOn = R.string.dialog_msg_main_add_button_on,
            toastWhenTurnedOff = R.string.toast_main_add_button_disabled,
            toastWhenTurnedOn = R.string.toast_main_add_button_enabled,
            isEnabled = { SpUtils.isMainAddButtonVisible(this) },
            setEnabled = { SpUtils.setMainAddButtonVisible(this, it) }
        )

        setupToggleButton(
            buttonId = R.id.btn_main_delete_button,
            titleRes = R.string.btn_main_delete_button,
            enabledLabelRes = R.string.btn_main_delete_button_on,
            disabledLabelRes = R.string.btn_main_delete_button_off,
            messageWhenTurningOff = R.string.dialog_msg_main_delete_button_off,
            messageWhenTurningOn = R.string.dialog_msg_main_delete_button_on,
            toastWhenTurnedOff = R.string.toast_main_delete_button_disabled,
            toastWhenTurnedOn = R.string.toast_main_delete_button_enabled,
            isEnabled = { SpUtils.isMainDeleteButtonVisible(this) },
            setEnabled = { SpUtils.setMainDeleteButtonVisible(this, it) }
        )

        view<Button>(R.id.btn_app_orientation).setOnClickListener {
            toggleDialogs.showAppOrientationDialog()
        }

        val btnGlassFps = view<Button>(R.id.btn_glass_refresh_fps)
        refreshGlassFpsLabel(btnGlassFps)
        btnGlassFps.setOnClickListener { toggleDialogs.showGlassRefreshFpsDialog(btnGlassFps) }

        val btnToggleSearchMode = view<Button>(R.id.btn_toggle_search_mode)
        btnToggleSearchMode.text = if (SpUtils.getSearchMode(this))
            LanguageUtils.getString(this@SettingsPage, R.string.btn_toggle_search_page)
        else
            LanguageUtils.getString(this@SettingsPage, R.string.btn_toggle_search_button)
        btnToggleSearchMode.setOnClickListener { toggleDialogs.showSearchModeDialog(btnToggleSearchMode) }

        val btnAdjustSearchButton = view<Button>(R.id.btn_adjust_search_button)
        btnAdjustSearchButton.setOnClickListener {
            SongsPage.pendingAdjustMode = true
            gotoPage(MainPagerActivity.PAGE_SONGS, true)
        }
        btnAdjustSearchButton.visibility =
            if (SpUtils.getSearchMode(this)) View.GONE else View.VISIBLE

        val btnSwitchPlayMode = view<Button>(R.id.btn_switch_play_mode)
        btnSwitchPlayMode.setOnClickListener { toggleDialogs.showSwitchPlayModeDialog(btnSwitchPlayMode) }
    }

    /** 初始化「其他设置」卡片里不属于开关的项：恢复默认、语言选择、今日时长显示。 */
    private fun initOtherSection() {
        view<Button>(R.id.btn_restore_default).setOnClickListener { restoreDefaultSettings() }
        view<Button>(R.id.btn_switch_language).setOnClickListener {
            showLanguageDialog()
        }
        setupToggleButton(
            buttonId = R.id.btn_show_today_duration,
            titleRes = R.string.dialog_title_today_duration,
            enabledLabelRes = R.string.btn_show_today_duration_on,
            disabledLabelRes = R.string.btn_show_today_duration_off,
            // 资源名虽是 _on/_off，但文案是「关闭后…将不再显示」/「开启后…显示」，
            // 即按当前状态描述后果，所以 _on 对应「即将关闭」。
            messageWhenTurningOff = R.string.dialog_msg_today_duration_on,
            messageWhenTurningOn = R.string.dialog_msg_today_duration_off,
            toastWhenTurnedOff = R.string.toast_today_duration_off,
            toastWhenTurnedOn = R.string.toast_today_duration_on,
            isEnabled = { SpUtils.isShowTodayDurationEnabled(this) },
            setEnabled = { SpUtils.setShowTodayDurationEnabled(this, it) }
        )
    }

    internal fun applyBackground() {
        (activity as? MainPagerActivity)?.refreshBackground()
    }

    internal fun beginFontColorSync() {
        etFontColorSyncing = true
    }

    internal fun endFontColorSync() {
        etFontColorSyncing = false
    }

    internal fun applyPickedFontColor(color: Int, syncInput: Boolean = true) {
        val hex = String.format("#%06X", 0xFFFFFF and color)
        tvFontColorPreview.text =
            LanguageUtils.getString(this@SettingsPage, R.string.current_color, hex)
        if (syncInput) {
            etFontColorSyncing = true
            etFontColor.setText(hex)
            etFontColor.setTextColor(color)
            etFontColorSyncing = false
        }
        SpUtils.saveFontColor(this@SettingsPage, hex)
        onGlassContentChanged()
    }

    /**
     * 首次创建时把已保存的设置刷到界面。
     * [MoreSettingsPage] 覆写它来刷新自己那套控件。
     */
    protected open fun loadCurrentSettings() {
        loadInitialSettings { applySettingsToUI() }
    }

    /**
     * 开启「自动加载默认设置」时先异步读配置文件，再由调用方把结果刷到界面。
     * 回调时页面可能已经销毁，碰 UI 会崩，所以保留与按钮回调一致的判空。
     */
    protected fun loadInitialSettings(apply: () -> Unit) {
        if (SpUtils.isAutoLoadDefaultEnabled(this)) {
            SettingsStore.loadFromFileAsync(this) {
                if (activity.isDestroyed || pageView == null) return@loadFromFileAsync
                apply()
                reapplyCollapsedSections()
            }
        } else {
            apply()
        }
    }

    internal fun refreshBiliAudioQualityLabel(btn: Button) {
        toggleDialogs.updateBiliAudioQualityButtonText(btn)
    }

    internal fun applyFontColorToPicker(color: Int) {
        if (::fontColorPicker.isInitialized) fontColorPicker.setColor(color)
    }

    internal fun applyDialogBgColorToPicker(color: Int) {
        if (::dialogBgColorPicker.isInitialized) dialogBgColorPicker.setColor(color)
    }

    internal fun applyDialogFontColorToPicker(color: Int) {
        if (::dialogFontColorPicker.isInitialized) dialogFontColorPicker.setColor(color)
    }

    internal fun showMaterialDialog(builder: AlertDialog.Builder): AlertDialog {
        return DialogHelper.createStyledDialog(activity, builder, boldItalicAllViews = true)
    }

    internal val toggleDialogs by lazy {
        SettingsToggleDialogs(
            this,
            { showMaterialDialog(it) },
            onSearchModeChanged = { refreshBottomNav() }
        )
    }

    internal val storageDialogs by lazy {
        StorageDialogs(this, layoutInflater, userFontColor) { showMaterialDialog(it) }
    }

    internal val userFontColor: Int
        get() = FontUtils.color(this)
    private fun applyBoldItalicGlobally() {
        val typeface = Typeface.defaultFromStyle(Typeface.BOLD_ITALIC)
        val root = pageView ?: return
        DialogHelper.setTypefaceRecursive(root, typeface)
    }

    /** 从更多设置页返回时，视频背景可能刚自动改过玻璃刷新率，同步按钮文案。 */
    override fun onPageShow() {
        refreshGlassFpsLabel()
    }
    override fun onBackPressed(): Boolean = false
}
