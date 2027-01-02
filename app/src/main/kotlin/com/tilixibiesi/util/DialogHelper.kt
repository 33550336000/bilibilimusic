package com.tilixibiesi.util
import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView

object DialogHelper {
    private const val TAG = "DialogHelper"

    fun createStyledDialog(
        context: Context,
        builder: AlertDialog.Builder,
        makeMessageBoldItalic: Boolean = false,
        boldItalicAllViews: Boolean = false,
        overrideListViewItemColors: Boolean = false
    ): AlertDialog {
        val activity = ContextUtils.unwrapActivity(context)
        return if (activity != null) {
            createStyledDialog(
                activity, builder, makeMessageBoldItalic,
                boldItalicAllViews, overrideListViewItemColors
            )
        } else {
            builder.create().apply {
                setCanceledOnTouchOutside(false)
                window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                show()
                DialogDragHelper.attach(this)
                TvCompat.prepareDialogFocus(window?.decorView)
            }
        }
    }

    /** 创建符合本项目视觉风格的 [AlertDialog]：透明窗背景、圆角卡片、字体颜色/字号与列表项文字颜色。
     * 三个布尔参数分别控制 message 文本、整棵视图树、ListView 项的粗斜体/着色；一般调无参版本。
     */
    @SuppressLint("DiscouragedApi")
    fun createStyledDialog(
        activity: Activity,
        builder: AlertDialog.Builder,
        makeMessageBoldItalic: Boolean = false,
        boldItalicAllViews: Boolean = false,
        overrideListViewItemColors: Boolean = false
    ): AlertDialog {
        val dialog = builder.create()
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        if (overrideListViewItemColors) {
            dialog.setOnShowListener {
                dialog.window?.decorView?.post {
                    val listView = findListView(dialog.window?.decorView) ?: return@post
                    val original = listView.adapter ?: return@post
                    listView.adapter = object : BaseAdapter() {
                        override fun getCount(): Int = original.count
                        override fun getItem(position: Int): Any = original.getItem(position)
                        override fun getItemId(position: Int): Long = original.getItemId(position)
                        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                            val v = original.getView(position, convertView, parent)
                            setTextViewColorRecursive(v, fontColor(activity))
                            return v
                        }
                    }
                }
            }
        }

        dialog.show()

        applyAdaptiveWidth(dialog, activity, 0.85f)

        DialogDragHelper.attach(dialog)

        val displayMetrics = activity.resources.displayMetrics

        val parentPanelId = activity.resources.getIdentifier("parentPanel", "id", "android")
        val parentPanel = if (parentPanelId != 0) {
            dialog.findViewById<View>(parentPanelId)
        } else {
            (dialog.window?.decorView as? ViewGroup)?.getChildAt(0)
        }

        val dialogBgColor = try {
            Color.parseColor(SpUtils.getDialogBgColor(activity))
        } catch (e: Exception) {
            AppLog.d(TAG, "解析弹窗背景色失败，回退白色: ${e.message}")
            Color.WHITE
        }
        val dialogAlpha = SpUtils.getDialogAlpha(activity) / 100f
        val bgAlphaColor = Color.argb(
            (dialogAlpha * 255).toInt(),
            Color.red(dialogBgColor),
            Color.green(dialogBgColor),
            Color.blue(dialogBgColor)
        )

        parentPanel?.apply {
            background = GradientDrawable().apply {
                setColor(bgAlphaColor)
                cornerRadius = 16f * displayMetrics.density
            }
            clipToOutline = true
            makeChildrenBackgroundTransparent(this)
        }

        val fontColor = fontColor(activity)
        dialog.findViewById<TextView>(
            activity.resources.getIdentifier("alertTitle", "id", "android")
        )?.setTextColor(fontColor)

        dialog.findViewById<TextView>(android.R.id.message)?.apply {
            setTextColor(fontColor)
            if (makeMessageBoldItalic) {
                setTypeface(typeface, Typeface.BOLD_ITALIC)
            }
        }

        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(fontColor)
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(fontColor)
        dialog.getButton(AlertDialog.BUTTON_NEUTRAL)?.setTextColor(fontColor)

        if (boldItalicAllViews) {
            dialog.window?.decorView?.let { setTypefaceRecursive(it, Typeface.defaultFromStyle(Typeface.BOLD_ITALIC)) }
        }

