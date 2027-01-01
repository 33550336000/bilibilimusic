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
 * 把按钮绑定成二态开关：确认后写值、调 [onConfirm] 执行开关变化的副作用、刷新文案并弹 toast。
 * 三态/多选需 `setSingleChoiceItems`（见 `SettingsToggleDialogs`），一次性动作不适用。
 *
 * 字符串资源的 `_on` / `_off` 后缀在本项目中有两种相反语义，选参按文案实际含义，不按后缀：
 * [enabledLabelRes] / [disabledLabelRes] 按当前状态刷按钮；[messageWhenTurningOff] 为
 * 当前开着即将关闭的提问，[messageWhenTurningOn] 反之；[toastWhenTurnedOff] /
 * [toastWhenTurnedOn] 按本次操作结果提示。[setEnabled] 只写值，副作用放 [onConfirm]。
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
    // 登记到 toggleRefreshers：首次创建、恢复默认、切页回来等入口统一重刷按钮文案。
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
