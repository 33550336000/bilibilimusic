package com.tilixibiesi.util

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.Button
import android.widget.ListView
import android.widget.ProgressBar

object ViewUtils {

    fun applyScaleOnTouch(root: ViewGroup?) {
        // TV 遥控器通过 KeyEvent 合成触摸事件触发点击；全树挂 OnTouchListener 会
        // 干扰 D-pad 的点击派发，而 TV 上本来也没有触摸缩放需求，直接跳过。
        if (root == null || TvCompat.isTv(root.context)) return
        root.let {
            for (i in 0 until it.childCount) {
                val child = it.getChildAt(i)
                when (child) {
                    is Button -> {
                        child.setOnTouchListener(
                            ScaleTouchListener(
                                scaleDown = 0.87f,
                                durationDown = 50L,
                                durationUp = 100L
                            )
                        )
                    }
                    is ProgressBar -> {
                        child.setOnTouchListener(
                            ScaleTouchListener(
                                scaleDown = 1.2f,
                                durationDown = 50L,
                                durationUp = 150L
                            )
                        )
                    }
                    is ViewGroup -> {
                        applyScaleOnTouch(child)
                    }
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    fun applyScaleToButton(
        view: View,
        scaleDown: Float = 0.87f,
        durationDown: Long = 50L,
        durationUp: Long = 100L
    ) {
        view.setOnTouchListener { v, event ->
            if (!TvCompat.isTouchEvent(event)) {
                // D-pad 确认键会让 View 合成触摸事件；此处返回 false 交还系统，
                // 否则 OnTouchListener 吞掉事件会让焦点按钮的点击失效。
                return@setOnTouchListener false
            }
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    animateScale(v, scaleDown, durationDown)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    animateScale(v, 1f, durationUp)
                }
            }
            v.onTouchEvent(event)
            true
        }
    }

    fun applyScaleToItemView(
        view: View,
        positionProvider: () -> Int,
        scaleDown: Float = 0.95f,
        duration: Long = 100L
    ) {
        val touchSlop = ViewConfiguration.get(view.context).scaledTouchSlop
        val longPressTimeout = ViewConfiguration.getLongPressTimeout().toLong()
        var downX = 0f
        var downY = 0f
        var isSwiped = false
        var isLongPressed = false
        val longPressRunnable = Runnable {
            isLongPressed = true
            val position = positionProvider()
            val parent = view.parent
            if (position >= 0 && parent is ListView) {
                parent.onItemLongClickListener?.onItemLongClick(
                    parent, view, position, parent.getItemIdAtPosition(position)
                )
            }
        }

        view.setOnTouchListener { v, event ->
            if (!TvCompat.isTouchEvent(event)) {
                // TV 下行焦点与长按走 ListView 自身的 KeyEvent 路径，
                // 不在这里用触摸合成点击，避免与 ListView 的选择态冲突。
                return@setOnTouchListener false
            }
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    isSwiped = false
                    isLongPressed = false
                    v.removeCallbacks(longPressRunnable)
                    v.postDelayed(longPressRunnable, longPressTimeout)
                    animateScale(v, scaleDown, duration)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (dx * dx + dy * dy > touchSlop * touchSlop) {
                        isSwiped = true
                        v.removeCallbacks(longPressRunnable)
                        animateScale(v, 1f, duration)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    v.removeCallbacks(longPressRunnable)
                    animateScale(v, 1f, duration)
                    if (!isSwiped && !isLongPressed) {

                        val position = positionProvider()
                        val listView = v.parent as? ListView
                        if (position >= 0 && listView != null) {
                            listView.performItemClick(v, position, listView.getItemIdAtPosition(position))
                        } else {
                            v.performClick()
                        }
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.removeCallbacks(longPressRunnable)
                    animateScale(v, 1f, duration)
                }
            }
            true
        }
    }

    /**
     * 缩放动画的唯一实现：原先 8 处手写的
     * `animate().scaleX(x).scaleY(x).setDuration(d).start()` 链完全相同，统一收在这里。
     * 只负责发动画，触摸事件的转发与返回值仍由各自的 listener 决定，不合并 listener。
     */
    private fun animateScale(v: View, scale: Float, duration: Long) {
        v.animate()
            .scaleX(scale)
            .scaleY(scale)
            .setDuration(duration)
            .start()
    }

    @SuppressLint("ClickableViewAccessibility")
    private class ScaleTouchListener(
        private val scaleDown: Float,
        private val durationDown: Long,
        private val durationUp: Long
    ) : View.OnTouchListener {

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            if (!TvCompat.isTouchEvent(event)) return false
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    // 嵌套类不能访问外部 object 的 private 方法（会生成 SyntheticAccessor），
                    // 这里保持与其它路径相同的动画参数直接发起。
                    v.animate()
                        .scaleX(scaleDown)
                        .scaleY(scaleDown)
                        .setDuration(durationDown)
                        .start()
                    v.onTouchEvent(event)
                }
                MotionEvent.ACTION_MOVE -> {
                    v.onTouchEvent(event)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(durationUp)
                        .start()
                    v.onTouchEvent(event)
                }
            }
            return true
        }
    }
}
