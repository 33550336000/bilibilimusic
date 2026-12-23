package com.tilixibiesi.ui.widget

import android.content.Context
import android.graphics.Rect
import android.util.AttributeSet
import android.util.SparseArray
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import android.widget.SeekBar

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 手写的横向翻页容器（等价于简化版 ViewPager，不依赖 AndroidX）。
 *
 * 项目刻意只保留了最少的依赖，所以没有引入 ViewPager2；这里实现三个能力：
 * - 拖拽/惯性滑动切页（[OverScroller] + 速度追踪）
 * - 边缘回弹与越界阻尼
 * - 页内某个子控件要独占横向手势时，通过 [dragGuard] 让本控件放行
 *
 * 页面由 [Adapter.instantiateView] 懒创建并缓存，不做销毁复用——本项目一共就五个页面，
 * 复用带来的复杂度不值得。
 *
 * ## 可用的页是可变的（temporaryVisible）
 * 哪些页「存在」不只看 [Adapter.getCount]，还受 `pageAvailability` 与
 * [markTemporaryVisible] 两者共同决定：
 *
 * - 设置页在用户开启某些选项前是**隐藏**的，隐藏页不参与翻页序列（[visibleOrder] 会重建）。
 * - [markTemporaryVisible] 让一个本来不可用的页**临时**进入序列，典型用途是
 *   「从别处跳进搜索页」——跳过去时它需要存在，离开后应当自动收回。
 * - [requestClearTemporaryVisible] 负责收回。它**不会立刻收**：若当前正停在该页，
 *   先取消收回；若正在滑动中（非 IDLE），把请求挂到 [pendingClearTemporaryPages]，
 *   等滚动停下来再处理，否则滑动过程中页面突然消失会错位。
 *   多个临时页可同时挂起（如 settings → more_settings 链），按请求顺序依次收回；
 *   `currentPage` 切到某一页时只撤销该页自己的待收回请求，不会误清其它页。
 *
 * 因此 `isEnabled()` 的判定是「临时可见 或 pageAvailability 认可」，
 * 见 `page in temporaryVisible || ...` 那一行；新增可用性逻辑时要同时改这里。
 */
class HorizontalPager @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ViewGroup(context, attrs, defStyleAttr) {

    interface Adapter {
        fun getCount(): Int
        fun instantiateView(position: Int): View
    }

    companion object {
        const val SCROLL_STATE_IDLE = 0
        const val SCROLL_STATE_DRAGGING = 1
        const val SCROLL_STATE_SETTLING = 2

        private const val DISTANCE_THRESHOLD_RATIO = 0.35f
        private const val EDGE_RESISTANCE = 0.45f
        private const val AXIS_DOMINANCE = 0.5f

        private const val MIN_FLING_VELOCITY_DP = 400f

        private const val SETTLE_DURATION = 200
        private const val SETTLE_DECELERATION = 1.5f
        private const val CLOSE_ENOUGH_DP = 2f
    }

    var onPageChangeListener: ((position: Int) -> Unit)? = null
    var onScrollStateChanged: ((state: Int) -> Unit)? = null

    var dragGuard: ((rawX: Float, rawY: Float) -> Boolean)? = null

    var adapter: Adapter? = null
        set(value) {
            field = value
            views.clear()
            removeAllViews()
            scroller.abortAnimation()
            temporaryVisible.clear()
            cancelPendingClear()
            rebuildVisibleOrder()
            currentPage = currentPage.coerceIn(0, lastIndex())
            requestLayout()
        }

    /**
     * 待收回的临时页，按请求顺序清理。
     * 用有序集合而非单个 Int：settings → more_settings 这类页面链可能同时在途。
     */
    private val pendingClearTemporaryPages = LinkedHashSet<Int>()
    private var pendingClearRunnable: Runnable? = null

    var currentPage: Int = 0
        private set(value) {
            field = value
            // 切到某一页时，该页的待收回请求作废；其它页的仍保留。
            pendingClearTemporaryPages.remove(value)
        }

    var pageAvailability: ((page: Int) -> Boolean)? = null
        set(value) {
            field = value
            rebuildVisibleOrder()
        }

    fun refreshPages() {
        rebuildVisibleOrder()
        if (visibleOrder.indexOf(currentPage) == -1) {
            val fallback = visibleOrder.minByOrNull { abs(it - currentPage) } ?: currentPage
            currentPage = fallback
            onPageChangeListener?.invoke(fallback)
        }
        updateVisibility()
        pendingPage = currentPage
        requestLayout()
        invalidate()
    }

