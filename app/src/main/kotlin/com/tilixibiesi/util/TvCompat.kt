package com.tilixibiesi.util

import android.content.Context
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.StateListDrawable
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.SeekBar

/**
 * Android TV / 遥控器操作的运行时判定与焦点辅助。
 *
 * 项目本来按手机触摸交互设计：按钮靠 `OnTouchListener` 缩放、列表行屏蔽焦点、
 * 翻页靠 `HorizontalPager` 的触摸拖拽。TV 遥控器走的是标准 KeyEvent + View 焦点树，
 * 全树没有可聚焦 View 时 D-pad 无处可去，表现为「无法切换页面」。
 *
 * 这里集中 TV 判定与焦点样式，避免每个页面各自写 `UI_MODE_TYPE_TELEVISION`：
 * - 以 `uiMode` 为 TV 模式为主判据；同时认 `FEATURE_LEANBACK`（部分 TV 盒/模拟器
 *   报告为 normal 模式但具备 leanback 功能），并兼容 `Configuration.UI_MODE_TYPE_TELEVISION`；
 * - 手机连接蓝牙键盘/手柄时 `uiMode` 不是 TV，不会被误判成 TV 而改变既有触摸行为。
 */
object TvCompat {

    private const val FOCUS_RING_COLOR = 0xFF00A0FF.toInt()

    /** 当前设备是否按 Android TV 处理（含具备 leanback 特性的电视盒子）。 */
    fun isTv(context: Context): Boolean {
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        if (uiMode == Configuration.UI_MODE_TYPE_TELEVISION) return true
        return context.packageManager.hasSystemFeature("android.software.leanback")
    }

    /** 触摸事件是否来自触摸屏；TV 上若接了鼠标/空中鼠标，触摸源判定仍准确。 */
    fun isTouchEvent(event: MotionEvent): Boolean =
        (event.source and InputDevice.SOURCE_TOUCHSCREEN) != 0

    /**
     * 给可聚焦控件设置 TV 焦点高亮背景。
     *
     * 用 `StateListDrawable` 而不是新增 XML 资源：`state_focused` 画蓝色描边，
     * 其余状态透明，这样不会覆盖原控件自身通过 `selectableItemBackground`
     * 提供的按压涟漪（调用方只在 TV 模式下替换背景）。
     */
    fun applyFocusHighlight(view: View) {
        val focused = FocusRingDrawable(FOCUS_RING_COLOR)
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_hovered), focused)
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
        view.background = states
    }

    /**
     * 把列表行标记为「行可聚焦、子控件不可聚焦」，并套用焦点高亮。
     *
     * ListView 的 D-pad 上下移动与 `KEYCODE_DPAD_CENTER` 点击依赖行 View 自身可聚焦；
     * 子控件（如行内 + 按钮）若抢焦点会拦住上下键，这里统一关掉子控件焦点。
     */
    fun prepareListRow(row: View) {
        row.isFocusable = true
        row.isFocusableInTouchMode = false
        if (row is ViewGroup) {
            row.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        applyFocusHighlight(row)
    }

    /** 需要遥控器切页时跳过 D-pad 左右键的 View（输入框、进度条、可横向滚动容器）。 */
    fun shouldIgnoreHorizontalDpad(focused: View?): Boolean {
        if (focused == null) return false
        var current: View? = focused
        while (current != null) {
            if (current is EditText ||
                current is SeekBar ||
                current.canScrollHorizontally(1) ||
                current.canScrollHorizontally(-1)
            ) return true
            current = current.parent as? View
        }
        return false
    }

    /** 画在当前焦点 View 背景上的描边，不额外分配子 View。 */
    private class FocusRingDrawable(private val color: Int) : Drawable() {
        override fun draw(canvas: Canvas) {
            val bounds = bounds
            if (bounds.isEmpty) return
            val stroke = 3
            paint.color = color
            canvas.drawRect(
                bounds.left.toFloat(), bounds.top.toFloat(),
                bounds.right.toFloat(), bounds.top + stroke.toFloat(), paint
            )
            canvas.drawRect(
                bounds.left.toFloat(), bounds.bottom - stroke.toFloat(),
                bounds.right.toFloat(), bounds.bottom.toFloat(), paint
            )
            canvas.drawRect(
                bounds.left.toFloat(), bounds.top.toFloat(),
                bounds.left + stroke.toFloat(), bounds.bottom.toFloat(), paint
            )
            canvas.drawRect(
                bounds.right - stroke.toFloat(), bounds.top.toFloat(),
                bounds.right.toFloat(), bounds.bottom.toFloat(), paint
            )
        }

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
    }
}