        // 焦点准备放在最后：前面的 makeChildrenBackgroundTransparent 会把子控件背景刷成透明，
        // 若先加焦点描边会被那一步覆盖；这里的顺序保证弹窗按钮与列表选中行都有高亮。
        TvCompat.prepareDialogFocus(dialog.window?.decorView)
        return dialog
    }

    private const val ROW_NEUTRAL_COLOR = 0xFF888888.toInt()

    class OptionRow(
        val titleRes: Int,
        val stateRes: Int? = null,
        val showChevron: Boolean = true,
        val onClick: () -> Unit
    )

    /**
     * 选项弹窗的多行视图：每行「左标题 + 右状态 + ›」。
     *
     * 「我的」页检查更新与设置页默认背景共用这套行，保证两处样式一致。
     * 用自定义视图而不是 setItems/setSingleChoiceItems，是因为需要右侧状态文字，
     * 系统列表项只能显示一行文本。
     */
    fun buildOptionRowsView(
        context: Context,
        fontColor: Int,
        rows: List<OptionRow>
    ): View {
        val density = context.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }

        for (spec in rows) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener { spec.onClick() }
            }
            val title = TextView(context).apply {
                text = LanguageUtils.getString(context, spec.titleRes)
                textSize = 16f
                setTextColor(fontColor)
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                )
            }
            row.addView(title)
            if (spec.stateRes != null) {
                val state = TextView(context).apply {
                    text = LanguageUtils.getString(context, spec.stateRes)
                    textSize = 14f
                    setTextColor(ROW_NEUTRAL_COLOR)
                    setPadding(dp(8), 0, dp(4), 0)
                }
                row.addView(state)
            }
            if (spec.showChevron) {
                val chevron = TextView(context).apply {
                    text = "\u203A"
                    textSize = 18f
                    setTextColor(ROW_NEUTRAL_COLOR)
                }
                row.addView(chevron)
            }
            container.addView(row)
        }
        return container
    }

    fun fontColor(context: Context): Int = try {
        val dialogFont = SpUtils.getDialogFontColor(context)
        if (dialogFont.isEmpty()) FontUtils.color(context) else Color.parseColor(dialogFont)
    } catch (_: Exception) {
        AppLog.d(TAG, "解析弹窗字体色失败，回退默认色")
        Color.parseColor(SpUtils.DEFAULT_FONT_COLOR)
    }

    fun applyAdaptiveWidth(dialog: AlertDialog, context: Context, fraction: Float) {
        val activity = ContextUtils.unwrapActivity(context) ?: return
        val window = dialog.window ?: return
        val targetWidth = { currentWindowWidthPx(activity, fraction) }

        window.setLayout(targetWidth(), ViewGroup.LayoutParams.WRAP_CONTENT)
        window.decorView.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val target = targetWidth()
            if (window.attributes?.width != target) {
                window.setLayout(target, ViewGroup.LayoutParams.WRAP_CONTENT)
            }
        }
    }

    private fun currentWindowWidthPx(activity: Activity, fraction: Float): Int {
        // currentWindowMetrics 是 API 30+；低版本用 resources.displayMetrics 的宽度兜底。
        val fullWidth = if (Build.VERSION.SDK_INT >= 30) {
            activity.windowManager.currentWindowMetrics.bounds.width()
        } else {
            activity.resources.displayMetrics.widthPixels
        }
        return (fullWidth * fraction).toInt()
    }

    fun makeChildrenBackgroundTransparent(view: View) {
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                // 带自定义非纯色背景的 EditText 保留原背景；其余（含无背景的 EditText）
                // 一律刷透明——与旧 if/else 的覆盖范围逐字等价。
                if (!(child is EditText && child.background != null && child.background !is ColorDrawable)) {
                    child.setBackgroundColor(Color.TRANSPARENT)
                }
                if (child is ViewGroup) {
                    makeChildrenBackgroundTransparent(child)
                }
            }
        }
    }

    private fun findListView(view: View?): ListView? {
        if (view == null) return null
        if (view is ListView) return view
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val result = findListView(view.getChildAt(i))
                if (result != null) return result
            }
        }
        return null
    }

    private fun setTextViewColorRecursive(view: View, color: Int) {
        if (view is TextView) {
            view.setTextColor(color)
        } else if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                setTextViewColorRecursive(view.getChildAt(i), color)
            }
        }
    }

    fun createLoadingDialog(context: Context, message: String): AlertDialog {
        val progressBar = ProgressBar(context).apply { isIndeterminate = true }
        val textView = TextView(context).apply {
            text = message
            textSize = 16f
            setPadding(32, 32, 32, 16)
            setTextColor(Color.BLACK)
        }
        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(progressBar)
            addView(textView)
        }
        return AlertDialog.Builder(context, R.style.TransparentDialog)
            .setView(layout)
            .setCancelable(false)
            .create()
            .apply { window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT)) }
    }

    fun setTypefaceRecursive(view: View, typeface: Typeface) {
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                setTypefaceRecursive(view.getChildAt(i), typeface)
            }
        } else if (view is TextView) {
            view.typeface = typeface
        }
    }
}
