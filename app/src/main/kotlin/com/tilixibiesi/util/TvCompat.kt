package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.SpUtils

import android.content.Context
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView

/**
 * Android TV / 遥控器判定的焦点辅助，集中 TV 判定与焦点样式，供各页面统一调用。
 * 以 `uiMode == UI_MODE_TYPE_TELEVISION` 或 `FEATURE_LEANBACK` 为判据；手机接蓝牙键盘/手柄不被误判为 TV。
 * TV 遥控器走 KeyEvent + View 焦点树，全树无可聚焦 View 时 D-pad 无法切页。
 */
object TvCompat {

    private const val FOCUS_RING_COLOR = 0xFF00A0FF.toInt()
    private const val FOCUS_RING_STROKE_DP = 3

    /** 置空 RippleDrawable 的颜色：TV 焦点反馈由 [FocusHighlightBackground] 的描边层负责，
     *  framework RippleDrawable 在 focused 时启动的背景高亮在 API 21 失焦后可能残留。 */
    private val TRANSPARENT_RIPPLE_COLOR: ColorStateList = ColorStateList.valueOf(Color.TRANSPARENT)

    /** 设备 TV 判定在本进程内不变，缓存一次，避免方向键高频处理反复走 packageManager。 */
    @Volatile
    private var cachedTv: Boolean? = null

    /** 当前设备是否按 Android TV 处理（含具备 leanback 特性的电视盒子）。 */
    fun isTv(context: Context): Boolean {
        cachedTv?.let { return it }
        val uiMode = context.resources.configuration.uiMode and Configuration.UI_MODE_TYPE_MASK
        val tv = uiMode == Configuration.UI_MODE_TYPE_TELEVISION ||
            context.packageManager.hasSystemFeature("android.software.leanback")
        cachedTv = tv
        return tv
    }

    /**
     * 当前设备采用的 D-pad 导航策略：
     * - [DpadMode.LEGACY_TV]：TV 上未开启“左右键优先聚焦浮层”，仅左右键切页；
     * - [DpadMode.PRIORITY]：开启“左右键优先聚焦浮层”，方向键按浮层区域导航（任意设备）；
     * - [DpadMode.NONE]：普通手机未开启，方向键完全交给系统/页面。
     */
    fun dpadMode(context: Context): DpadMode = when {
        SpUtils.getDpadNavPriority(context) -> DpadMode.PRIORITY
        isTv(context) -> DpadMode.LEGACY_TV
        else -> DpadMode.NONE
    }

    /** 是否需要准备 D-pad 焦点（可选中文本、容器、焦点描边、列表选中高亮）。
     * 只在 TV 上做：非 TV 设备打开“左右键优先聚焦浮层”只影响按键路由，不改变触摸 UI 的样式与焦点树。
     */
    fun needsFocusStyling(context: Context): Boolean = isTv(context)

    enum class DpadMode { NONE, LEGACY_TV, PRIORITY }

    /** 触摸事件是否来自触摸屏（TV 上接鼠标时仍准确）。 */
    fun isTouchEvent(event: MotionEvent): Boolean =
        (event.source and InputDevice.SOURCE_TOUCHSCREEN) != 0

    /**
     * 给可聚焦控件叠加 TV 焦点高亮：在保留原 `background`（按钮底色、按压涟漪等）之上
     * 叠一层只在 focused/hovered 时绘制的蓝色描边。重复调用只更新描边层，不重复包裹原背景。
     * 控件之后若重新设置 `background`，需要再次调用以恢复描边。
     */
    fun applyFocusHighlight(view: View) {
        val current = view.background
        val existingOverlay = focusRingOverlay(view)
        if (current is FocusHighlightBackground && existingOverlay != null) return
        val base = when {
            current is FocusHighlightBackground -> current.base
            else -> current
        }
        // 只处理直接作为背景的 framework RippleDrawable；LayerDrawable / 自定义背景不改动。
        // 已包裹成 FocusHighlightBackground 的控件会走上面的提前返回，不会重复设置。
        if (current is RippleDrawable) {
            current.mutate()
            current.setColor(TRANSPARENT_RIPPLE_COLOR)
        }
        val overlay = existingOverlay ?: run {
            val created = buildFocusRingOverlay(view.resources.displayMetrics.density)
            view.setTag(R.id.focus_highlight_applied, created)
            created
        }
        view.background = FocusHighlightBackground(base, overlay)
    }

