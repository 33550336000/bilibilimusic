package com.tilixibiesi.ui

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliLoginHelper
import com.tilixibiesi.data.AppPermissionsBridge
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.data.StoragePaths
import com.tilixibiesi.ui.page.BasePage
import com.tilixibiesi.ui.page.MePage
import com.tilixibiesi.ui.page.MoreSettingsPage
import com.tilixibiesi.ui.page.PageHost
import com.tilixibiesi.ui.page.PlaylistPage
import com.tilixibiesi.ui.page.SearchPage
import com.tilixibiesi.ui.page.SettingsPage
import com.tilixibiesi.ui.page.SongsPage
import com.tilixibiesi.ui.widget.GlassStyle
import com.tilixibiesi.ui.widget.HorizontalPager
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.ui.widget.PlaybackBar
import com.tilixibiesi.ui.widget.applyGlassStyle
import com.tilixibiesi.util.BackgroundHelper
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.PredictiveBack
import com.tilixibiesi.util.ToastUtils
import com.tilixibiesi.util.TvCompat
import com.tilixibiesi.util.ViewUtils
import com.tilixibiesi.util.WindowUtils

import android.annotation.SuppressLint
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

import kotlin.math.roundToInt

/**
 * 应用主界面：一个横向翻页容器，装着六个 [BasePage]（歌单 / 歌曲 / 搜索 / 我的 / 设置 / 更多设置）。
 *
 * 这个 Activity 只负责"框架"：
 * - 创建并持有六个页面实例，通过 [PageHost] 把切页、请求权限、startActivityForResult
 *   等能力转交给页面
 * - 维护背景层（[backgroundLayer]）、悬浮播放条等跨页面共用的视图
 * - 处理 VideoPlayer 全屏时的返回键拦截
 *
 * 各页面自己的 UI 与逻辑都在 `ui/page/` 下，这里不要写业务代码。
 *
 * 页面下标见 [PAGE_PLAYLIST] 等常量；外部跳转到某个页面时用
 * [EXTRA_TARGET_PAGE] 传下标即可。
 */
class MainPagerActivity : BaseActivity(), PageHost {

    companion object {
        const val PAGE_PLAYLIST = 0
        const val PAGE_SONGS = 1
        const val PAGE_SEARCH = 2
        const val PAGE_ME = 3
        const val PAGE_SETTINGS = 4
        const val PAGE_MORE_SETTINGS = 5

        const val EXTRA_TARGET_PAGE = "target_page"
        const val EXTRA_ADJUST_SEARCH_BUTTON = "adjust_search_button"

        private const val TAG_BOTTOM_NAV = "bottom_nav_bar"
        private const val NAV_HEIGHT_DP = 56

        /**
         * 底部导航栏的玻璃外观。
         *
         * 不启用 `adaptiveContent`：图标/文字颜色由 [updateNavHighlight] 按选中状态
         * 和背景明暗自行维护，再交给玻璃统一映射会互相覆盖。
         * 关闭玻璃时用 `0xCC000000` 纯色底（不是卡片的半透明底），与播放条/卡片不同。
         */
        private val BOTTOM_NAV_GLASS_STYLE = GlassStyle(
            cornerDp = 28f,
            blurDp = 12f,
            adaptiveContent = false,
            tiltEnabled = true,
            pressEnabled = true,
            solidWhenDisabled = false,
            disabledBackgroundColor = 0xCC000000.toInt()
        )
    }

    private lateinit var pager: HorizontalPager
    private lateinit var contentLayer: FrameLayout

    lateinit var backgroundLayer: FrameLayout
        private set
    private lateinit var pages: Array<BasePage>
    private lateinit var floatingPlayerBar: View
    private lateinit var rootView: FrameLayout
    private var playerBarWanted = false
    private var videoFullscreen = false
    private var playerBarInset = 0

    val floatingPlayerBarInset: Int get() = playerBarInset

