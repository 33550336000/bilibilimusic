package com.tilixibiesi.ui.page
import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SettingsStore
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.ui.SettingsToggleDialogs
import com.tilixibiesi.ui.StorageDialogs
import com.tilixibiesi.ui.widget.GlassStyle
import com.tilixibiesi.ui.widget.HsvColorPicker
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.ui.widget.applyGlassStyle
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

/** 卡片类液态玻璃（设置页 / 更多设置页 / 我的页）的统一外观。 */
private val CARD_GLASS_STYLE = GlassStyle(
    cornerDp = 32f,
    blurDp = 12f,
    adaptiveContent = true,
    tiltEnabled = true,
    pressEnabled = true,
    solidWhenDisabled = false
)

/** 给 [ids] 指定的卡片统一应用 [CARD_GLASS_STYLE]，供设置页 / 更多设置页 / 我的页共用。
 *
 * 关闭玻璃时仅切回半透明卡片底（不碰 tilt/press/corner/blur/backdrop/overlay），故 styleWhenDisabled = false；
 * 结束后由宿主重采背景并通知 [LiquidGlassLayout.notifyContentChanged]。
 *
 * @param host 主界面宿主，提供采样源 [MainPagerActivity.backgroundLayer] 与背景失效
 * @param overlay 叠加层采样源（设置页为 settings_root，我的页为页面根 ScrollView）
 * @param enabled 卡片玻璃总开关（含设备能力判断），由调用方按自身设置计算
 * @param findCard 在当前页面内按 id 查找卡片；页面创建时视图可能尚未挂到主界面，
 *   不能用 Activity 级 findViewById 代替
 */
internal fun applyCardsGlass(
    host: MainPagerActivity,
    ids: IntArray,
    overlay: View?,
    enabled: Boolean,
    findCard: (Int) -> LiquidGlassLayout?
) {
    for (id in ids) {
        val card = findCard(id) ?: continue
        card.applyGlassStyle(
            enabled = enabled,
            backdrop = host.backgroundLayer,
            overlay = overlay,
            style = CARD_GLASS_STYLE,
            styleWhenDisabled = false
        )
    }
    host.invalidateGlassBackdrop()
    LiquidGlassLayout.notifyContentChanged()
}

/** 主页面 5「设置」：控件绑定、分段折叠、开关/滑块区块的初始化；[MoreSettingsPage] 继承其公共能力。
 *
 * 功能按主题拆到同包扩展文件：
 * | 文件 | 负责 |
 * |---|---|
 * | `SettingsPage.kt` | 控件绑定、分段折叠、开关/滑块区块的初始化 |
 * | `SettingsPageApply.kt` | 把 [SpUtils] 的值刷到界面 |
 * | `SettingsPageActions.kt` | 导出日志、选默认背景、恢复默认设置等动作 |
 * | `SettingsPageWidgets.kt` | 可折叠卡片、悬浮标签、开关按钮等自定义控件 |
 * | `SettingsPageLanguage.kt` | 语言选择与语言包下载 |
 * | `SettingsPageNotification.kt` | 自定义通知测试 |
 *
 * 设置项真实存储为 [SpUtils]（立即写盘），本页只展示与触发修改；
 * 需「导出/恢复默认」的项还须同步登记到 [SettingsSchema]，见 [SettingsStore]。
 */