    private var visibleOrder: MutableList<Int> = mutableListOf()

    private fun rebuildVisibleOrder() {
        visibleOrder = (0 until pageCount).filter { isEnabled(it) }.toMutableList()
        if (pageWidthPx > 0) requestLayout()
    }

    private fun slotOf(page: Int): Int = visibleOrder.indexOf(page)

    private val temporaryVisible = mutableSetOf<Int>()

    fun markTemporaryVisible(page: Int, takeFocus: Boolean): Boolean {
        if (page !in 0 until pageCount) return false
        val changed = page !in temporaryVisible
        temporaryVisible.add(page)
        rebuildVisibleOrder()
        applyViewVisibility()
        if (pageWidthPx > 0) {
            requestLayout()
            if (takeFocus && isEnabled(page)) setCurrentPage(page, true)
        } else {
            if (takeFocus) pendingPage = page
        }
        invalidate()
        return changed
    }

    fun requestClearTemporaryVisible(page: Int) {
        if (page !in temporaryVisible) return
        if (page == currentPage) {
            // 当前页不可收回；仅撤销它自己的排队请求，不影响其它待清理页。
            pendingClearTemporaryPages.remove(page)
            return
        }
        pendingClearTemporaryPages.add(page)
        if (scrollState == SCROLL_STATE_IDLE) schedulePendingClear()
    }

    private fun schedulePendingClear() {
        if (pendingClearTemporaryPages.isEmpty()) return
        if (scrollState != SCROLL_STATE_IDLE) return
        if (pendingClearRunnable != null) return
        val r = Runnable {
            pendingClearRunnable = null
            drainPendingClear()
        }
        pendingClearRunnable = r
        post(r)
    }

    private fun drainPendingClear() {
        while (pendingClearTemporaryPages.isNotEmpty()) {
            // 入队后可能又开始滚动了：保留剩余 pending，等 settle 完成后补清。
            if (scrollState != SCROLL_STATE_IDLE) return
            val page = pendingClearTemporaryPages.first()
            pendingClearTemporaryPages.remove(page)
            // 期间可能切到了该页，或它已被手动清掉，都不能再清。
            if (page == currentPage) continue
            if (page !in temporaryVisible) continue
            clearTemporaryVisible(page)
        }
    }

    private fun cancelPendingClear() {
        pendingClearRunnable?.let { removeCallbacks(it) }
        pendingClearRunnable = null
        pendingClearTemporaryPages.clear()
    }

    fun clearPendingTemporaryClear() = cancelPendingClear()

    private fun updateVisibility() {
        for (i in 0 until views.size()) {
            val p = views.keyAt(i)
            views.valueAt(i).visibility = if (isEnabled(p)) VISIBLE else GONE
        }
    }

    private fun applyViewVisibility() {
        updateVisibility()
        ensurePages(currentPage)
    }

    fun clearTemporaryVisible(page: Int): Boolean {
        if (page !in temporaryVisible) return false
        pendingClearTemporaryPages.remove(page)
        temporaryVisible.remove(page)
        rebuildVisibleOrder()
        applyViewVisibility()
        val w = pageWidthPx
        if (w > 0 && scrollState != SCROLL_STATE_SETTLING) {
            val slot = slotOf(currentPage).coerceAtLeast(0)
            val aligned = slot * w
            if (aligned != scrollX) {
                scroller.abortAnimation()
                scrollTo(aligned, scrollY)
            }
        }
        requestLayout()
        invalidate()
        return true
    }

    private fun visibleCount(): Int = visibleOrder.size

    private fun pageAtSlot(slot: Int): Int = visibleOrder.getOrElse(slot) { currentPage }

    private val scroller = OverScroller(context, DecelerateInterpolator(SETTLE_DECELERATION))

    private val touchSlop: Int
    private val minFlingVelocity: Int
    private val maxFlingVelocity: Int
    private val closeEnough: Int
    private var velocityTracker: VelocityTracker? = null

    private val views = SparseArray<View>()

    private var pageWidthPx = 0
    private var isDragging = false
    private var dragRejected = false

    private var downOnBlockedTarget = false
    private var lastMotionX = 0f
    private var lastMotionY = 0f
    private var downX = 0f
    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var scrollState = SCROLL_STATE_IDLE
    private var pendingPage: Int? = null

