package com.tilixibiesi.ui.widget

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils

import android.content.Context
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.widget.AbsListView
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView

/**
 * 下拉刷新容器：包住一个 [AbsListView]，手指下拉超过 [triggerDistance] 后松手触发刷新。
 *
 * 三个距离参数的含义：[triggerDistance] 是「松手即刷新」的阈值，
 * [maxPull] 是能拉出的最大距离（超出后阻尼加大，不再线性跟手），
 * `touchSlop` 用来区分「竖直下拉」和「列表本来就在滚」——
 * 只有当列表已经到顶、且竖直位移超过 slop 时才开始接管手势。
 *
 * [labelArmed] 记录当前是否已越过阈值，避免每帧重复设置提示文案（文案切换有开销）。
 * 刷新进行中时 [refreshEnabled] 与 `refreshing` 共同决定是否还响应手势。
 */
class PullToRefreshLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    private val triggerDistance: Float = dp(64f)

    private val maxPull: Float = dp(96f)

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var listView: AbsListView? = null
    private var header: View? = null
    private var progress: ProgressBar? = null
    private var label: TextView? = null

    private var refreshing = false
    private var dragging = false
    private var downY = 0f
    private var currentPull = 0f

    /** 当前是否已经越过触发阈值，用来避免每帧重复设置文案。 */
    private var labelArmed = false

    var onRefresh: (() -> Unit)? = null

    var refreshEnabled = true

    init {
        val container = FrameLayout(context).apply {
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, dp(96f).toInt(), Gravity.TOP)
            visibility = GONE
        }
        val bar = ProgressBar(context, null, android.R.attr.progressBarStyleSmall).apply {
            layoutParams = LayoutParams(dp(24f).toInt(), dp(24f).toInt(), Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(20f).toInt()
            }
        }
        val text = TextView(context).apply {
            layoutParams = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL).apply {
                topMargin = dp(46f).toInt()
            }
            setTextColor(0xFF1A1B21.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        container.addView(bar)
        container.addView(text)
        addView(container)
        header = container
        progress = bar
        label = text
    }

    override fun onFinishInflate() {
        super.onFinishInflate()
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child is AbsListView) {
                listView = child
                break
            }
        }

        header?.bringToFront()
    }

    private fun dp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private fun isAtTop(): Boolean {
        val lv = listView ?: return true
        if (lv.childCount == 0) return true
        if (lv.firstVisiblePosition != 0) return false
        val first = lv.getChildAt(0) ?: return true
        return first.top >= lv.paddingTop - 2
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!refreshEnabled || refreshing) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downY = ev.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = ev.y - downY
                if (!dragging && dy > touchSlop && isAtTop()) {
                    dragging = true
                    return true
                }
            }
        }
        return false
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!refreshEnabled || refreshing) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_MOVE -> {
                val dy = (ev.y - downY).coerceAtLeast(0f)

                currentPull = (dy * 0.45f).coerceAtMost(maxPull)
                header?.visibility = View.VISIBLE
                header?.translationY = currentPull - (header?.height ?: 0)
                applyPullVisual()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                dragging = false
                if (currentPull >= triggerDistance && !refreshing) {
                    startRefresh()
                } else {
                    collapse()

                    if (ev.actionMasked == MotionEvent.ACTION_UP) performClick()
                }
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    /**
     * 拖动过程中的视觉更新，每一帧都会调用。
     *
     * 文案在这里**不能**每次重新查：`LanguageUtils.getString` 内部要走
     * `getResourceEntryName` 反查资源名再查语言包，放在 ACTION_MOVE 的路径上
     * 就是每帧一次资源表查找。所以只在"松开刷新/下拉刷新"这个状态真正翻转时
     * 才设置一次文本。
     */
    private fun applyPullVisual() {
        val fraction = (currentPull / triggerDistance).coerceIn(0f, 1f)
        progress?.alpha = 0.3f + 0.7f * fraction
        label?.alpha = 0.3f + 0.7f * fraction

        val armed = currentPull >= triggerDistance
        if (armed != labelArmed) {
            labelArmed = armed
            label?.text = cachedLabel(if (armed) R.string.release_to_refresh else R.string.pull_to_refresh)
        }

        val h = header?.height ?: 0
        header?.translationY = currentPull - h
    }

    /** 文案缓存：同一个资源 id 只查一次语言包。 */
    private val labelCache = HashMap<Int, CharSequence>()

    private fun cachedLabel(resId: Int): CharSequence =
        labelCache.getOrPut(resId) { LanguageUtils.getString(context, resId) }

    private fun startRefresh() {
        refreshing = true
        currentPull = triggerDistance
        header?.visibility = View.VISIBLE
        val h = header?.height ?: 0
        header?.translationY = (triggerDistance - h).coerceAtLeast(0f)
        progress?.alpha = 1f
        label?.alpha = 1f
        label?.text = cachedLabel(R.string.refreshing)
        onRefresh?.invoke()
    }

    fun finishRefresh(success: Boolean = true) {
        refreshing = false
        if (!success) {
            label?.text = cachedLabel(R.string.refresh_failed)
            postDelayed({ collapse() }, 700L)
        } else {
            collapse()
        }
    }

    fun collapse() {
        refreshing = false
        currentPull = 0f
        // 复位"已越过阈值"的状态，否则下次下拉时文案不会从"松开刷新"切回"下拉刷新"
        labelArmed = false
        header?.animate()?.cancel()
        header?.translationY = -(header?.height ?: 0).toFloat()
        header?.visibility = View.GONE
        progress?.alpha = 1f
        label?.alpha = 1f
    }
}
