package com.tilixibiesi.util

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager

/**
 * 全屏与系统栏控制。
 *
 * ## 关于几条已废弃的 Window API
 * `Window.statusBarColor` / `navigationBarColor` / `setDecorFitsSystemWindows` 在
 * API 35 起被标记废弃，官方方向是"边到边 + 用 insets 控制内容避让"。但本项目的
 * 界面大量依赖"系统栏透明 + 自己画背景"，而 `enableEdgeToEdge()` 属于 AndroidX，
 * 本项目为零依赖、不能引入。
 *
 * 因此这里的策略是明确的：**API 35+ 完全走边到边**（系统默认已经强制边到边，
 * 颜色设置本来就是空操作，直接跳过），低版本继续用旧 API 并就地抑制弃用警告。
 * 这样既不会在 35+ 上调一堆无效 API，也不会把低版本行为改坏。
 */
object WindowUtils {

    fun setFullScreen(activity: Activity) {
        val peak = peakRefreshRate(activity)
        activity.window.apply {
            addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            // API 35+ 起系统强制边到边，这两个颜色属性已经是空操作
            if (Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                statusBarColor = Color.TRANSPARENT
                @Suppress("DEPRECATION")
                navigationBarColor = Color.TRANSPARENT
            }
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            attributes = attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES

                if (peak != null) preferredRefreshRate = peak
            }
            if (Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                setDecorFitsSystemWindows(false)
            }
            insetsController?.apply {
                hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }

            if (peak != null && Build.VERSION.SDK_INT >= 35) {
                decorView.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            }
        }
    }

    private fun peakRefreshRate(activity: Activity): Float? = runCatching {
        activity.display?.supportedModes?.maxOfOrNull { it.refreshRate }?.takeIf { it > 0f }
    }.getOrNull()

    fun restoreSystemUI(activity: Activity) {
        activity.window.apply {
            if (Build.VERSION.SDK_INT < 35) {
                @Suppress("DEPRECATION")
                setDecorFitsSystemWindows(true)
            }
            insetsController?.show(
                WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
            )
        }
    }
}
