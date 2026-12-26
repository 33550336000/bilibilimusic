package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.util.ToastUtils

import android.app.AlertDialog
import android.graphics.Color
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

internal fun SettingsPage.setupCollapsibleSections() {
    val collapseConfigs = collapseConfigs()

    val collapsedSet = SpUtils.getCollapsedSections(this).toMutableSet()

    for ((cardId, buttonId) in collapseConfigs) {
        val card = findViewById<LinearLayout>(cardId) ?: continue
        val button = findViewById<Button>(buttonId) ?: continue
        val key = cardId.toString()

        button.text = LanguageUtils.getString(this, R.string.btn_collapse)

        if (key in collapsedSet) {
            hideCardChildren(card)
            button.text = LanguageUtils.getString(this, R.string.btn_restore_section)
        }

        button.setOnClickListener {
            val collapsed =
                button.text.toString() == LanguageUtils.getString(this, R.string.btn_collapse)
            if (collapsed) {
                hideCardChildren(card)
                button.text = LanguageUtils.getString(this, R.string.btn_restore_section)
                collapsedSet.add(key)
            } else {
                showCardChildren(card)
                button.text = LanguageUtils.getString(this, R.string.btn_collapse)
                collapsedSet.remove(key)
            }
            SpUtils.setCollapsedSections(this, collapsedSet)
            onGlassContentChanged()
        }
    }
}

internal fun SettingsPage.reapplyCollapsedSections() {
    val collapsedSet = SpUtils.getCollapsedSections(this)
    for ((cardId, buttonId) in collapseConfigs()) {
        val card = findViewById<LinearLayout>(cardId) ?: continue
        val button = findViewById<Button>(buttonId) ?: continue
        if (cardId.toString() in collapsedSet) {
            hideCardChildren(card)
            button.text = LanguageUtils.getString(this, R.string.btn_restore_section)
        }
    }
}

private fun collapseConfigs() = listOf(
    R.id.title_section_display to R.id.btn_collapse_display,
    R.id.title_section_background to R.id.btn_collapse_background,
    R.id.title_section_music to R.id.btn_collapse_music,
    R.id.title_section_ui_nav to R.id.btn_collapse_ui_nav,
    R.id.title_section_tools to R.id.btn_collapse_tools,
    R.id.title_section_other to R.id.btn_collapse_other
)

private fun hideCardChildren(card: LinearLayout) {
    for (i in 1 until card.childCount) {
        card.getChildAt(i).visibility = View.GONE
    }
}

private fun showCardChildren(card: LinearLayout) {
    for (i in 1 until card.childCount) {
        val child = card.getChildAt(i)
        if (child.id == R.id.btn_adjust_search_button) {
            child.visibility =
                if (SpUtils.getSearchMode(card.context)) View.GONE else View.VISIBLE
        } else {
            child.visibility = View.VISIBLE
        }
    }
}

internal fun SettingsPage.setupFloatingLabel(
    container: FrameLayout,
    label: TextView,
    editText: EditText
) {
    val density = resources.displayMetrics.density
    val floatOffset = -12 * density
    val accentColor = Color.parseColor("#99002BFF")
    val normalColor = Color.parseColor("#888888")

    fun update(animate: Boolean = true) {
        val shouldFloat = editText.hasFocus() || editText.text.isNotEmpty()
        val targetY = if (shouldFloat) floatOffset else 0f
        val targetScale = if (shouldFloat) 0.8f else 1f
        val targetColor = if (shouldFloat) accentColor else normalColor

        if (animate) {
            label.animate().translationY(targetY).scaleX(targetScale).scaleY(targetScale)
                .setDuration(200).start()
        } else {
            label.translationY = targetY
            label.scaleX = targetScale
            label.scaleY = targetScale
        }
        label.setTextColor(targetColor)
    }

    editText.onFocusChangeListener = View.OnFocusChangeListener { _, _ -> update() }
    editText.addTextChangedListener(object : android.text.TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: android.text.Editable?) { update() }
    })
    update(animate = false)
}

