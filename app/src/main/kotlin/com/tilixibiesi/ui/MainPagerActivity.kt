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
import com.tilixibiesi.util.DpadHorizontal
import com.tilixibiesi.util.DpadNavigation
import com.tilixibiesi.util.HorizontalAction
import com.tilixibiesi.util.NavZone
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
import android.widget.SeekBar
import android.widget.TextView

import kotlin.math.roundToInt

/** 应用主界面：横向翻页容器，持有六个 [BasePage]（歌单/歌曲/搜索/我的/设置/更多设置）。
 *
 * 本 Activity 只负责框架：创建页面并通过 [PageHost] 转交切页/权限/startActivityForResult；
 * 维护 [backgroundLayer] 与悬浮播放条等跨页视图；处理 VideoPlayer 全屏时的返回键拦截。
 * 业务代码在 `ui/page/`；外部跳页用 [EXTRA_TARGET_PAGE] 传下标（见 [PAGE_PLAYLIST] 等）。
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

        /** 底部导航栏玻璃外观：不启用 adaptiveContent（高亮色由 [updateNavHighlight] 维护）；
         * 关闭玻璃时用 0xCC000000 纯色底，与播放条/卡片不同。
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

        // 冷启动时 ADB 的 storage_root extra 须在建页前处理，否则页面懒创建会丢失；
        // 此时 pages/backgroundLayer 尚未初始化，不能提前 return/recreate。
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
                        if (position == currentPosition) {
                            notifyPageShown(position)
                            requestNavFocus(
                                position,
                                preferPage = SpUtils.getDpadNavPriority(this@MainPagerActivity)
                            )
                        }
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
            // 采样源保持 contentLayer，使播放条透出页面内容；PlaybackBar.configureGlass 负责配置。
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
        // 设置页/更多设置页不在底部导航里，跳到它们前须先标临时可见，否则 setCurrentPage 直接返回。
        if (safeTarget == PAGE_SETTINGS || safeTarget == PAGE_MORE_SETTINGS) {
            pager.markTemporaryVisible(PAGE_SETTINGS, takeFocus = false)
        }
        if (safeTarget == PAGE_MORE_SETTINGS) {
            pager.markTemporaryVisible(PAGE_MORE_SETTINGS, takeFocus = false)
        }
        pager.setCurrentPage(safeTarget, false)
        if (TvCompat.isTv(this)) {
            // TV 遥控器靠焦点树导航，启动时把焦点落到导航项。
            requestNavFocus(safeTarget, preferPage = SpUtils.getDpadNavPriority(this))
        }

        AppPermissionsBridge.request(this)

        primeBackAnimation()
    }

    /** 预测性返回预热，只在 onCreate 调一次：系统需先发生一次 Activity 切换才派发返回进度帧，
     * 否则冷启动后所有页面的返回预览失效（见 [BackGesturePrimerActivity]）。
     * 该 Primer 以 60Hz 运行，绝不能放进 onResume，以免每次回前台帧率在 60/120Hz 间抖动。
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

    /** 按页下标取并转型为具体页面；[pages] 为 [BasePage] 数组，宿主需调用各页公开方法。
     * @return 指定下标的页面，类型不匹配或越界时返回 null
     */
    private inline fun <reified T : BasePage> pageAt(index: Int): T? =
        pages.getOrNull(index) as? T

    override fun onStart() {
        super.onStart()
        started = true
        pages.getOrNull(currentPosition)?.let { page ->
            if (page.created) notifyPageShown(currentPosition)
        }
        // 开启“左右键优先聚焦浮层”后，键盘方向键在非 TV 设备上也需要初始焦点，否则 D-pad 事件进不来。
        if (currentFocus == null && SpUtils.getDpadNavPriority(this)) {
            requestNavFocus(currentPosition, preferPage = true)
        }
    }

    /** [BaseActivity.onStart] 的底栏钩子：关闭时移除底栏并回退各 child 的底部 padding；
     * 开启时复用已有底栏并刷新玻璃，没有才新建。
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
            // 采样源为整个 content（含页面内容），才能透出列表/卡片的滚动效果。
            backdropSource = content
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                navHeightPx
            )
        }
        applyBottomNavGlass(navBar)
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

    /** 移除已有底栏并回退之前给各 child 加上的底部 padding。 */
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

    /** 按设置与设备能力配置底栏玻璃；不启用 [LiquidGlassLayout.adaptiveContent]，
     * 高亮色由 [updateNavHighlight] 按选中状态与背景明暗维护。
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

    /** 重新配置已有底栏的玻璃外观并强制重采背景。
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
        // 开启“左右键优先聚焦浮层”后，导航栏作为浮层区域必须可聚焦（非 TV 键盘导航也适用）。
        val focusable = tvMode || SpUtils.getDpadNavPriority(this)
        val item = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.TRANSPARENT)
            tag = page
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.MATCH_PARENT, 1f
            )
            isFocusable = focusable
            isClickable = true
            if (focusable) TvCompat.applyFocusHighlight(this)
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

    /** TV 模式把焦点落到当前页首个可操作控件：底栏存在时优先聚焦对应导航项，
     * 底栏关闭时退回页面自身首个控件，避免 D-pad 卡在 ScrollView。
     */
    private fun requestNavFocus(page: Int, preferPage: Boolean = false) {
        val dpadPriority = SpUtils.getDpadNavPriority(this)
        if (!TvCompat.isTv(this) && !dpadPriority && !preferPage) return
        updateNavHighlight()
        if (preferPage) {
            focusPageInitial(page, currentFocus, force = true)
            return
        }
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
                if (target != null) TvCompat.requestFocusCompat(target)
                else focusPageInitial(page, currentFocus, force = dpadPriority)
            }
        } else {
            focusPageInitial(page, currentFocus, force = dpadPriority)
        }
    }

    private fun focusPageInitial(page: Int, fallback: View?, force: Boolean = false) {
        val pageInstance = pages.getOrNull(page) ?: return
        // 页面懒创建，未创建时 pageView/控件字段仍是 null 或未初始化，不能在此时求值。
        if (!pageInstance.created) return
        TvCompat.focusInitial(
            pageInstance.pageView,
            pageInstance.initialFocusView(),
            fallback,
            force = force || SpUtils.getDpadNavPriority(this)
        )
    }

    private fun dpToPx(dp: Int): Int =
        (dp * resources.displayMetrics.density).roundToInt()

    private fun notifyPageShown(position: Int) {
        val page = pages.getOrNull(position) ?: return
        if (!page.created) return
        page.onPageShow()
        updateNavHighlight()
        // 切页时由本处驱动当前页 onResume/其它页 onPause；Activity.onResume 不重复调用，避免 IO 跑两遍。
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
        // 设置页/更多设置页互切时保留设置页（更多设置页的返回目标），离开这两页才清理。
        if (position != PAGE_SETTINGS && position != PAGE_MORE_SETTINGS) {
            pager.requestClearTemporaryVisible(PAGE_SETTINGS)
        }
        if (position != PAGE_MORE_SETTINGS) {
            pager.requestClearTemporaryVisible(PAGE_MORE_SETTINGS)
        }
        requestNavFocus(position, preferPage = SpUtils.getDpadNavPriority(this))
    }

    fun updateNavHighlight() {
        val content = findViewById<ViewGroup>(android.R.id.content) ?: return
        val nav = content.findViewWithTag<View>(TAG_BOTTOM_NAV) as? ViewGroup
            ?: return
        val glass = nav as? LiquidGlassLayout
        // 未采样前按暗底兜底；本方法不能调 refreshContentTint，否则经 onBackdropLumaChanged 递归。
        val dark = glass?.let { if (it.hasSampledBackdrop) it.isBackdropDark else true } ?: true
        val highlight = Color.parseColor("#00A0FF")
        val idleColor = if (dark) Color.WHITE else 0xFF16181D.toInt()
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
        // 背景变化需通知所有玻璃重采；播放条由 refreshBackground 单独刷新，此处不重复。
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
        // 当前页 onResume 由 onStart 的 notifyPageShown 驱动（onStart 先于 onResume），此处不重复调用。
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

        // 更多设置页 → 设置页 → 我的页 → 歌曲页；返回预览朝对应目标滑。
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

    /** 处理 ADB 传入的 `storage_root` extra。
     * @return 是否切换成功；未携带、与当前根相同或迁移失败均返回 false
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
        val dpadPriority = SpUtils.getDpadNavPriority(this)
        if (handleDpadNavigation(keyCode, event, dpadPriority)) return true
        val handled = super.onKeyDown(keyCode, event)
        // 悬浮播放条与当前页不在同一 ViewGroup，上下键走出播放条后把焦点带回当前页。
        if (!handled && (TvCompat.isTv(this) || dpadPriority) &&
            (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
        ) {
            val focus = currentFocus ?: return handled
            val pageInstance = pages.getOrNull(currentPosition)
            val pageRoot = pageInstance?.pageView ?: return handled
            val nav = bottomNavView()
            // 只处理浮层（播放条/底栏）与页面分离的情况；正在播放全屏页、弹窗等其他覆盖层不抢焦点。
            val inOverlay = TvCompat.isAncestorOf(floatingPlayerBar, focus) ||
                (nav != null && TvCompat.isAncestorOf(nav, focus))
            if (inOverlay && !TvCompat.isAncestorOf(pageRoot, focus)) {
                TvCompat.focusInitial(pageRoot, pageInstance.initialFocusView(), force = dpadPriority)
            }
        }
        return handled
    }

    /**
     * 开启“左右键优先聚焦浮层”后，方向键要在焦点视图消费之前由宿主统一接管：
     * ListView / TextView 等会先吃掉 DPAD_DOWN/UP（滚动列表/移动光标），导致 Activity.onKeyDown 收不到，
     * 页面与浮层之间的上下链就无法触发。这里只拦截需要由宿主处理的按键，其余照常下发。
     * 输入框（EditText）与可横向滚动/SeekBar 上的左右键继续交给控件，保证编辑与调进度不受影响。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && SpUtils.getDpadNavPriority(this)) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (handleDpadNavigation(event.keyCode, event, dpadPriority = true)) return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * D-pad 方向键导航：
     * - 设置关闭：仅 TV 上左右键按最近可用页切页（沿用输入框/横向滚动例外），设置页子页面链由 [DpadNavigation.pageTarget] 处理。
     * - 设置开启：任意设备左右键优先进入浮层区域并在区域内移动，区域边界再切页；上下键在页面与浮层区域间移动。
     * - 焦点位于正在播放全屏页（decorView 覆盖层）或视频全屏播放器时直接放行，不抢焦点不切页。
     * @return true 表示已消费按键；false 交回系统/父类做页内焦点移动
     */
    private fun handleDpadNavigation(keyCode: Int, event: KeyEvent, dpadPriority: Boolean): Boolean {
        val horizontal = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val vertical = keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
        if (!horizontal && !vertical) return false
        if (isFinishing || isDestroyed) return false
        // 视频全屏时左右/上下键归播放器自身，不切页也不抢焦点。
        if (pageAt<SearchPage>(PAGE_SEARCH)?.isVideoFullscreenActive == true) return false
        // 「正在播放」全屏页挂在 decorView 上盖住后台页面，期间不抢焦点/不切页。
        if (pageAt<SongsPage>(PAGE_SONGS)?.isNowPlayingVisible() == true) return false
        val dir = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> DpadHorizontal.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> DpadHorizontal.RIGHT
            else -> null
        }
        syncBottomNavFocusability()
        if (!dpadPriority) {
            // 设置关闭：TV 遥控器左右键切页；焦点在输入框/进度条/横向列表时交给页内处理。
            if (dir != null && event.repeatCount == 0 && TvCompat.isTv(this) &&
                !TvCompat.shouldIgnoreHorizontalDpad(currentFocus)
            ) {
                val target = DpadNavigation.pageTarget(currentPosition, dir) { isPageAvailable(it) }
                if (target != null) {
                    setPage(target, true)
                    return true
                }
            }
            return false
        }
        val focus = currentFocus
        if (pages.getOrNull(currentPosition)?.created != true) return false
        val nav = bottomNavView()
        if (focus == null) {
            // 当前无焦点（如触摸后清焦点）：落在浮层/页面上的按键不出错，下一页切页时由 requestNavFocus 恢复焦点。
            if (dir != null && event.repeatCount == 0) {
                val target = DpadNavigation.pageTarget(currentPosition, dir) { isPageAvailable(it) }
                if (target != null) {
                    setPage(target, true)
                    return true
                }
            }
            return false
        }
        val zone = currentFocusZone(focus, nav) ?: return false
        if (dir != null) {
            if (TvCompat.shouldIgnoreHorizontalDpad(focus)) return false
            return handleHorizontalDpad(zone, dir, event, nav, focus)
        }
        // 输入框上的上下键留给光标/输入法，不触发区域导航。
        if (TvCompat.isTextInputFocused(focus)) return false
        // 页面内连按上/下键属页内移动/滚动，交给系统；浮层内连按仍可沿区域链移动。
        if (zone == NavZone.PAGE && event.repeatCount > 0) return false
        return handleVerticalDpad(zone, keyCode == KeyEvent.KEYCODE_DPAD_DOWN, nav, focus)
    }

    private fun bottomNavView(): ViewGroup? =
        findViewById<ViewGroup>(android.R.id.content)
            ?.findViewWithTag<View>(TAG_BOTTOM_NAV) as? ViewGroup

    /** 当前焦点所在的 D-pad 区域；焦点不在页面/播放栏/导航栏（如正在播放全屏页、弹窗）时返回 null。 */
    private fun currentFocusZone(focus: View, nav: ViewGroup?): NavZone? {
        val page = pages.getOrNull(currentPosition) ?: return null
        val pageRoot = page.pageView
        if (pageRoot != null && TvCompat.isAncestorOf(pageRoot, focus)) {
            // 搜索按钮只在“当前页是歌曲页且按钮可见可聚焦”时才算独立浮层区域；其他页即使页面树里有隐藏按钮也按 PAGE 处理。
            if (currentPosition == PAGE_SONGS && searchZoneAvailable()) {
                val search = pageAt<SongsPage>(PAGE_SONGS)?.searchFloatViewOrNull()
                if (search != null && TvCompat.isAncestorOf(search, focus)) return NavZone.SEARCH_BUTTON
            }
            return NavZone.PAGE
        }
        if (TvCompat.isAncestorOf(floatingPlayerBar, focus)) return NavZone.PLAYER_BAR
        if (nav != null && TvCompat.isAncestorOf(nav, focus)) return NavZone.BOTTOM_NAV
        return null
    }

    private fun searchZoneAvailable(): Boolean {
        if (currentPosition != PAGE_SONGS) return false
        val songs = pageAt<SongsPage>(PAGE_SONGS) ?: return false
        if (!songs.created) return false
        return songs.isSearchFloatFocusable()
    }

    private fun playerBarZoneControls(): List<View> {
        if (floatingPlayerBar.visibility != View.VISIBLE) return emptyList()
        // 根节点不能当“可聚焦子控件”，也不能在进入递归前被 skip 掉，否则整条播放栏会返回空列表。
        // 左右键只在按钮行间移动；进度条由上下键进出（见 [playerBarSeekBar]），标题/封面不参与区域焦点序列。
        return TvCompat.collectFocusableControls(floatingPlayerBar) {
            it is SeekBar ||
                it.id == R.id.tv_current_music || it.id == R.id.iv_control_cover
        }
    }

    /** 播放栏进度条：可见且启用时才可作为上下键目标；不可用时按键回落到按钮/页面。 */
    private fun playerBarSeekBar(): SeekBar? {
        if (floatingPlayerBar.visibility != View.VISIBLE) return null
        val bar = floatingPlayerBar as? ViewGroup ?: return null
        val sb = bar.findViewById<SeekBar>(R.id.seekbar_progress) ?: return null
        if (sb.visibility != View.VISIBLE || !sb.isEnabled || !sb.isFocusable) return null
        return sb
    }

    private fun navZoneControls(nav: ViewGroup?): List<View> {
        if (nav == null || nav.visibility != View.VISIBLE) return emptyList()
        return TvCompat.collectFocusableControls(nav)
    }

    private fun zoneControls(zone: NavZone, nav: ViewGroup?): List<View> = when (zone) {
        NavZone.SEARCH_BUTTON -> if (searchZoneAvailable()) {
            listOfNotNull(pageAt<SongsPage>(PAGE_SONGS)?.searchFloatViewOrNull())
        } else {
            emptyList()
        }
        NavZone.PLAYER_BAR -> playerBarZoneControls()
        NavZone.BOTTOM_NAV -> navZoneControls(nav)
        NavZone.PAGE -> emptyList()
    }

    /** 把焦点落到指定区域的入口控件：播放栏固定优先播放/暂停键（不停在 SeekBar），其余区域按进入方向取首/末项。 */
    private fun focusZoneEntry(zone: NavZone, edgeFirst: Boolean, nav: ViewGroup?): Boolean {
        val controls = zoneControls(zone, nav)
        if (controls.isEmpty()) return false
        val preferred =
            if (zone == NavZone.PLAYER_BAR) controls.firstOrNull { it.id == R.id.btn_play_pause } else null
        val target = preferred ?: if (edgeFirst) controls.first() else controls.last()
        return TvCompat.requestFocusCompat(target)
    }

    private fun handleHorizontalDpad(
        zone: NavZone,
        dir: DpadHorizontal,
        event: KeyEvent,
        nav: ViewGroup?,
        focus: View
    ): Boolean {
        val searchOk = searchZoneAvailable()
        val playerOk = playerBarZoneControls().isNotEmpty()
        val navOk = navZoneControls(nav).isNotEmpty()
        if (zone == NavZone.PAGE) {
            // 页面内：优先进入浮层区域；没有可用浮层才走普通切页。
            val region = DpadNavigation.primaryRegion(searchOk, playerOk, navOk)
            if (region != null) {
                if (focusZoneEntry(region, edgeFirst = dir == DpadHorizontal.RIGHT, nav = nav)) return true
            }
            if (event.repeatCount > 0) return true
            val target = DpadNavigation.pageTarget(currentPosition, dir) { isPageAvailable(it) }
            if (target != null) {
                setPage(target, true)
                return true
            }
            return false
        }
        val controls = zoneControls(zone, nav)
        if (controls.isEmpty()) return false
        val index = controls.indexOf(focus)
        if (index < 0) {
            return focusZoneEntry(zone, edgeFirst = dir == DpadHorizontal.RIGHT, nav = nav)
        }
        val canChangePage = DpadNavigation.pageTarget(currentPosition, dir) { isPageAvailable(it) } != null
        return when (
            DpadNavigation.horizontalInZone(
                atStart = index == 0,
                atEnd = index == controls.lastIndex,
                direction = dir,
                canChangePage = canChangePage
            )
        ) {
            HorizontalAction.MOVE_IN_ZONE -> {
                val next = if (dir == DpadHorizontal.LEFT) index - 1 else index + 1
                TvCompat.requestFocusCompat(controls[next])
                true
            }
            HorizontalAction.CHANGE_PAGE -> if (event.repeatCount == 0) switchPageByDpad(dir) else true
            HorizontalAction.NONE -> true
        }
    }

    private fun handleVerticalDpad(zone: NavZone, down: Boolean, nav: ViewGroup?, focus: View): Boolean {
        // 播放栏内上下键：按钮行按上进入进度条；进度条按下回按钮行（优先播放/暂停），按上回主页面。
        if (zone == NavZone.PLAYER_BAR) {
            if (focus is SeekBar) {
                if (down) return focusZoneEntry(NavZone.PLAYER_BAR, edgeFirst = true, nav = nav)
                focusCurrentPageInitial()
                return true
            }
            val sb = playerBarSeekBar()
            if (!down && sb != null) return TvCompat.requestFocusCompat(sb)
        }
        val target = DpadNavigation.verticalTarget(
            current = zone,
            down = down,
            searchAvailable = searchZoneAvailable(),
            playerBarAvailable = playerBarZoneControls().isNotEmpty(),
            bottomNavAvailable = navZoneControls(nav).isNotEmpty()
        )
        if (target == null) {
            // 页面内向上/无可用浮层时交回系统做页内焦点移动；浮层内无可去区域则消费按键保持焦点。
            return zone != NavZone.PAGE
        }
        if (zone == NavZone.PAGE && down) {
            // 页面内下键：优先在页面自身控件间移动/滚动；只有页内没有更多下方焦点（列表到底/已是末项）才进入浮层链。
            if (focus is android.widget.AbsListView) {
                // 列表自身按选中项逐行下移；仍在非末项时交给列表处理，滚到底/末项才离开到浮层。
                val count = focus.adapter?.count ?: 0
                if (focus.selectedItemPosition < count - 1) return false
            } else if (focus.canScrollVertically(1)) {
                var scroller: View? = focus.parent as? View
                while (scroller != null) {
                    if (scroller.canScrollVertically(1)) return false
                    scroller = scroller.parent as? View
                }
            }
            val pageRoot = pages.getOrNull(currentPosition)?.pageView
            val search = pageAt<SongsPage>(PAGE_SONGS)?.searchFloatViewOrNull()
            val next = focus.focusSearch(View.FOCUS_DOWN)
            val nextInPage = next != null && next !== focus &&
                pageRoot != null && TvCompat.isAncestorOf(pageRoot, next)
            val nextIsSearch = next != null && next === search
            if (nextInPage && !nextIsSearch) return false
        }
        if (target == NavZone.PAGE) {
            focusCurrentPageInitial()
            return true
        }
        val entered = focusZoneEntry(target, edgeFirst = true, nav = nav)
        return entered || zone != NavZone.PAGE
    }

    /** 左右键切到最近可用页；无可用目标页时消费按键并保持原焦点。 */
    private fun switchPageByDpad(dir: DpadHorizontal): Boolean {
        val target = DpadNavigation.pageTarget(currentPosition, dir) { isPageAvailable(it) } ?: return true
        setPage(target, true)
        return true
    }

    private fun focusCurrentPageInitial() {
        val pageInstance = pages.getOrNull(currentPosition) ?: return
        if (!pageInstance.created) return
        val root = pageInstance.pageView ?: return
        val search = pageAt<SongsPage>(PAGE_SONGS)?.searchFloatViewOrNull()
        // 从浮层回到页面时不能落到搜索按钮（它属于浮层区，会卡在上键循环里）。
        val preferred = pageInstance.initialFocusView()
            ?.takeIf { it !== search && TvCompat.isAncestorOf(root, it) && TvCompat.canTakeFocus(it) }
        val target = preferred
            ?: TvCompat.collectFocusableControls(root) { it === search }.firstOrNull()
        if (target != null) TvCompat.requestFocusCompat(target)
    }

    /** 底栏项的可聚焦性随手 "左右键优先聚焦浮层" 开关变化；设置页切换后无需重建底栏也能生效。 */
    private fun syncBottomNavFocusability() {
        val nav = bottomNavView() ?: return
        val focusable = TvCompat.isTv(this) || SpUtils.getDpadNavPriority(this)
        for (i in 0 until nav.childCount) {
            val item = nav.getChildAt(i)
            if (item.isFocusable == focusable) continue
            if (!focusable && item === currentFocus) {
                // 底栏项即将变为不可聚焦：先把焦点移回当前页，避免焦点丢失。
                focusCurrentPageInitial()
            }
            item.isFocusable = focusable
            if (focusable) TvCompat.applyFocusHighlight(item)
        }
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

        // 设置页链不参与常规翻页，须保持当前页在可见顺序里，否则 refreshPages 会踢走它。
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
        requestNavFocus(currentPosition, preferPage = SpUtils.getDpadNavPriority(this))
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
