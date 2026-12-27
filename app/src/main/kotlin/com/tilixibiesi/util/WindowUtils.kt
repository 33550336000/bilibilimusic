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
 * 因此这里的策略是分层的：
 * - **API 35+ 完全走边到边**（系统默认已经强制边到边，颜色设置本来就是空操作，
 *   直接跳过）；隐藏系统栏用 `WindowInsetsController`。
 * - **API 30-34** 用 `setDecorFitsSystemWindows(false)` + `WindowInsetsController`。
 * - **API 21-29** 没有 `WindowInsetsController`，走旧的 `decorView.systemUiVisibility`
 *   全屏 flags（沉浸式），恢复时设回 `SYSTEM_UI_FLAG_VISIBLE`。
 *
 * 这样既不会在 35+ 上调一堆无效 API，也不会在 21-29 上调用尚不存在的 30+ API。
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
                // layoutInDisplayCutoutMode 从 API 28 才有，低版本没有刘海屏概念
                if (Build.VERSION.SDK_INT >= 28) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (peak != null) preferredRefreshRate = peak
            }
            if (Build.VERSION.SDK_INT >= 30) {
                if (Build.VERSION.SDK_INT < 35) {
                    @Suppress("DEPRECATION")
                    setDecorFitsSystemWindows(false)
                }
                insetsController?.apply {
                    hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                // API 21-29：用旧的 systemUiVisibility 全屏 flags 隐藏系统栏
                @Suppress("DEPRECATION")
                decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    )
            }

            if (peak != null && Build.VERSION.SDK_INT >= 35) {
                decorView.requestedFrameRate = View.REQUESTED_FRAME_RATE_CATEGORY_HIGH
            }
        }
    }

    private fun peakRefreshRate(activity: Activity): Float? = runCatching {
        val display = (
            if (Build.VERSION.SDK_INT >= 30) {
                activity.display
            } else {
                @Suppress("DEPRECATION")
                activity.windowManager.defaultDisplay
            }
        ) ?: return@runCatching null
        if (Build.VERSION.SDK_INT >= 23) {
            display.supportedModes.maxOfOrNull { it.refreshRate }?.takeIf { it > 0f }
        } else {
            display.refreshRate.takeIf { it > 0f }
        }
    }.getOrNull()

    fun restoreSystemUI(activity: Activity) {
        activity.window.apply {
            if (Build.VERSION.SDK_INT >= 30) {
                if (Build.VERSION.SDK_INT < 35) {
                    @Suppress("DEPRECATION")
                    setDecorFitsSystemWindows(true)
                }
                insetsController?.show(
                    WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars()
                )
            } else {
                // API 21-29：恢复默认的系统栏显示
                @Suppress("DEPRECATION")
                decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }
}