    private val frameStartWatcher = android.view.ViewTreeObserver.OnPreDrawListener {
        if (needsFrameAdvance()) advanceScrollForFrame()
        true
    }

    private fun needsFrameAdvance(): Boolean =
        !scroller.isFinished || scrollState == SCROLL_STATE_SETTLING

    private var previewing = false
    private val hitRect = Rect()

    init {
        val vc = ViewConfiguration.get(context)
        touchSlop = vc.scaledPagingTouchSlop.takeIf { it > 0 } ?: vc.scaledTouchSlop
        minFlingVelocity = (MIN_FLING_VELOCITY_DP * resources.displayMetrics.density).roundToInt()
        maxFlingVelocity = vc.scaledMaximumFlingVelocity
        closeEnough = (CLOSE_ENOUGH_DP * resources.displayMetrics.density).roundToInt()
        isHorizontalScrollBarEnabled = false
        isVerticalScrollBarEnabled = false
    }

    private val pageCount: Int get() = adapter?.getCount() ?: 0
    private fun lastIndex() = (pageCount - 1).coerceAtLeast(0)

    private fun isEnabled(page: Int): Boolean =
        page in temporaryVisible || (pageAvailability?.invoke(page) ?: true)

    private fun ensureOrder() {
        if (pageCount <= 0) return
        if (visibleOrder.size != (0 until pageCount).count { isEnabled(it) }) {
            rebuildVisibleOrder()
        }
    }

    private fun ensurePages(position: Int) {
        if (position < 0 || position >= pageCount) return
        val width = pageWidthPx
        if (width <= 0) return
        ensureOrder()
        val slot = slotOf(position)
        if (slot < 0) return
        var added = false
        for (s in (slot - 1)..(slot + 1)) {
            if (s < 0 || s >= visibleCount()) continue
            val p = pageAtSlot(s)
            if (views.get(p) != null) continue
            val v = adapter?.instantiateView(p) ?: continue
            v.visibility = if (isEnabled(p)) VISIBLE else GONE
            views.put(p, v)
            addView(v, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            added = true
        }
        if (added) {
            val wSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY)
            val hSpec = MeasureSpec.makeMeasureSpec(
                height - paddingTop - paddingBottom, MeasureSpec.EXACTLY
            )
            val contentHeight = height - paddingTop - paddingBottom
            for (i in 0 until childCount) {
                val child = getChildAt(i)
                if (child.visibility == GONE || child.measuredWidth != 0) continue
                child.measure(wSpec, hSpec)
                val slotIdx = slotOf(indexOfChildInPage(child))
                if (slotIdx < 0) continue
                val left = paddingLeft + slotIdx * width
                child.layout(left, paddingTop, left + width, paddingTop + contentHeight)
            }
        }
    }

