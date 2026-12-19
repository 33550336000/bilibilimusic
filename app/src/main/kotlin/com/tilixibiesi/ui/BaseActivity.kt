package com.tilixibiesi.ui
import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliLoginHelper
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.LocalizedResources
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.util.ActivityTracker
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.PredictiveBack
import com.tilixibiesi.util.ViewUtils

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.content.res.Resources
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

import kotlin.math.roundToInt

open class BaseActivity : Activity() {

    private var lastLanguageCode: String? = null

    private val languageUpdatedReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == LanguageUtils.ACTION_LANGUAGE_UPDATED) {
                lastLanguageCode = LanguageUtils.getEffectiveLanguage(applicationContext)
                recreate()
            }
        }
    }

    private var localizedResources: Resources? = null

    override fun getResources(): Resources {
        var res = localizedResources
        if (res == null) {
            res = LocalizedResources(super.getResources())
            localizedResources = res
        }
        return res
    }

    override fun attachBaseContext(newBase: Context?) {
        val wrapped = LanguageUtils.wrapContext(newBase ?: this)
        super.attachBaseContext(wrapped)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        requestedOrientation = SpUtils.getScreenOrientation(this)
        LocalizedViewFactory.install(layoutInflater)
        lastLanguageCode = LanguageUtils.getEffectiveLanguage(applicationContext)
        registerLanguageReceiver()
    }

    private fun registerLanguageReceiver() {
        val langFilter = IntentFilter(LanguageUtils.ACTION_LANGUAGE_UPDATED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(languageUpdatedReceiver, langFilter, Context.RECEIVER_EXPORTED)
        } else {

            @SuppressLint("UnspecifiedRegisterReceiverFlag")
            registerReceiver(languageUpdatedReceiver, langFilter)
        }
    }

    override fun onDestroy() {

        PredictiveBack.clearAll(this)
        try {
            unregisterReceiver(languageUpdatedReceiver)
        } catch (_: Exception) {
            AppLog.d(TAG, "注销语言广播接收器失败，可能已注销")
        }
        bestEffort { BiliLoginHelper.onActivityDestroyed(this) }
        bestEffort { ActivityTracker.onDestroyed(this) }
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        ActivityTracker.onResumed(this)
        val currentLang = LanguageUtils.getEffectiveLanguage(applicationContext)
        if (currentLang != lastLanguageCode) {
            recreate()
        }
    }

    private var scaleTouchApplied = false

    override fun onStart() {
        super.onStart()
        // 递归给整棵树重设 OnTouchListener 会覆盖页面自己挂的触摸逻辑，
        // 而且每回一次前台就全量遍历一次。内容视图在 Activity 生命周期内不变，
        // 只做一次即可。
        if (!scaleTouchApplied) {
            scaleTouchApplied = true
            val content = findViewById<ViewGroup>(android.R.id.content)
            ViewUtils.applyScaleOnTouch(content)
        }
        setupBottomNav()
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (BiliLoginHelper.handleBackPressed()) return
        super.onBackPressed()
    }

    protected fun setupBottomNav() {
        if (this !is MainPagerActivity) return

        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        val existingNav = content.findViewWithTag<View>(TAG_BOTTOM_NAV)
        val navHeightPx = (NAV_HEIGHT_DP * resources.displayMetrics.density).toInt()

        if (!SpUtils.getBottomNavEnabled(this)) {
            if (existingNav != null) {
                content.removeView(existingNav)
                for (i in 0 until content.childCount) {
                    val child = content.getChildAt(i)
                    if (child.tag == TAG_BOTTOM_NAV) continue
                    child.setPadding(
                        child.paddingLeft,
                        child.paddingTop,
                        child.paddingRight,
                        (child.paddingBottom - navHeightPx).coerceAtLeast(0)
                    )
                }
            }
            return
        }

        if (existingNav != null) {
            refreshBottomNavGlass(existingNav)
            return
        }

        val navBar = LiquidGlassLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            elevation = 12f
            tag = TAG_BOTTOM_NAV
            // 导航栏的最底层是 content（其中包含它自己与页面内容）；真正要采的是
            // 整个内容层，而不是背景层，才能透出列表/卡片的滚动内容。
            backdropSource = content
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                navHeightPx
            )
        }
        applyBottomNavGlass(navBar)
        // 亮度变化时只刷新高亮色，不能在这里调 refreshContentTint（会递归）。
        // 上面的 `this !is MainPagerActivity` 已把它智能转换；lambda 里直接调用即可。
        navBar.onBackdropLumaChanged = { updateNavHighlight() }

        for (i in 0 until content.childCount) {
            val child = content.getChildAt(i)
            if (child.tag == TAG_BOTTOM_NAV) continue
            child.setPadding(
                child.paddingLeft,
                child.paddingTop,
                child.paddingRight,
                child.paddingBottom + navHeightPx
            )
        }

        content.addView(navBar, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            navHeightPx,
            Gravity.BOTTOM
        ))

        addPagerNavButton(navBar, LanguageUtils.getString(this, R.string.playlist), MainPagerActivity.PAGE_PLAYLIST, R.drawable.ic_nav_playlist)
        addPagerNavButton(navBar, LanguageUtils.getString(this, R.string.nav_songs), MainPagerActivity.PAGE_SONGS, R.drawable.ic_nav_songs)
        if (SpUtils.getSearchMode(this)) {
            addPagerNavButton(navBar, LanguageUtils.getString(this, R.string.search), MainPagerActivity.PAGE_SEARCH, R.drawable.ic_nav_search)
        }
        addPagerNavButton(navBar, LanguageUtils.getString(this, R.string.me_title), MainPagerActivity.PAGE_ME, R.drawable.ic_nav_me)
    }

    /**
     * 按当前设置与设备能力配置底部导航栏的液态玻璃外观。
     *
     * 底部导航不启用 [LiquidGlassLayout.adaptiveContent]：它的图标/文字颜色由
     * [MainPagerActivity.updateNavHighlight] 按选中状态和背景明暗自行维护，
     * 再交给玻璃统一映射会互相覆盖。
     */
    private fun applyBottomNavGlass(nav: LiquidGlassLayout) {
        val enabled =
            SpUtils.getLiquidGlassEnabled(this) && LiquidGlassLayout.isAvailable()
        nav.tiltEnabled = true
        nav.pressEnabled = true
        nav.blurRadiusDp = 12f
        nav.cornerRadiusDp = 28f
        nav.solidWhenDisabled = false
        nav.adaptiveContent = false
        if (enabled) {
            nav.background = null
            nav.glassEnabled = true
        } else {
            nav.background = ColorDrawable(0xCC000000.toInt())
            nav.glassEnabled = false
        }
        nav.refreshContentTint()
    }

    /**
     * 重新配置已有底部导航栏的玻璃外观并强制重采背景。
     *
     * @param nav 指定的导航栏视图；为 null 时按 [TAG_BOTTOM_NAV] 查找
     */
    protected fun refreshBottomNavGlass(nav: View? = null) {
        val target = nav
            ?: findViewById<ViewGroup>(android.R.id.content)
                ?.findViewWithTag<View>(TAG_BOTTOM_NAV)
            ?: return
        val glass = target as? LiquidGlassLayout ?: return
        applyBottomNavGlass(glass)
        glass.refreshBackdrop()
    }

    private fun addPagerNavButton(navBar: LinearLayout, label: String, page: Int, iconRes: Int) {
        val self = this as MainPagerActivity
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.TRANSPARENT)
            tag = page
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
            setOnClickListener {
                self.setPage(page, smooth = false)
                self.updateNavHighlight()
            }
        }
        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(dpToPx(22), dpToPx(22))
        }
        val text = TextView(this).apply {
            text = label
            textSize = 11f
            setAllCaps(false)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxLines = 1
        }
        item.addView(icon)
        item.addView(text)
        ViewUtils.applyScaleToButton(item)
        item.setTag(R.id.nav_icon_view, icon)
        item.setTag(R.id.nav_text_view, text)
        navBar.addView(item)
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val TAG = "BaseActivity"

        const val TAG_BOTTOM_NAV = "bottom_nav_bar"
        const val NAV_HEIGHT_DP = 56
    }
}