/**
 * 把一个按钮绑定成「二态开关」：点一下弹确认框，确定后写值、刷新按钮文案、弹 toast。
 *
 * ## 只适用于二态开关
 * 本函数假定状态只有「开 / 关」两种。**三态或多选（横竖屏、音质、播放模式）不要硬套**：
 * 它们需要 `setSingleChoiceItems`，请参考 `SettingsToggleDialogs.showAppOrientationDialog`
 * 与 `showBiliAudioQualityDialog` 的写法。一次性动作（如「保存为默认」）也不适用。
 *
 * ## 参数按「这次操作要做什么」命名，不按状态命名
 * 字符串资源里的 `_on` / `_off` 后缀在本项目中存在**两套互相矛盾的约定**，
 * 直接按后缀传参会出错，所以本函数的参数一律用「动作」命名：
 *
 * - `xxx_on` 表示**目标**语义：`dialog_msg_liquid_glass_cards_on` =“是否开启…？”
 * - `xxx_on` 表示**当前**语义：`dialog_msg_today_duration_on` =“关闭后将不再显示…”
 *
 * 四个文案参数的含义：
 *
 * - [enabledLabelRes] / [disabledLabelRes]：按钮文案，按**当前状态**即时刷新
 * - [messageWhenTurningOff]：**当前开着**、即将关闭时，弹窗问的那句话
 * - [messageWhenTurningOn]：**当前关着**、即将开启时，弹窗问的那句话
 * - [toastWhenTurnedOff]：本次操作**结果是关闭**时的提示；[toastWhenTurnedOn] 反之
 *
 * 迁移历史代码时请按**实际文案的含义**选择参数，不要看资源名后缀。
 * 例：`dialog_msg_bottom_nav_off`（"是否关闭底部导航栏？"）属于
 * [messageWhenTurningOff]；而 `dialog_msg_today_duration_on`（"关闭后…"）
 * 同样属于 [messageWhenTurningOff]。
 *
 * ## 副作用放 onConfirm，不要塞进 setEnabled
 * [setEnabled] 只负责写值。[onConfirm] 在写值**之后**、刷新文案**之前**的时机被调用，
 * 用来承载「开关变化后需要额外做的事」（重载配置、通知播放服务等）。
 * 之所以不提供无参的 `onChanged`，是因为绝大多数副作用需要知道新值。
 *
 * @param onConfirm 收到切换后的新值，默认不做任何事。
 */
internal fun SettingsPage.setupToggleButton(
    buttonId: Int,
    titleRes: Int,
    enabledLabelRes: Int,
    disabledLabelRes: Int,
    messageWhenTurningOff: Int,
    messageWhenTurningOn: Int,
    toastWhenTurnedOff: Int,
    toastWhenTurnedOn: Int,
    isEnabled: () -> Boolean,
    setEnabled: (Boolean) -> Unit,
    onConfirm: (newValue: Boolean) -> Unit = {}
) {
    val button = findViewById<Button>(buttonId) ?: return

    fun refreshLabel() {
        button.text = LanguageUtils.getString(
            this,
            if (isEnabled()) enabledLabelRes else disabledLabelRes
        )
    }
    // 登记到统一刷新列表：首次创建、自动加载/恢复默认设置、切页回来等入口都靠它
    // 重新套用偏好值，不再由各处手写按钮文案。
    toggleRefreshers.add { refreshLabel() }
    refreshLabel()

    button.setOnClickListener {
        val current = isEnabled()
        val newValue = !current
        val messageRes = if (current) messageWhenTurningOff else messageWhenTurningOn
        val toastRes = if (current) toastWhenTurnedOff else toastWhenTurnedOn

        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(LanguageUtils.getString(this, titleRes))
                .setMessage(LanguageUtils.getString(this, messageRes))
                .setPositiveButton(LanguageUtils.getString(this, R.string.btn_ok)) { _, _ ->
                    setEnabled(newValue)
                    onConfirm(newValue)
                    refreshLabel()
                    ToastUtils.show(this, LanguageUtils.getString(this, toastRes))
                }
                .setNegativeButton(LanguageUtils.getString(this, R.string.btn_cancel), null)
        )
    }
}