    override fun generateDefaultLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            getDefaultSize(suggestedMinimumHeight, heightMeasureSpec)
        )
        val childWidth = measuredWidth - paddingLeft - paddingRight
        if (childWidth <= 0) return
        pageWidthPx = childWidth

        val wSpec = MeasureSpec.makeMeasureSpec(childWidth, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(
            measuredHeight - paddingTop - paddingBottom, MeasureSpec.EXACTLY
        )
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            child.measure(wSpec, hSpec)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        viewTreeObserver.addOnPreDrawListener(frameStartWatcher)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        val observer = viewTreeObserver
        if (observer.isAlive) observer.removeOnPreDrawListener(frameStartWatcher)
        cancelPendingClear()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val width = r - l - paddingLeft - paddingRight
        val contentHeight = b - t - paddingTop - paddingBottom
        if (width <= 0) return

        val widthChanged = width != pageWidthPx
        pageWidthPx = width

        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == GONE) continue
            val slot = slotOf(indexOfChildInPage(child))
            if (slot < 0) continue
            val childLeft = paddingLeft + slot * width
            child.layout(
                childLeft, paddingTop,
                childLeft + width, paddingTop + contentHeight
            )
        }

        if (widthChanged || changed) {
            ensureOrder()
            val target = pendingPage ?: currentPage
            pendingPage = null
            scroller.abortAnimation()
            scrollTo(slotOf(target).coerceAtLeast(0) * width, scrollY)
            if (target != currentPage) {
                currentPage = target
                onPageChangeListener?.invoke(target)
            }
        }

        ensurePages(currentPage)

        ensureOrder()
        if (slotOf(currentPage) < 0) {
            currentPage = visibleOrder.minByOrNull { abs(it - currentPage) } ?: currentPage
            onPageChangeListener?.invoke(currentPage)
        }
        if (scrollState == SCROLL_STATE_IDLE && !previewing) {
            scrollTo(slotOf(currentPage).coerceAtLeast(0) * width, scrollY)
        }
    }

    private fun indexOfChildInPage(child: View): Int {
        for (i in 0 until views.size()) {
            if (views.valueAt(i) === child) return views.keyAt(i)
        }
        return indexOfChild(child).coerceAtLeast(0)
    }

    override fun computeScroll() {

    }

    private fun advanceScrollForFrame() {
        if (!scroller.isFinished && scroller.computeScrollOffset()) {
            scrollTo(scroller.currX, scroller.currY)
            if (scrollState == SCROLL_STATE_SETTLING) postInvalidateOnAnimation()
        } else if (scrollState == SCROLL_STATE_SETTLING) {
            settleFinished()
        }
    }

    private fun settleFinished() {
        scroller.abortAnimation()
        previewing = false
        setScrollState(SCROLL_STATE_IDLE)
        ensureOrder()
        val w = pageWidthPx
        val landedSlot = if (w > 0) (scrollX.toFloat() / w).roundToInt() else 0
        val landed = pageAtSlot(landedSlot.coerceIn(0, (visibleCount() - 1).coerceAtLeast(0)))
        if (landed != currentPage) {
            currentPage = landed
            onPageChangeListener?.invoke(landed)
        }
        if (w > 0) {
            val aligned = slotOf(currentPage).coerceAtLeast(0) * w
            if (aligned != scrollX) scrollTo(aligned, scrollY)
        }
        ensurePages(currentPage)
        schedulePendingClear()
    }

    private fun setScrollState(state: Int) {
        if (scrollState == state) return
        scrollState = state
        onScrollStateChanged?.invoke(state)
        if (state == SCROLL_STATE_IDLE) schedulePendingClear()
    }

    fun setCurrentPage(position: Int, smooth: Boolean = true) {
        ensureOrder()
        val target = position.coerceIn(0, lastIndex())
        if (target == currentPage && scrollState == SCROLL_STATE_IDLE) {
            previewing = false
            if (pageWidthPx > 0) {
                val aligned = slotOf(currentPage).coerceAtLeast(0) * pageWidthPx
                if (aligned != scrollX) scrollTo(aligned, scrollY)
            }
            return
        }
        previewing = false

        if (!isEnabled(target)) return

        if (pageWidthPx <= 0) {
            pendingPage = target
            currentPage = target
            onPageChangeListener?.invoke(target)
            return
        }
        ensurePages(target)
        currentPage = target
        onPageChangeListener?.invoke(target)

        val dest = slotOf(target).coerceAtLeast(0) * pageWidthPx
        if (!smooth || dest == scrollX) {
            scroller.abortAnimation()
            scrollTo(dest, scrollY)
            setScrollState(SCROLL_STATE_IDLE)
            return
        }
        scroller.abortAnimation()
        setScrollState(SCROLL_STATE_SETTLING)
        scroller.startScroll(scrollX, scrollY, dest - scrollX, 0, SETTLE_DURATION)
        postInvalidateOnAnimation()
    }

    fun pageScrollX(page: Int): Int? {
        if (pageWidthPx <= 0) return null
        ensureOrder()
        val slot = slotOf(page)
        if (slot < 0) return null
        ensurePages(page)
        return slot * pageWidthPx
    }

    fun previewScrollTo(x: Int) {
        if (pageWidthPx <= 0) return
        previewing = true
        scroller.abortAnimation()
        if (scrollState == SCROLL_STATE_SETTLING) setScrollState(SCROLL_STATE_IDLE)
        scrollTo(x.coerceIn(0, lastIndex() * pageWidthPx), scrollY)
        invalidate()
    }

    fun animateScrollBackTo(x: Int) {
        if (pageWidthPx <= 0) return
        if (x == scrollX) {
            previewing = false
            return
        }
        previewing = true
        scroller.abortAnimation()
        setScrollState(SCROLL_STATE_SETTLING)
        scroller.startScroll(scrollX, scrollY, x - scrollX, 0, SETTLE_DURATION)
        postInvalidateOnAnimation()
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (pageCount <= 1) return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                prepareDrag(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragRejected) return false
                if (isDragging) return true
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val dx = ev.x - lastMotionX
                val dy = ev.y - lastMotionY
                when {
                    abs(dx) > touchSlop && abs(dx) * AXIS_DOMINANCE > abs(dy) -> {
                        if (downOnBlockedTarget || isDragBlocked(ev.rawX, ev.rawY, ev.x, ev.y, dx)) {
                            dragRejected = true
                            return false
                        }
                        isDragging = true
                        setScrollState(SCROLL_STATE_DRAGGING)
                        parent?.requestDisallowInterceptTouchEvent(true)
                        lastMotionX = downX + if (dx > 0) touchSlop else -touchSlop
                        return true
                    }
                    abs(dy) > touchSlop && abs(dy) > abs(dx) -> {
                        dragRejected = true
                    }
                }
            }
            MotionEvent.ACTION_POINTER_UP -> onSecondaryPointerUp(ev)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                endDrag()
                return false
            }
        }
        return isDragging
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (pageCount <= 1) return false

        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                prepareDrag(ev)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (dragRejected) return false
                if (!isDragging) {
                    val dx = ev.x - lastMotionX
                    val dy = ev.y - lastMotionY
                    when {
                        abs(dx) > touchSlop && abs(dx) * AXIS_DOMINANCE > abs(dy) -> {
                            if (downOnBlockedTarget || isDragBlocked(ev.rawX, ev.rawY, ev.x, ev.y, dx)) {
                                dragRejected = true
                                return false
                            }
                            isDragging = true
                            setScrollState(SCROLL_STATE_DRAGGING)
                            parent?.requestDisallowInterceptTouchEvent(true)
                            lastMotionX = downX + if (dx > 0) touchSlop else -touchSlop
                        }
                        abs(dy) > touchSlop && abs(dy) > abs(dx) -> {
                            dragRejected = true
                            return false
                        }
                    }
                }
                if (isDragging) {
                    val raw = scrollX - (ev.x - lastMotionX)
                    lastMotionX = ev.x
                    lastMotionY = ev.y
                    scrollTo(applyEdgeResistance(raw).roundToInt(), scrollY)
                    velocityTracker?.addMovement(ev)
                    return true
                }
            }
            MotionEvent.ACTION_POINTER_UP -> onSecondaryPointerUp(ev)
            MotionEvent.ACTION_UP -> {
                if (isDragging) {
                    velocityTracker?.addMovement(ev)
                    velocityTracker?.computeCurrentVelocity(1000, maxFlingVelocity.toFloat())
                    val vx = currentVelocityX()
                    settleToTargetPage(vx)
                    endDrag()
                    return true
                }
                endDrag()
            }
            MotionEvent.ACTION_CANCEL -> {
                if (isDragging) setCurrentPage(currentPage, true)
                endDrag()
            }
        }
        return false
    }

    private fun prepareDrag(ev: MotionEvent) {
        if (scrollState == SCROLL_STATE_SETTLING) {
            scroller.computeScrollOffset()
            if (abs(scroller.finalX - scroller.currX) > closeEnough) {
                scroller.abortAnimation()
            } else {
                settleFinished()
            }
        } else {
            scroller.abortAnimation()
        }
        isDragging = false
        dragRejected = false
        downX = ev.x
        lastMotionX = ev.x
        lastMotionY = ev.y
        downOnBlockedTarget = isDragBlockedAtDown(ev.rawX, ev.rawY, ev.x, ev.y)
        activePointerId = ev.getPointerId(0)
        velocityTracker?.recycle()
        velocityTracker = VelocityTracker.obtain().also { it.addMovement(ev) }
    }

    private fun isDragBlockedAtDown(rawX: Float, rawY: Float, localX: Float, localY: Float): Boolean {
        if (dragGuard?.invoke(rawX, rawY) == true) return true
        for (i in childCount - 1 downTo 0) {
            val child = getChildAt(i)
            if (child.visibility != VISIBLE) continue
            val x = (localX - child.left).toInt()
            val y = (localY - child.top).toInt()
            if (x < 0 || y < 0 || x > child.width || y > child.height) continue
            if (hitSeekBar(child, rawX.toInt(), rawY.toInt())) return true
            if (canScrollHorizontally(child, -1f, x, y)) return true
            if (canScrollHorizontally(child, 1f, x, y)) return true
        }
        return false
    }

    private fun currentVelocityX(): Float {
        val vt = velocityTracker ?: return 0f
        return if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
            vt.getXVelocity(activePointerId)
        } else {
            vt.xVelocity
        }
    }

    private fun onSecondaryPointerUp(ev: MotionEvent) {
        val idx = ev.actionIndex
        if (ev.getPointerId(idx) == activePointerId) {
            val newIdx = if (idx == 0) 1 else 0
            if (newIdx < ev.pointerCount) {
                activePointerId = ev.getPointerId(newIdx)
                lastMotionX = ev.getX(newIdx)
                lastMotionY = ev.getY(newIdx)
            } else {
                activePointerId = MotionEvent.INVALID_POINTER_ID
            }
        }
    }

    private fun endDrag() {
        isDragging = false
        dragRejected = false
        downOnBlockedTarget = false
        activePointerId = MotionEvent.INVALID_POINTER_ID
        velocityTracker?.recycle()
        velocityTracker = null
        parent?.requestDisallowInterceptTouchEvent(false)
    }

    private fun applyEdgeResistance(target: Float): Float {
        val w = pageWidthPx
        if (w <= 0) return target
        val min = 0f
        val max = ((visibleCount() - 1).coerceAtLeast(0) * w).toFloat()
        return when {
            target < min -> min - (min - target) * EDGE_RESISTANCE
            target > max -> max + (target - max) * EDGE_RESISTANCE
            else -> target
        }
    }

    private fun settleToTargetPage(vx: Float) {
        val w = pageWidthPx
        if (w <= 0) return
        ensureOrder()

        val slot = slotOf(currentPage)
        val offset = (scrollX - slot * w).toFloat() / w
        var targetSlot = slot
        if (abs(vx) > minFlingVelocity) {
            targetSlot = slot + if (vx < 0) 1 else -1
        } else if (abs(offset) > DISTANCE_THRESHOLD_RATIO) {
            targetSlot = slot + if (offset > 0) 1 else -1
        }
        targetSlot = targetSlot.coerceIn(0, (visibleCount() - 1).coerceAtLeast(0))
        val target = pageAtSlot(targetSlot)

        if (target != currentPage) {
            currentPage = target
            onPageChangeListener?.invoke(target)
        }
        ensurePages(target)

        val dest = targetSlot * w
        val duration = computeSettleDuration()

        setScrollState(SCROLL_STATE_SETTLING)
        scroller.abortAnimation()
        scroller.startScroll(scrollX, scrollY, dest - scrollX, 0, duration)
        postInvalidateOnAnimation()
    }

    private fun computeSettleDuration(): Int = SETTLE_DURATION

    private fun isDragBlocked(rawX: Float, rawY: Float, localX: Float, localY: Float, dx: Float): Boolean {
        if (dragGuard?.invoke(rawX, rawY) == true) return true
        for (i in childCount - 1 downTo 0) {
            val child = getChildAt(i)
            if (child.visibility != VISIBLE) continue
            val x = (localX - child.left).toInt()
            val y = (localY - child.top).toInt()
            if (x < 0 || y < 0 || x > child.width || y > child.height) continue
            if (hitSeekBar(child, rawX.toInt(), rawY.toInt())) return true
            if (canScrollHorizontally(child, -dx, x, y)) return true
        }
        return false
    }

    private fun hitSeekBar(view: View, x: Int, y: Int): Boolean {
        if (view is SeekBar) {
            if (!view.getGlobalVisibleRect(hitRect)) return false
            hitRect.inset(0, -touchSlop)
            return hitRect.contains(x, y)
        }
        if (view is ViewGroup) {
            for (i in view.childCount - 1 downTo 0) {
                val child = view.getChildAt(i)
                if (child.visibility != VISIBLE) continue
                if (hitSeekBar(child, x, y)) return true
            }
        }
        return false
    }

    private fun canScrollHorizontally(v: View, dx: Float, x: Int, y: Int): Boolean {
        if (v is ViewGroup) {
            val scrollX = v.scrollX
            val scrollY = v.scrollY
            for (i in v.childCount - 1 downTo 0) {
                val child = v.getChildAt(i)
                if (x + scrollX < child.left || x + scrollX >= child.right) continue
                if (y + scrollY < child.top || y + scrollY >= child.bottom) continue
                if (canScrollHorizontally(
                        child, dx,
                        x + scrollX - child.left,
                        y + scrollY - child.top
                    )
                ) return true
            }
        }
        return v.canScrollHorizontally(dx.toInt())
    }
}