open class SettingsPage(
    base: Context,
    private val layoutRes: Int = R.layout.activity_settings
) : BasePage(base) {
    companion object {
        /** 本页布局 [R.layout.activity_settings] 中真实存在的液态玻璃卡片；[MoreSettingsPage] 覆写为自己的三张卡片。 */
        private val SETTINGS_CARD_IDS = intArrayOf(
            R.id.title_section_music,
            R.id.title_section_ui_nav,
            R.id.title_section_other
        )
    }

    /** 本页需应用液态玻璃外观的卡片 id，由 [loadCurrentSettings] 等入口按布局决定。 */
    protected open val cardIds: IntArray
        get() = SETTINGS_CARD_IDS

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

    /** 二态开关按钮的文案刷新闭包：[setupToggleButton] 注册，[refreshSettingsControls] 统一调用；
     * [onCreate] 中 initView() 前清空，防止重复初始化积累闭包。
     */
    internal val toggleRefreshers: MutableList<() -> Unit> = mutableListOf()

    /** 取布局中必然存在的视图；缺失时抛出带资源名的异常，便于定位是哪一行布局缺 id。 */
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
        toggleRefreshers.clear()
        initView()
        loadCurrentSettings()
        applyBackground()
        applyCardGlass()
        setupCollapsibleSections()
    }

    internal fun applyCardGlass() {
        val host = activity as? MainPagerActivity ?: return
        val enabled = SpUtils.getLiquidGlassCardsEnabled(this) && LiquidGlassLayout.isAvailable()
        applyCardsGlass(
            host = host,
            ids = cardIds,
            overlay = rootView,
            enabled = enabled,
            findCard = { id -> findViewById<LiquidGlassLayout>(id) }
        )
    }

    override fun initialFocusView(): View? = findViewById<View>(R.id.btn_bili_audio_quality)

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
        refreshSettingsControls()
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

    /** 初始化「开关类」设置项：音质、音量键切歌、底部导航、液态玻璃等。
     * 按钮文案由 [setupToggleButton] 注册的闭包与 [refreshSettingsControls] 按偏好刷新；
     * 持久化在 [SettingsToggleDialogs]。
     */
    private fun initSwitchSection() {
        val btnBiliAudioQuality = view<Button>(R.id.btn_bili_audio_quality)
        btnBiliAudioQuality.setOnClickListener {
            toggleDialogs.showBiliAudioQualityDialog(btnBiliAudioQuality)
        }

        val btnVolumeKeySwitch = view<Button>(R.id.btn_volume_key_switch)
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
            buttonId = R.id.btn_dpad_nav_priority,
            titleRes = R.string.dialog_title_dpad_nav_priority,
            enabledLabelRes = R.string.btn_dpad_nav_priority_on,
            disabledLabelRes = R.string.btn_dpad_nav_priority_off,
            messageWhenTurningOff = R.string.dialog_msg_dpad_nav_priority_off,
            messageWhenTurningOn = R.string.dialog_msg_dpad_nav_priority_on,
            toastWhenTurnedOff = R.string.toast_dpad_nav_priority_disabled,
            toastWhenTurnedOn = R.string.toast_dpad_nav_priority_enabled,
            isEnabled = { SpUtils.getDpadNavPriority(this) },
            setEnabled = { SpUtils.saveDpadNavPriority(this, it) }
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
                // 卡片开关默认跟随总开关；总开关变化时设置页卡片也要立即更新。
                applyCardGlass()
            }
        )

        setupToggleButton(
            buttonId = R.id.btn_liquid_glass_cards,
            titleRes = R.string.btn_liquid_glass_cards,
            enabledLabelRes = R.string.btn_liquid_glass_cards_on,
            disabledLabelRes = R.string.btn_liquid_glass_cards_off,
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

        val btnToggleSearchMode = view<Button>(R.id.btn_toggle_search_mode)
        btnToggleSearchMode.setOnClickListener { toggleDialogs.showSearchModeDialog(btnToggleSearchMode) }

        val btnAdjustSearchButton = view<Button>(R.id.btn_adjust_search_button)
        btnAdjustSearchButton.setOnClickListener {
            SongsPage.pendingAdjustMode = true
            gotoPage(MainPagerActivity.PAGE_SONGS, true)
        }

        val btnSwitchPlayMode = view<Button>(R.id.btn_switch_play_mode)
        btnSwitchPlayMode.setOnClickListener { toggleDialogs.showSwitchPlayModeDialog(btnSwitchPlayMode) }
    }

    /** 初始化「其他设置」卡片里的非开关项：恢复默认、语言选择、今日时长显示。 */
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
            // 资源名虽是 _on/_off，但文案按当前状态描述切换后果，故 _on 对应「即将关闭」。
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

    /** 首次创建时把已保存设置刷到界面；[MoreSettingsPage] 覆写以刷新自己的控件。 */
    protected open fun loadCurrentSettings() {
        loadInitialSettings { applySettingsToUI() }
    }

    /** 开启「自动加载默认设置」时先异步读配置文件，再由调用方刷到界面；回调时页面可能已销毁，须判空。 */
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

    /** 从更多设置页返回等场景重新显示时，按偏好重刷所有控件文案与可见性。 */
    override fun onPageShow() {
        refreshSettingsControls()
        // 统一刷新会按搜索模式重设「调整搜索按钮位置」的可见性，须重新收起已折叠卡片。
        reapplyCollapsedSections()
    }
    override fun onBackPressed(): Boolean = false
}
