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
import android.widget.ScrollView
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
     * 把列表行设为「行与子控件都不可聚焦」，让焦点留在 ListView 自身，并套用焦点高亮。
     *
     * 真机踩坑（8H87_G7200 / API21）：TV 下如果把行 View 设为 isFocusable=true，
     * D-pad 上下确实能移动选中高亮，但 AbsListView.keyPressed() 里有
     * `if (v.hasFocusable()) return;`，ListView 自己不会被置为 pressed，于是
     * onKeyUp 的 `isClickable() && isPressed()` 不成立，按确认键永远不触发
     * performItemClick，表现为「确定键无法播放音乐」。
     * 焦点留在 ListView 上时，由系统管理选中项与确认键点击；行内按钮仍通过
     * FOCUS_BLOCK_DESCENDANTS 屏蔽，避免抢走上下键。
     */
    fun prepareListRow(row: View) {
        row.isFocusable = false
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

    /**
     * TV 页面焦点准备：把整页里充当「容器」但会抢走焦点的 ScrollView / 根布局
     * 变为不可聚焦，并给所有原生可点击/可聚焦控件套上焦点描边。
     *
     * 真机踩坑：Theme.Material 下 ScrollView 默认 focusable=true（我们没给它显式
     * 设 false），而 ScrollView 自身被焦点选中后不会把焦点下传给子按钮。在底栏关闭
     * 或切到设置/搜索页时，它就成了整页唯一的可聚焦目标，表现为「焦点无法移动到按钮、
     * 也进不了搜索栏」。关闭容器焦点并把焦点落到第一个真正可操作的控件后，
     * D-pad 的上下左右与 DPAD_CENTER 才能走标准焦点遍历。
     */
    fun preparePageFocus(root: View?) {
        if (root == null || !isTv(root.context)) return
        disableContainerFocus(root)
        highlightFocusables(root)
    }

    private fun disableContainerFocus(view: View) {
        // ScrollView / HorizontalScrollView 在 API 21+ 的 Theme.Material 下默认可聚焦，
        // 但焦点落在它上面时 D-pad 仅在滚动内容，不会把焦点交给内部控件。
        if (view is ScrollView || view is android.widget.HorizontalScrollView) {
            view.isFocusable = false
            view.isFocusableInTouchMode = false
        }
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) {
            disableContainerFocus(view.getChildAt(i))
        }
    }

    private fun highlightFocusables(view: View) {
        // 只对 Button / ImageButton / EditText / SeekBar 等默认自带焦点的控件加描边；
        // 自定义列表行已由 prepareListRow 单独处理，避免重复包 StateListDrawable。
        if (view is android.widget.Button || view is EditText || view is SeekBar) {
            if (view.isFocusable) applyFocusHighlight(view)
        }
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) {
            highlightFocusables(view.getChildAt(i))
        }
    }

    /**
     * 在页面视图树里找到首个真正可操作的控件并请求焦点。
     *
     * 优先顺序：EditText（搜索栏）> Button（设置项）> 其它可聚焦控件。
     * 跳过 ScrollView 等纯容器、GONE 视图、悬浮播放条（位于 root 之外）与
     * 已聚焦的 View；`post` 保证布局/可见性完成后再执行。
     */
    fun focusFirstControl(root: View?, fallback: View? = null): Boolean {
        if (root == null || !isTv(root.context)) return false
        var requested = false
        root.post {
            if (!root.isAttachedToWindow || root.visibility != View.VISIBLE) return@post
            if (root.findFocus()?.isFocusable == true) return@post
            val target = findFirstControl(root) ?: fallback
            if (target != null && target.isFocusable && target.visibility == View.VISIBLE) {
                target.requestFocus()
            }
        }
        return true
    }

    private fun findFirstControl(root: View): View? {
        if (root.visibility != View.VISIBLE) return null
        if (root is EditText && root.isFocusable) return root
        if (root is ScrollView || root is android.widget.HorizontalScrollView) {
            if (root !is ViewGroup) return null
            for (i in 0 until root.childCount) {
                findFirstControl(root.getChildAt(i))?.let { return it }
            }
            return null
        }
        if (root is android.widget.AdapterView<*>) {
            // ListView / GridView 自身是焦点目标，由系统管理选中项，不往子行里钻。
            return root.takeIf { it.isFocusable }
        }
        if (root is android.widget.Button && root.isFocusable) return root
        if (root is SeekBar && root.isFocusable) return root
        if (root.isFocusable && !isContainerOnly(root)) return root
        if (root !is ViewGroup) return null
        for (i in 0 until root.childCount) {
            findFirstControl(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    private fun isContainerOnly(view: View): Boolean =
        view is ViewGroup && !view.isClickable && !view.isLongClickable

    /** 判断 view 是否位于 root 的视图子树中。 */
    fun isAncestorOf(root: View?, view: View?): Boolean {
        if (root == null || view == null) return false
        var current: View? = view
        while (current != null) {
            if (current === root) return true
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