    /** 取当前控件上的焦点描边层；没有时才生成并记到 tag，避免每次调用都 new。 */
    private fun focusRingOverlay(view: View): Drawable? =
        view.getTag(R.id.focus_highlight_applied) as? Drawable

    /**
     * 描边层：只在 focused / hovered / selected 状态显示蓝色描边，其余状态透明。
     * 三个状态分开注册，是因为列表行不能聚焦时靠 selected 显示选中描边，而按钮靠 focused。
     */
    private fun buildFocusRingOverlay(density: Float): Drawable {
        val focused = FocusRingDrawable(density, FOCUS_RING_COLOR)
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focused)
            addState(intArrayOf(android.R.attr.state_hovered), focused)
            addState(intArrayOf(android.R.attr.state_selected), focused)
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
    }

    /**
     * 把列表行及其子控件设为不可聚焦，让焦点留在 ListView 自身；行内子控件不抢焦点，
     * 鼠标悬停（hovered）或列表选中（selected）时由描边层给出反馈，选中行状态由
     * [attachRowSelectionHighlight] 维护。
     * 焦点留在列表上时由系统管理选中项与 DPAD_CENTER 点击（行可聚焦会导致 ListView 不进入 pressed 态、确认键不触发 item 点击）。
     */
    fun prepareListRow(row: View) {
        row.isFocusable = false
        row.isFocusableInTouchMode = false
        if (row is ViewGroup) {
            row.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        }
        applyFocusHighlight(row)
    }

    /**
     * 给 [listView] 挂上“选中行高亮”：TV 上焦点停在 ListView 自身，选中项不处于 focused 状态，
     * 行自身又被 [prepareListRow] 禁止聚焦，所以用 `selected` 状态把蓝色描边画到选中行上。
     * 只在 TV 上安装；重复调用时若监听仍是本工具的包装器则只同步选中状态，否则用当前监听重新包装安装。
     */
    fun attachRowSelectionHighlight(listView: AbsListView) {
        if (!needsFocusStyling(listView.context)) return
        val currentItemListener = listView.onItemSelectedListener
        val currentFocusListener = listView.onFocusChangeListener
        val binding = listView.getTag(R.id.list_selection_highlight) as? RowSelectionBinding
        if (binding != null &&
            currentItemListener === binding.itemSelectedListener &&
            currentFocusListener === binding.focusChangeListener
        ) {
            syncRowSelection(listView)
            return
        }
        // 业务可能替换过监听；当前监听若仍是旧包装器则取其原监听，避免重复包装。
        val itemDelegate = (currentItemListener as? RowSelectionListener)?.previous ?: currentItemListener
        val focusDelegate = (currentFocusListener as? RowFocusChangeListener)?.previous ?: currentFocusListener
        val selectionListener = RowSelectionListener(itemDelegate)
        val focusListener = RowFocusChangeListener(focusDelegate)
        listView.setTag(
            R.id.list_selection_highlight,
            RowSelectionBinding(selectionListener, focusListener)
        )
        listView.setOnItemSelectedListener(selectionListener)
        listView.setOnFocusChangeListener(focusListener)
        syncRowSelection(listView)
    }

    /** 把 [AbsListView] 当前选中行的 `selected` 状态同步一遍；用户滚动复用的行也会在 onItemSelected 后纠正。 */
    fun syncRowSelection(listView: AbsListView) {
        ensureTransparentSelector(listView)
        // 列表失去焦点时（焦点在输入框/浮层）不显示选中行描边，避免与焦点位置矛盾。
        val selected = if (listView.hasFocus()) listView.selectedItemPosition else AdapterView.INVALID_POSITION
        // 选中位置是适配器绝对位置，子视图下标需加上首个可见位置才能对应。
        val firstVisible = listView.firstVisiblePosition
        for (i in 0 until listView.childCount) {
            val child = listView.getChildAt(i)
            child.isSelected = firstVisible + i == selected
            if (needsFocusStyling(child.context) && child.background !is FocusHighlightBackground) {
                applyFocusHighlight(child)
            }
        }
    }

    /** ListView 默认 selector 会与自定义选中描边叠加；仅当 selector 仍不是本工具的清透明 drawable 时替换。 */
    private fun ensureTransparentSelector(listView: AbsListView) {
        val binding = listView.getTag(R.id.list_selection_highlight) as? RowSelectionBinding ?: return
        if (listView.selector !== binding.transparentSelector) {
            listView.selector = binding.transparentSelector
        }
    }

    /** 适配器绑定一行时同步 `selected`：滚动复用行到达当前选中位置时，选中描边仍能立即显示。 */
    fun syncRowSelectedState(row: View, parent: ViewGroup?, position: Int) {
        // 与 syncRowSelection 同口径：列表失焦时不显示选中描边；始终赋值以清除复用行旧状态。
        row.isSelected = parent is AbsListView && parent.hasFocus() && parent.selectedItemPosition == position
    }

    /** 列表选中高亮的安装记录：监听包装器用于判断业务是否替换过监听，透明 selector 避免重复分配。 */
    private class RowSelectionBinding(
        val itemSelectedListener: AdapterView.OnItemSelectedListener,
        val focusChangeListener: View.OnFocusChangeListener
    ) {
        val transparentSelector: ColorDrawable = ColorDrawable(Color.TRANSPARENT)
    }

    /** 选中项监听包装器：先同步行选中状态，再转发给安装前的监听。 */
    private class RowSelectionListener(
        val previous: AdapterView.OnItemSelectedListener?
    ) : AdapterView.OnItemSelectedListener {
        override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
            (parent as? AbsListView)?.let { TvCompat.syncRowSelection(it) }
            previous?.onItemSelected(parent, view, position, id)
        }

        override fun onNothingSelected(parent: AdapterView<*>?) {
            (parent as? AbsListView)?.let { TvCompat.syncRowSelection(it) }
            previous?.onNothingSelected(parent)
        }
    }

    /** 焦点变化监听包装器：先同步行选中状态，再转发给安装前的监听。 */
    private class RowFocusChangeListener(
        val previous: View.OnFocusChangeListener?
    ) : View.OnFocusChangeListener {
        override fun onFocusChange(v: View?, hasFocus: Boolean) {
            (v as? AbsListView)?.let { TvCompat.syncRowSelection(it) }
            previous?.onFocusChange(v, hasFocus)
        }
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

    /** 焦点是否落在输入框（含其子控件）上；上下键要留给输入框编辑/输入法，不参与区域导航。 */
    fun isTextInputFocused(focused: View?): Boolean {
        if (focused == null) return false
        var current: View? = focused
        while (current != null) {
            if (current is EditText) return true
            current = current.parent as? View
        }
        return false
    }

    /** TV 页面焦点准备：关闭容器与可选中文本的焦点，给原生可点击/可聚焦控件加焦点描边。 */
    fun preparePageFocus(root: View?) {
        if (root == null || !needsFocusStyling(root.context)) return
        excludeSelectableTextFocusRecursive(root)
        disableContainerFocus(root)
        attachListSelectionHighlights(root)
        highlightFocusables(root)
    }

    /** 弹窗统一入口：与页面同样处理焦点描边、可选中文本、容器焦点和列表选中行高亮，并补一次初始焦点。 */
    fun prepareDialogFocus(root: View?) {
        if (root == null || !needsFocusStyling(root.context)) return
        preparePageFocus(root)
        focusInitial(root, force = true)
    }

    private fun attachListSelectionHighlights(view: View) {
        if (view is AbsListView) attachRowSelectionHighlight(view)
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) {
            attachListSelectionHighlights(view.getChildAt(i))
        }
    }

    /** 仅把可选中 TextView 移出 TV 焦点树；手机仍保留长按复制/选择能力。 */
    fun excludeSelectableTextFocus(root: View?) {
        if (root == null || !needsFocusStyling(root.context)) return
        excludeSelectableTextFocusRecursive(root)
    }

    private fun disableContainerFocus(view: View) {
        if (view is ScrollView || view is android.widget.HorizontalScrollView) {
            view.isFocusable = false
            view.isFocusableInTouchMode = false
        }
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) {
            disableContainerFocus(view.getChildAt(i))
        }
    }

    private fun excludeSelectableTextFocusRecursive(view: View) {
        // textIsSelectable 会让 TextView 自带 focusable/clickable；TV 上它不该进入焦点树，
        // 否则会按布局顺序抢在按钮前面，D-pad 也无法用光标选择文本。
        if (view is TextView && view.isTextSelectable) {
            view.isFocusable = false
            view.isFocusableInTouchMode = false
        }
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) {
            excludeSelectableTextFocusRecursive(view.getChildAt(i))
        }
    }

    private fun highlightFocusables(view: View) {
        // 列表行及行内按钮由 [prepareListRow] / [syncRowSelection] 单独处理，不在这里重复加描边。
        if (view is AbsListView) return
        /** 原生可交互控件（Button / ImageButton / EditText / SeekBar）以及显式可聚焦的点击容器加描边；列表行由 [prepareListRow] 单独处理。 */
        if (isFocusHighlightTarget(view)) {
            if (view.isFocusable) applyFocusHighlight(view)
        }
        if (view !is ViewGroup) return
        for (i in 0 until view.childCount) {
            highlightFocusables(view.getChildAt(i))
        }
    }

    /** 判断控件是否属于需要焦点描边的交互控件；排除由 [prepareListRow]/[attachRowSelectionHighlight] 接管的高亮对象。 */
    private fun isFocusHighlightTarget(view: View): Boolean =
        view !is AbsListView &&
            view !is ScrollView &&
            view !is android.widget.HorizontalScrollView &&
            (
                view is android.widget.Button ||
                    view is ImageButton ||
                    view is EditText ||
                    view is SeekBar ||
                    (view.isClickable && (view.isFocusable || view.isFocusableInTouchMode))
                )

    /**
     * `post` 请求页面初始焦点：优先使用页面显式指定的 [preferred]，
     * 其次按视图树查找首个可操作控件，最后退回 [fallback]。
     * 默认只在 TV 模式生效；非 TV 设备开启“左右键优先聚焦浮层”后由调用方传 [force] = true。
     * 触摸模式下 requestFocus 失败时退回 requestFocusFromTouch 退出触摸模式，避免非 TV 键盘导航聚焦失败。
     */
    fun focusInitial(
        root: View?,
        preferred: View? = null,
        fallback: View? = null,
        force: Boolean = false
    ) {
        if (root == null || (!force && !needsFocusStyling(root.context))) return
        root.post {
            if (!root.isAttachedToWindow || root.visibility != View.VISIBLE) return@post
            if (root.findFocus()?.isFocusable == true) return@post
            val target = listOfNotNull(
                preferred?.takeIf { isAncestorOf(root, it) && canTakeFocus(it) },
                findFirstControl(root),
                fallback?.takeIf(::canTakeFocus)
            ).firstOrNull()
            target?.let { requestFocusCompat(it) }
        }
    }

    /** 判断控件当前能否取得焦点：可聚焦、可用，且自身到根的所有祖先均可见。 */
    fun canTakeFocus(view: View): Boolean {
        if (!view.isFocusable || !view.isEnabled) return false
        var current: View? = view
        while (current != null) {
            if (current.visibility != View.VISIBLE) return false
            current = current.parent as? View
        }
        return true
    }

    /**
     * 按视图树先序收集 [root] **内部**所有可聚焦子控件；可聚焦 ViewGroup 且内部没有可聚焦子控件时，
     * 该容器自身作为一项（如底部导航项 LinearLayout、带 FOCUS_BLOCK_DESCENDANTS 的列表行）。
     * [root] 自身不作为区域子控件（区域可以是可聚焦的根容器）。
     * 跳过不可见节点、[skip] 返回 true 的节点及禁用控件。供 D-pad 区域导航确定控件顺序。
     */
    fun collectFocusableControls(root: View, skip: (View) -> Boolean = { false }): List<View> {
        val result = ArrayList<View>()
        if (root.visibility != View.VISIBLE) return result
        // 根自身即使可聚焦（如播放栏根、导航栏根）也不作为区域子控件，只收集其内部控件。
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                collectFocusable(root.getChildAt(i), skip, result)
            }
        } else if (!skip(root)) {
            if (root.isFocusable && root.isEnabled) result.add(root)
        }
        return result
    }

    private fun collectFocusable(view: View, skip: (View) -> Boolean, out: MutableList<View>) {
        if (view.visibility != View.VISIBLE || skip(view)) return
        if (view is ViewGroup) {
            if (view.descendantFocusability == ViewGroup.FOCUS_BLOCK_DESCENDANTS) {
                if (view.isFocusable && view.isEnabled) out.add(view)
                return
            }
            val before = out.size
            for (i in 0 until view.childCount) {
                collectFocusable(view.getChildAt(i), skip, out)
            }
            if (out.size == before && view.isFocusable && view.isEnabled) out.add(view)
            return
        }
        if (view.isFocusable && view.isEnabled) out.add(view)
    }

    private fun findFirstControl(root: View): View? {
        if (root.visibility != View.VISIBLE) return null
        if (root is EditText && root.isFocusable) return root
        if (root is TextView && root.isTextSelectable) return null
        if (root is ScrollView || root is android.widget.HorizontalScrollView) {
            for (i in 0 until root.childCount) {
                findFirstControl(root.getChildAt(i))?.let { return it }
            }
            return null
        }
        if (root is android.widget.AdapterView<*>) {
            /** ListView / GridView 自身是焦点目标，由系统管理选中项，不往子行里钻。 */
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

    /**
     * 请求焦点并兼容触摸模式：先走普通 requestFocus，失败（如触摸模式下控件非 touch-mode）
     * 再退回 requestFocusFromTouch 退出触摸模式，确保键盘/遥控器导航能把焦点落到目标控件。
     */
    fun requestFocusCompat(view: View): Boolean {
        if (view.requestFocus()) return true
        // 触摸模式下非touch-mode控件 requestFocus 可能失败，退回 requestFocusFromTouch（会退出触摸模式）。
        if (view.isInTouchMode) return view.requestFocusFromTouch()
        return false
    }

    /** 画在当前焦点 View 上的描边，不额外分配子 View；描边粗细按屏幕密度换算。 */
    private class FocusRingDrawable(private val density: Float, private val color: Int) : Drawable() {
        override fun draw(canvas: Canvas) {
            val bounds = bounds
            if (bounds.isEmpty) return
            val stroke = (FOCUS_RING_STROKE_DP * density).toInt().coerceAtLeast(1)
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

        @Suppress("OVERRIDE_DEPRECATION")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
    }

    /** 把焦点描边叠在原背景之上：原背景（含 ripple）正常响应状态，描边层自行判断何时显示。 */
    private class FocusHighlightBackground(
        val base: Drawable?,
        overlay: Drawable
    ) : LayerDrawable(listOfNotNull(base, overlay).toTypedArray())
}