    private var currentPosition = PAGE_SONGS
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 冷启动时 ADB 的 storage_root extra 只能在宿主处理：页面是懒创建的，
        // 若等页面 onNewIntent，extra 可能因页面尚未创建而丢失。必须在建页前完成切根迁移，
        // 这样各页面随后创建时读到的就是新根。这里不提前 return/recreate：尚未建页时
        // 销毁实例会访问未初始化的 pages/backgroundLayer。
        if (applyStorageRootExtra(intent)) {
            LanguageUtils.refreshLanguageMap(this)
            requestedOrientation = SpUtils.getScreenOrientation(this)
        }

        pages = arrayOf(
            PlaylistPage(this),
            SongsPage(this),
            SearchPage(this),
            MePage(this),
            SettingsPage(this),
            MoreSettingsPage(this)
        )

        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        rootView = root

        contentLayer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        backgroundLayer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        pager = HorizontalPager(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            adapter = object : HorizontalPager.Adapter {
                override fun getCount(): Int = pages.size
                override fun instantiateView(position: Int): View {
                    val page = pages[position]
                    return page.performCreate(this@MainPagerActivity, null).also { view ->
                        if (playerBarInset > 0) applyPlayerBarInsetTo(view)
                        if (position == currentPosition) notifyPageShown(position)
                    }
                }
            }
            onPageChangeListener = { pos -> handlePageChanged(pos) }
            onScrollStateChanged = { _ -> invalidateGlassBackdrop() }
            dragGuard = { _, _ ->
                pageAt<SearchPage>(PAGE_SEARCH)?.isVideoFullscreenActive == true
            }
        }
        applySearchPageAvailability()
        contentLayer.addView(backgroundLayer)
        contentLayer.addView(pager)
        root.addView(contentLayer)
        floatingPlayerBar = layoutInflater.inflate(R.layout.layout_floating_player, root, false)
        (floatingPlayerBar as? LiquidGlassLayout)?.apply {
            // 采样源暂保持 contentLayer（内容透出观感）。
            //
            // 曾经改成过 backgroundLayer 以消除列表滚动时的整树重采样
            // （contentLayer 含整个 Pager，列表滚动会让 scrollSignature 每秒变化
            //  数十次，每次 miss 都要把整棵树软件重绘进离屏 Bitmap 再模糊）。
            // 但那样播放条下方就不再透出页面内容了，属于观感变化，
            // 因此回退为默认保留内容透出，计划后续做成用户可选设置项。
            PlaybackBar.configureGlass(this@apply, contentLayer)
        }
        floatingPlayerBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            applyPlayerBarInset()
        }
        root.addView(floatingPlayerBar)
        setContentView(root)
        WindowUtils.setFullScreen(this)
        applyBackground()

        val target = intent.getIntExtra(EXTRA_TARGET_PAGE, PAGE_SONGS).coerceIn(0, pages.size - 1)
        val safeTarget =
            if (target == PAGE_SEARCH && !SpUtils.getSearchMode(this)) PAGE_SONGS else target
        currentPosition = safeTarget
        // 设置页与更多设置页都不在底部导航里，指定跳到它们时要先把临时可见标上，
        // 否则 setCurrentPage 会因页面不可用而直接返回，界面停在别的页。
        if (safeTarget == PAGE_SETTINGS || safeTarget == PAGE_MORE_SETTINGS) {
            pager.markTemporaryVisible(PAGE_SETTINGS, takeFocus = false)
        }
        if (safeTarget == PAGE_MORE_SETTINGS) {
            pager.markTemporaryVisible(PAGE_MORE_SETTINGS, takeFocus = false)
        }
        pager.setCurrentPage(safeTarget, false)
        if (TvCompat.isTv(this)) {
            // TV 上遥控器靠焦点树导航；启动时把焦点落到导航项，否则按 D-pad 无目标。
            requestNavFocus(safeTarget)
        }

        AppPermissionsBridge.request(this)

        primeBackAnimation()
    }

    /**
     * 预测性返回的预热，**只在 onCreate 调用一次**。
     *
     * 系统要等本进程发生过一次 Activity 切换后才会派发返回手势的进度帧；
     * 没有这一步，冷启动后所有页面的预测性返回预览都会失效（返回本身仍可用），
     * 必须切后台再回来才恢复。预热页见 [BackGesturePrimerActivity]。
     *
     * 它不继承高刷新率，会以 60Hz 运行，所以绝不能放进 onResume —
     * 那样每次回到本页都会把帧率拉到 60Hz 再升回 120Hz，表现为明显卡顿。
     */
    private fun primeBackAnimation() {
        if (Build.VERSION.SDK_INT < 34) return
        window.decorView.post {
            if (isFinishing || isDestroyed) return@post
            startActivity(Intent(this, BackGesturePrimerActivity::class.java))
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    /**
     * 按页下标取页面并转型成具体类型。
     *
     * [pages] 声明为 `Array<BasePage>`，而宿主需要调用具体页的公开方法
     * （`SongsPage.enterAdjustModeFromHost`、`SearchPage.isVideoFullscreenActive` 等），
     * 所以每个调用点都要转型。把「取下标 + 判空 + 安全转型」收敛到这里，
     * 避免 `(pages.getOrNull(PAGE_X) as? XxxPage)?.foo()` 在全文件重复出现——
     * 那样改页面类型时得逐个搜索修改。
     *
     * @return 指定下标的页面，类型不匹配或下标越界时返回 null。
     */
    private inline fun <reified T : BasePage> pageAt(index: Int): T? =
        pages.getOrNull(index) as? T

    override fun onStart() {
        super.onStart()
        started = true
        pages.getOrNull(currentPosition)?.let { page ->
            if (page.created) notifyPageShown(currentPosition)
        }
    }

    /**
     * [BaseActivity.onStart] 的底栏钩子：底栏只属于主界面，创建/移除/玻璃刷新都在这里。
     *
     * 关闭底栏开关时移除已有底栏并回退各 child 的底部 padding；开启时复用已有底栏、
     * 只刷新玻璃，没有才新建。
     */
    override fun onStartBottomNav() {
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        if (!SpUtils.getBottomNavEnabled(this)) {
            removeBottomNav()
            return
        }
        val existingNav = content.findViewWithTag<View>(TAG_BOTTOM_NAV)
        if (existingNav != null) {
            refreshBottomNavGlass(existingNav)
            return
        }
        addBottomNav(content)
    }

    private fun addBottomNav(content: ViewGroup) {
        val navHeightPx = navHeightPx()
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

        addPagerNavButton(navBar, LanguageUtils.getString(this, R.string.playlist), PAGE_PLAYLIST, R.drawable.ic_nav_playlist)
        addPagerNavButton(navBar, LanguageUtils.getString(this, R.string.nav_songs), PAGE_SONGS, R.drawable.ic_nav_songs)
        if (SpUtils.getSearchMode(this)) {
            addPagerNavButton(navBar, LanguageUtils.getString(this, R.string.search), PAGE_SEARCH, R.drawable.ic_nav_search)
        }
        addPagerNavButton(navBar, LanguageUtils.getString(this, R.string.me_title), PAGE_ME, R.drawable.ic_nav_me)
    }

    /** 移除已有底栏，并把之前给各 child 加上的底部 padding 回退掉。 */
    private fun removeBottomNav() {
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        val existing = content.findViewWithTag<View>(TAG_BOTTOM_NAV) ?: return
        val navHeightPx = navHeightPx()
        content.removeView(existing)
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

    /**
     * 按当前设置与设备能力配置底部导航栏的液态玻璃外观。
     *
     * 底部导航不启用 [LiquidGlassLayout.adaptiveContent]：它的图标/文字颜色由
     * [updateNavHighlight] 按选中状态和背景明暗自行维护，再交给玻璃统一映射会互相覆盖。
     */
    private fun applyBottomNavGlass(nav: LiquidGlassLayout) {
        val enabled =
            SpUtils.getLiquidGlassEnabled(this) && LiquidGlassLayout.isAvailable()
        nav.applyGlassStyle(
            enabled = enabled,
            backdrop = null,
            overlay = null,
            style = BOTTOM_NAV_GLASS_STYLE
        )
        nav.refreshContentTint()
    }

    /**
     * 重新配置已有底部导航栏的玻璃外观并强制重采背景。
     *
     * @param nav 指定的导航栏视图；为 null 时按 [TAG_BOTTOM_NAV] 查找
     */
    private fun refreshBottomNavGlass(nav: View? = null) {
        val target = nav
            ?: findViewById<ViewGroup>(android.R.id.content)
                ?.findViewWithTag<View>(TAG_BOTTOM_NAV)
            ?: return
        val glass = target as? LiquidGlassLayout ?: return
        applyBottomNavGlass(glass)
        glass.refreshBackdrop()
    }

    private fun navHeightPx(): Int =
        (NAV_HEIGHT_DP * resources.displayMetrics.density).toInt()

    private fun addPagerNavButton(navBar: LinearLayout, label: String, page: Int, iconRes: Int) {
        val tvMode = TvCompat.isTv(this)
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.TRANSPARENT)
            tag = page
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
            isFocusable = tvMode
            isClickable = true
            if (tvMode) TvCompat.applyFocusHighlight(this)
            setOnClickListener {
                this@MainPagerActivity.setPage(page, smooth = false)
                this@MainPagerActivity.updateNavHighlight()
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

    /**
     * TV 模式把焦点落到当前页首个可操作控件。
     *
     * 底栏开启时优先聚焦对应导航项，方便左右键切页；底栏关闭（这是电视上常见的
     * 精简设置）时，不能停在找不到底栏的分支上，否则设置页/搜索页的 ScrollView
     * 会保留焦点而 D-pad 无法进入按钮或搜索栏，必须退回页面自身的首个控件。
     */
    private fun requestNavFocus(page: Int) {
        if (!TvCompat.isTv(this)) return
        updateNavHighlight()
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        val nav = content.findViewWithTag<View>(TAG_BOTTOM_NAV) as? ViewGroup
        val activePage = when (page) {
            PAGE_SETTINGS, PAGE_MORE_SETTINGS -> PAGE_ME
            else -> page
        }
        if (nav != null) {
            nav.post {
                if (isFinishing || isDestroyed) return@post
                val target = (0 until nav.childCount)
                    .map { nav.getChildAt(it) }
                    .firstOrNull { (it.tag as? Int) == activePage }
                if (target != null) target.requestFocus()
                else TvCompat.focusFirstControl(pages.getOrNull(page)?.pageView, currentFocus)
            }
        } else {
            TvCompat.focusFirstControl(pages.getOrNull(page)?.pageView, currentFocus)
        }
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).roundToInt()

    private fun notifyPageShown(position: Int) {
        val page = pages.getOrNull(position) ?: return
        if (!page.created) return
        page.onPageShow()
        updateNavHighlight()
        // 页面的 onResume/onPause 只在"切页"时由这里驱动一次。
        // Activity 自己的 onResume 也会调当前页的 onResume，两处都调会让
        // SongsPage.onResume 这类带 IO 与整表 notify 的实现一次切换跑两遍。
        if (started) {
            page.onResume()
            pages.forEachIndexed { i, p ->
                if (i != position && p.created) p.onPause()
            }
        }
    }

    private fun applyPlayerBarInset() {
        val inset = if (floatingPlayerBar.visibility == View.VISIBLE) {
            val margin = (floatingPlayerBar.layoutParams as? ViewGroup.MarginLayoutParams)
                ?.bottomMargin ?: 0
            floatingPlayerBar.height + margin
        } else {
            0
        }
        if (inset == playerBarInset) return
        playerBarInset = inset
        pages.forEach { page ->
            page.pageView?.let { applyPlayerBarInsetTo(it) }
            (page as? SongsPage)?.repositionSearchButton()
        }
    }

    private fun applyPlayerBarInsetTo(pageRoot: View) {
        val scrollable = findScrollContainer(pageRoot) ?: pageRoot
        if (scrollable.paddingBottom == playerBarInset) return
        scrollable.setPadding(
            scrollable.paddingLeft,
            scrollable.paddingTop,
            scrollable.paddingRight,
            playerBarInset
        )
        (scrollable as? ViewGroup)?.clipToPadding = false
    }

    private fun findScrollContainer(root: View): View? {
        if (root is android.widget.AbsListView || root is android.widget.ScrollView) return root
        if (root !is ViewGroup) return null
        for (i in 0 until root.childCount) {
            findScrollContainer(root.getChildAt(i))?.let { return it }
        }
        return null
    }

    fun invalidateGlassBackdrop() {
        (floatingPlayerBar as? LiquidGlassLayout)?.refreshBackdrop()
    }

    fun refreshFloatingPlayerBar() {
        (floatingPlayerBar as? LiquidGlassLayout)?.let {
            PlaybackBar.configureGlass(it, contentLayer)
            it.refreshBackdrop()
        }
        refreshBottomNavGlass()
        updateNavHighlight()
    }

    fun setFloatingPlayerBarVisible(visible: Boolean) {
        playerBarWanted = visible
        updateFloatingPlayerBar()
    }

    fun setVideoFullscreen(active: Boolean) {
        videoFullscreen = active
        updateFloatingPlayerBar()
    }

    private fun updateFloatingPlayerBar() {
        val visible = playerBarWanted && !videoFullscreen
        if ((floatingPlayerBar.visibility == View.VISIBLE) != visible) {
            floatingPlayerBar.visibility = if (visible) View.VISIBLE else View.GONE
        }
        applyPlayerBarInset()
    }

    private fun handlePageChanged(position: Int) {
        val oldIndex = currentPosition
        if (oldIndex == position) return
        currentPosition = position

        pages.getOrNull(oldIndex)?.takeIf { it.created }?.onPageHide()
        notifyPageShown(position)

        if (position != PAGE_SEARCH && !isPageAvailable(PAGE_SEARCH)) {
            pager.requestClearTemporaryVisible(PAGE_SEARCH)
        }
        // 设置页与更多设置页互相切换时要保留设置页（更多设置页的返回目标），
        // 只有离开这两页时才清理设置页；离开更多设置页就清理更多设置页。
        if (position != PAGE_SETTINGS && position != PAGE_MORE_SETTINGS) {
            pager.requestClearTemporaryVisible(PAGE_SETTINGS)
        }
        if (position != PAGE_MORE_SETTINGS) {
            pager.requestClearTemporaryVisible(PAGE_MORE_SETTINGS)
        }
        requestNavFocus(position)
    }

    fun updateNavHighlight() {
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        val nav = content.findViewWithTag<View>(TAG_BOTTOM_NAV) as? ViewGroup
            ?: return
        val glass = nav as? LiquidGlassLayout
        // 未采样前按暗底兜底；updateNavHighlight 里不能调 refreshContentTint，
        // 否则会经 onBackdropLumaChanged 再次回到这里形成递归。
        val dark = glass?.let { if (it.hasSampledBackdrop) it.isBackdropDark else true } ?: true
        val highlight = Color.parseColor("#00A0FF")
        val idleColor = if (dark) Color.WHITE else 0xFF16181D.toInt()
        // 设置页与更多设置页都不在底部导航里，高亮它们所属的“我的”。
        val activeNavPage = when (currentPosition) {
            PAGE_SETTINGS, PAGE_MORE_SETTINGS -> PAGE_ME
            else -> currentPosition
        }
        for (i in 0 until nav.childCount) {
            val item = nav.getChildAt(i) as? ViewGroup ?: continue
            val highlighted = (item.tag as? Int) == activeNavPage
            val color = if (highlighted) highlight else idleColor
            (item.getTag(R.id.nav_icon_view) as? ImageView)?.imageTintList =
                ColorStateList.valueOf(color)
            (item.getTag(R.id.nav_text_view) as? android.widget.TextView)?.setTextColor(color)
        }
    }

    private fun applyBackground(landscape: Boolean? = null) {
        BackgroundHelper.applyBackground(this, backgroundLayer, SpUtils.getBackgroundAlpha(this), landscape)
        // 背景图/透明度变了，所有玻璃都要重采；播放条在 refreshBackground 里
        // 还会再调一次 invalidateGlassBackdrop，这里不重复。
        LiquidGlassLayout.notifyContentChanged()
    }

    fun refreshBackground() {
        applyBackground()
        invalidateGlassBackdrop()
    }

    override fun onResume() {
        super.onResume()
        WindowUtils.setFullScreen(this)
        applyBackground()
        BackgroundHelper.setActive(backgroundLayer, true)
        // 当前页的 onResume 由 onStart 里的 notifyPageShown 驱动（onStart 一定先于
        // onResume 执行），这里不再重复调用——否则每次回到前台页面 onResume 会跑两遍，
        // 而 SongsPage.onResume 里有文件遍历与整表 notify。
        PredictiveBack.register(
            this,
            PredictiveBack.TAG_PAGER,
            onInvoke = {
                if (BiliLoginHelper.handleBackPressed()) return@register
                if (handleBackPressed()) return@register
                if (currentPosition == PAGE_SONGS) {
                    finish()
                } else {
                    pager.pageScrollX(currentPosition)?.let { pager.animateScrollBackTo(it) }
                }
            },
            onProgress = { if (currentPosition != PAGE_SONGS) onBackProgressPreview(it) },
            onCancel = { if (currentPosition != PAGE_SONGS) onBackCancelPreview() }
        )
    }

    override fun onPause() {
        pages.getOrNull(currentPosition)?.takeIf { it.created }?.onPause()
        BackgroundHelper.setActive(backgroundLayer, false)
        super.onPause()
    }

    private fun onBackProgressPreview(progress: Float) {
        if (currentPosition == PAGE_SONGS) return
        val from = pager.pageScrollX(currentPosition) ?: return

        // 设置页从“我的”进入、更多设置页从设置页进入；预览要朝对应的返回目标滑。
        val backTarget = when (currentPosition) {
            PAGE_MORE_SETTINGS -> PAGE_SETTINGS
            PAGE_SETTINGS -> PAGE_ME
            else -> PAGE_SONGS
        }
        val to = pager.pageScrollX(backTarget) ?: return
        invalidateGlassBackdrop()
        pager.previewScrollTo((from + (to - from) * progress).toInt())
    }

    private fun onBackCancelPreview() {
        if (currentPosition == PAGE_SONGS) return
        pager.pageScrollX(currentPosition)?.let { pager.animateScrollBackTo(it) }
    }

    override fun onDestroy() {

        PredictiveBack.clearAll(this)

        bestEffort { BackgroundHelper.release(backgroundLayer) }
        pages.forEach { page ->
            if (page.created) bestEffort { page.onDestroy() }
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 运行中切根：成功就重建界面，让各页按新根重新加载数据与缓存。
        if (applyStorageRootExtra(intent)) {
            recreate()
            return
        }
        pages.forEach { if (it.created) it.onNewIntent(intent) }

        intent.getIntExtra(EXTRA_TARGET_PAGE, -1).takeIf { it in 0..pages.size - 1 }
            ?.let { setPage(it, false) }
        if (intent.getBooleanExtra(EXTRA_ADJUST_SEARCH_BUTTON, false)) {
            pageAt<SongsPage>(PAGE_SONGS)?.enterAdjustModeFromHost()
        }
    }

    /**
     * 处理 ADB 传入的 `storage_root` extra（如切到 `/data/data/com.tilixibiesi`）。
     *
     * @return 是否真的切换成功；未携带、与当前根相同或迁移失败均返回 false。
     */
    private fun applyStorageRootExtra(intent: Intent?): Boolean {
        val path = intent?.getStringExtra(StoragePaths.EXTRA_STORAGE_ROOT)
            ?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        if (path.trimEnd('/') == StoragePaths.root()) return false
        val success = StoragePaths.applyNewRoot(this, path)
        if (success) {
            ToastUtils.show(
                this,
                LanguageUtils.getString(this, R.string.toast_storage_switched, StoragePaths.root())
            )
        }
        return success
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        pages.forEach { if (it.created) it.onConfigurationChanged(newConfig) }
        // 横竖屏各有一张默认背景，方向变了要立刻换上对应那张
        applyBackground(BackgroundHelper.isLandscapeFromOrientation(newConfig.orientation))
        invalidateGlassBackdrop()
        rootView.forceLayout()
        contentLayer.forceLayout()
        pager.forceLayout()
        backgroundLayer.forceLayout()
        floatingPlayerBar.forceLayout()
        pages.forEach { page ->
            page.pageView?.let { view ->
                view.forceLayout()
                requestGlassReset(view)
            }
        }
        awaitPlayerBarLayout()
    }

    private fun awaitPlayerBarLayout() {
        floatingPlayerBar.addOnLayoutChangeListener(
            object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View, left: Int, top: Int, right: Int, bottom: Int,
                    oldLeft: Int, oldTop: Int, oldRight: Int, oldBottom: Int
                ) {
                    v.removeOnLayoutChangeListener(this)
                    if (isFinishing || isDestroyed) return
                    applyPlayerBarInset()
                    invalidateGlassBackdrop()
                }
            }
        )
    }

    private fun requestGlassReset(root: View) {
        if (root is LiquidGlassLayout) root.invalidateBackdrop()
        if (root !is ViewGroup) return
        for (i in 0 until root.childCount) requestGlassReset(root.getChildAt(i))
    }

    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (BiliLoginHelper.handleBackPressed()) return
        if (handleBackPressed()) return
        super.onBackPressed()
    }

    private fun handleBackPressed(): Boolean {
        if (pageAt<SongsPage>(PAGE_SONGS)?.handleNowPlayingBack() == true) return true
        val page = pages.getOrNull(currentPosition)
        if (page?.created == true && page.onBackPressed()) return true
        if (currentPosition == PAGE_MORE_SETTINGS) {
            setPage(PAGE_SETTINGS, true)
            return true
        }
        if (currentPosition == PAGE_SETTINGS) {
            setPage(PAGE_ME, true)
            return true
        }
        if (currentPosition != PAGE_SONGS) {
            setPage(PAGE_SONGS, true)
            return true
        }
        return false
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val page = pages.getOrNull(currentPosition)
        if (page?.created == true && page.onKeyDown(keyCode, event)) return true
        // TV 遥控器左右键切页：仅在焦点不在输入框/进度条/可横向滚动列表时消费，
        // 避免干扰页内自身的横向焦点导航（如 B 站视频网格、SeekBar）。
        if (event.repeatCount == 0 && TvCompat.isTv(this) &&
            !TvCompat.shouldIgnoreHorizontalDpad(currentFocus)
        ) {
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    val prev = currentPosition - 1
                    if (prev >= 0 && isPageAvailable(prev)) {
                        setPage(prev, true)
                        return true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    val next = currentPosition + 1
                    if (next < pages.size && isPageAvailable(next)) {
                        setPage(next, true)
                        return true
                    }
                }
            }
        }
        val handled = super.onKeyDown(keyCode, event)
        // 悬浮播放条在自己那层，和当前页不在同一个 ViewGroup 里，系统焦点搜索
        // 到它之后就出不来了（尤其底栏关闭时）。上下键走出播放条后把焦点带回当前页。
        if (!handled && TvCompat.isTv(this) && currentFocus != null &&
            (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
        ) {
            val pageRoot = pages.getOrNull(currentPosition)?.pageView
            if (pageRoot != null && !TvCompat.isAncestorOf(pageRoot, currentFocus)) {
                TvCompat.focusFirstControl(pageRoot)
            }
        }
        return handled
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        pendingResultTarget?.let { target ->
            pendingResultTarget = null
            target.onActivityResult(requestCode, resultCode, data)
            return
        }
        pages.forEach { if (it.created) it.onActivityResult(requestCode, resultCode, data) }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        pages.forEach {
            if (it.created) it.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }

    private var pendingResultTarget: BasePage? = null

    internal fun debugPageIndex(): Int = currentPosition

    internal fun debugPageOrNull(index: Int): BasePage? = pages.getOrNull(index)

    override fun setPage(position: Int, smooth: Boolean) {
        val target = position.coerceIn(0, pages.size - 1)
        if (target == PAGE_SEARCH && !isPageAvailable(PAGE_SEARCH)) {
            pager.markTemporaryVisible(PAGE_SEARCH, takeFocus = false)
        }
        if (target == PAGE_SETTINGS || target == PAGE_MORE_SETTINGS) {
            pager.markTemporaryVisible(PAGE_SETTINGS, takeFocus = false)
        }
        if (target == PAGE_MORE_SETTINGS) {
            pager.markTemporaryVisible(PAGE_MORE_SETTINGS, takeFocus = false)
        }
        pager.setCurrentPage(target, smooth)
        if (target != currentPosition) handlePageChanged(target)
    }

    /** 设置页不在底部导航里，只能从“我的”页进入。 */
    fun openSettingsPage() {
        setPage(PAGE_SETTINGS, true)
    }

    /** 更多设置页不在底部导航里，只能从设置页进入；返回键回到设置页。 */
    fun openMoreSettingsPage() {
        setPage(PAGE_MORE_SETTINGS, true)
    }

    fun onMainSourceChanged() {
        pageAt<SongsPage>(PAGE_SONGS)
            ?.takeIf { it.created }
            ?.onMainSourceChanged()
    }

    override fun startActivityForResult(page: BasePage, intent: Intent, requestCode: Int) {
        pendingResultTarget = page
        @Suppress("DEPRECATION")
        super.startActivityForResult(intent, requestCode)
    }

    fun refreshBottomNav() {
        pager.clearTemporaryVisible(PAGE_SEARCH)
        pager.clearPendingTemporaryClear()
        applySearchPageAvailability()

        // 重新对齐设置页链的临时可见状态：它们不参与常规翻页，
        // 但当前页必须留在可见顺序里，否则 refreshPages 会把它踢到别的页。
        when (currentPosition) {
            PAGE_MORE_SETTINGS -> {
                pager.markTemporaryVisible(PAGE_SETTINGS, takeFocus = false)
                pager.markTemporaryVisible(PAGE_MORE_SETTINGS, takeFocus = false)
            }
            PAGE_SETTINGS -> {
                pager.markTemporaryVisible(PAGE_SETTINGS, takeFocus = false)
                pager.clearTemporaryVisible(PAGE_MORE_SETTINGS)
            }
            else -> {
                pager.clearTemporaryVisible(PAGE_SETTINGS)
                pager.clearTemporaryVisible(PAGE_MORE_SETTINGS)
            }
        }
        pager.refreshPages()
        removeBottomNav()
        onStartBottomNav()
        updateNavHighlight()
        requestNavFocus(currentPosition)
    }

    private fun isPageAvailable(page: Int): Boolean = when (page) {
        PAGE_SEARCH -> SpUtils.getSearchMode(this)

        PAGE_SETTINGS, PAGE_MORE_SETTINGS -> false
        else -> true
    }

    private fun applySearchPageAvailability() {
        pager.pageAvailability = { page -> isPageAvailable(page) }
    }
}
