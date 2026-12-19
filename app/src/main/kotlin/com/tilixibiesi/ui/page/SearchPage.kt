package com.tilixibiesi.ui.page

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliAuthApi
import com.tilixibiesi.bili.BiliDownloadManager
import com.tilixibiesi.bili.BiliGuestCookie
import com.tilixibiesi.bili.BiliHistoryHelper
import com.tilixibiesi.bili.BiliLoginHelper
import com.tilixibiesi.bili.BiliRateLimit
import com.tilixibiesi.bili.BiliSearchHelper
import com.tilixibiesi.bili.BiliSubtitleHelper
import com.tilixibiesi.bili.BiliSubtitleTrack
import com.tilixibiesi.bili.BiliVideoGridAdapter
import com.tilixibiesi.bili.BiliVideoPlayer
import com.tilixibiesi.data.BiliCookieStore
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SearchHistoryStore
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.BiliVideo
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.ui.BaseActivity
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.ui.adapter.MusicAdapter
import com.tilixibiesi.ui.widget.DanmakuView
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.PlaylistDialogHelper
import com.tilixibiesi.util.PredictiveBack
import com.tilixibiesi.util.ToastUtils
import com.tilixibiesi.util.WindowUtils

import android.app.AlertDialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 主页面 3「搜索」：搜索歌曲、搜索 B 站视频、全屏播放、下载。
 *
 * 两套结果共用一个输入框，由设置项 `search_mode` 决定展示哪一种。
 * 搜索结果是分页的（[currentPage] / [hasMorePage]），滚动到底部自动加载下一页；
 * 命中的标题会过一遍 [DataFileUtils.loadBlockedWords] 做屏蔽词过滤。
 *
 * 页面里有一块"全屏视频层"，它叠在整个主界面之上而不是新建 Activity——
 * 这样切到后台再回来时播放器不用重建。全屏状态会影响 [HorizontalPager] 的手势
 * （见 [isVideoFullscreenActive] 与 MainPagerActivity 的 dragGuard）。
 */
class SearchPage(base: Context) : BasePage(base) {

    @Suppress("unused")
    companion object {
        const val TAG = "SearchActivity"

        private const val HISTORY_ROW_HEIGHT_DP = 46
        private const val HISTORY_MAX_VISIBLE_ROWS = 5
    }

    private lateinit var etSearch: EditText
    private lateinit var lvSearchResult: ListView
    private lateinit var gvBiliResult: GridView
    private lateinit var musicAdapter: MusicAdapter
    private lateinit var biliVideoAdapter: BiliVideoGridAdapter
    private lateinit var allMusicList: MutableList<MusicBean>
    private lateinit var searchResultList: MutableList<MusicBean>
    private var isBiliMode = false
    private lateinit var btnBiliToggle: Button
    private val handler = Handler(Looper.getMainLooper())
    private val biliSearchRequestId = AtomicInteger(0)
    private var currentKeyword = ""
    private var submittedKeyword = ""
    private var currentPage = 1
    private var hasMorePage = false
    private var isLoadingMore = false
    private var lastSourceSize = -1

    /**
     * 搜索源加载的请求号。
     *
     * [refreshSearchSource] 的读盘任务跑在 [AppExecutors.io] 上，那个池用
     * `SynchronousQueue` 立即扩容到 `MAX_THREADS`，**提交顺序不等于完成顺序**。
     * 而 `onCreate` / `onPageShow` / `onResume` 三处都会提交读盘任务，落地时又无条件
     * 覆盖 `allMusicList`：先提交的旧快照后落地，就会把新数据刷回旧内容
     * （改造前是同步赋值、严格有序，所以这是异步化引入的回归）。
     *
     * 落地前比对请求号即可丢弃迟到的旧结果，与 [biliSearchRequestId] 同一套模式。
     */
    private val sourceRequestId = AtomicInteger(0)
    private lateinit var progressBar: ProgressBar
    private lateinit var tvSearchingHint: TextView
    private var historyOverlay: FrameLayout? = null
    private var historyGlass: LiquidGlassLayout? = null
    private var lvSearchHistory: ListView? = null
    private var searchHistoryAdapter: ArrayAdapter<String>? = null

    private lateinit var videoPlayer: BiliVideoPlayer
    private lateinit var danmakuView: DanmakuView
    private var btnDanmaku: ImageButton? = null
    private val biliVideoList = mutableListOf<BiliVideo>()
    private var currentVideoIndex = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        setContentView(R.layout.activity_search)

        // 屏蔽词与搜索历史都要读 /sdcard 上的 JSON，预热到内存，
        // 别让第一次过滤/弹历史时在 UI 线程读盘。
        AppExecutors.io.execute {
            blockedWords()
            SearchHistoryStore.load()
        }

        // buildSourceList 会读 music.txt 并解析整份 JSON；先在后台建好再回主线程。
        allMusicList = mutableListOf()

        searchResultList = mutableListOf()

        initView()
        initBiliToggle()
        initPageButtons()
        initFullscreenVideo()
        applySettings()

        // SongsPage.musicList 只在主线程被增删改，进后台前先在这里复制一份快照，
        // 否则后台线程会与主线程的 add/clear 并发，读到半更新的列表甚至 CME。
        // 与 refreshSearchSource 共用 sourceRequestId：谁后发起谁生效。
        val snapshot = SongsPage.musicList.toList()
        val requestId = sourceRequestId.incrementAndGet()
        AppExecutors.io.execute {
            val source = buildSourceList(snapshot)
            runOnUiThread {
                if (pageView == null) return@runOnUiThread
                if (requestId != sourceRequestId.get()) return@runOnUiThread
                allMusicList = source.toMutableList()
                if (allMusicList.isEmpty()) {
                    Toast.makeText(this, R.string.music_list_empty, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun buildSourceList(snapshot: List<MusicBean>): List<MusicBean> {
        val source = snapshot.takeIf { it.isNotEmpty() }
            ?: DataFileUtils.loadMusicList()
        val visible = source.toMutableList()
        DataFileUtils.removeInvisible(visible)
        return visible
    }

    override fun onPause() {
        dismissSearchHistory()
        if (::biliVideoAdapter.isInitialized) biliVideoAdapter.releaseCovers()
        if (!::videoPlayer.isInitialized) return
        videoPlayer.onHostPause()
        val layoutFullscreen = findViewById<FrameLayout>(R.id.layout_fullscreen_video) ?: return
        if (layoutFullscreen.visibility == View.VISIBLE) {
            videoPlayer.saveCurrentProgressNow()
        }
    }

    override fun onPageShow() {
        refreshSearchSource()
        // 切回页面时背景可能已经变了（例如列表/封面更新），通知所有玻璃重采。
        LiquidGlassLayout.notifyContentChanged()
    }

    override fun onPageHide() {
        dismissSearchHistory()
        if (::biliVideoAdapter.isInitialized) biliVideoAdapter.releaseCovers()
    }

    private fun refreshSearchSource() {
        val sourceSize = SongsPage.musicList.size
        if (sourceSize == lastSourceSize && ::allMusicList.isInitialized && sourceSize != 0) return
        // 去重判据按"已提交"记账：一次切页触发的 onPageShow/onResume 可能连着进来，
        // 先写 lastSourceSize 才能保证同一个 size 只提交一份读盘任务。
        lastSourceSize = sourceSize

        // 快照必须在主线程取：SongsPage.musicList 只由主线程增删改，
        // 直接把引用丢进后台会与其并发，读到半更新的列表。
        val snapshot = SongsPage.musicList.toList()
        val requestId = sourceRequestId.incrementAndGet()

        // buildSourceList 会 readText 整份 music.txt 再 JSONArray 解析，
        // 绝不放在主线程；建好后回主线程替换列表并补做一次过滤。
        AppExecutors.io.execute {
            val source = buildSourceList(snapshot)
            runOnUiThread {
                if (pageView == null) return@runOnUiThread
                // 已经有更新的请求在路上：本次结果已过期，丢弃。
                if (requestId != sourceRequestId.get()) return@runOnUiThread
                allMusicList = source.toMutableList()

                val kw = submittedKeyword
                if (::etSearch.isInitialized && kw.isNotEmpty()) {
                    if (!isBiliMode) filterMusic(kw)
                }
            }
        }
    }

    override fun onResume() {
        refreshSearchSource()
        updateBiliButtonState()
        updateListVisibility()
        applySettings()
        if (!::videoPlayer.isInitialized) return
        videoPlayer.onHostResume()
        val layoutFullscreen = findViewById<FrameLayout>(R.id.layout_fullscreen_video) ?: return
        if (layoutFullscreen.visibility == View.VISIBLE && !videoPlayer.isPlaying()) {
            if (biliVideoList.isNotEmpty() && currentVideoIndex in biliVideoList.indices) {
                videoPlayer.play(biliVideoList[currentVideoIndex])
            }
        }
    }

    override fun onDestroy() {
        // 本页自己的 handler 与 BasePage.mainHandler 是两套队列，后台任务回主线程的
        // post 都排在它上面；销毁时一并清空，否则回调继续持有已销毁的页面。
        handler.removeCallbacksAndMessages(null)
        dismissDownloadLoading()
        runCatching { dismissSearchHistory() }
            .onFailure { AppLog.d("SearchPage", "销毁时关闭搜索历史失败: ${it.message}") }
        runCatching { BiliVideoPlayer.stopCurrentVideo() }
            .onFailure { AppLog.d("SearchPage", "销毁时停止视频失败: ${it.message}") }
        if (::biliVideoAdapter.isInitialized) {
            runCatching { biliVideoAdapter.shutdown() }
                .onFailure { AppLog.d("SearchPage", "销毁时释放视频适配器失败: ${it.message}") }
        }
        super.onDestroy()
    }

    private fun registerVideoPredictiveBack() {
        PredictiveBack.register(
            activity,
            PredictiveBack.TAG_FULLSCREEN_VIDEO,
            onInvoke = { if (::videoPlayer.isInitialized) closeFullscreenVideo() },
            onProgress = { progress ->
                if (!::videoPlayer.isInitialized) return@register
                findViewById<View>(R.id.layout_fullscreen_video)?.apply {
                    val scale = 1f - 0.12f * progress
                    scaleX = scale
                    scaleY = scale
                    alpha = 1f - 0.35f * progress
                }
            },
            onCancel = {
                findViewById<View>(R.id.layout_fullscreen_video)?.apply {
                    animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(180).start()
                }
            }
        )
    }

    private fun closeFullscreenVideo() {
        findViewById<View>(R.id.layout_fullscreen_video)?.apply {
            scaleX = 1f
            scaleY = 1f
            alpha = 1f
        }
        videoPlayer.close()
        currentVideoIndex = -1
    }

    override fun onBackPressed(): Boolean {
        if (historyOverlay?.visibility == View.VISIBLE) {
            dismissSearchHistory()
            return true
        }
        if (findViewById<FrameLayout>(R.id.layout_fullscreen_video)?.visibility == View.VISIBLE &&
            ::videoPlayer.isInitialized
        ) {
            closeFullscreenVideo()
            return true
        }
        return false
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        if (!::videoPlayer.isInitialized) return
        videoPlayer.onConfigurationChanged(newConfig)
    }

    val isVideoFullscreenActive: Boolean
        get() = ::videoPlayer.isInitialized && videoPlayer.isFullscreenActive

    private fun setFullScreen() {
        WindowUtils.setFullScreen(activity)
    }

    private fun restoreSystemUI() {
        WindowUtils.restoreSystemUI(activity)
    }

    private fun deliverPlayRequest(position: Int, list: List<MusicBean>) {
        SongsPage.pendingPlay = position to ArrayList(list)
        gotoPage(MainPagerActivity.PAGE_SONGS, true)
    }

    private fun initView() {
        etSearch = findViewById(R.id.et_search)!!
        lvSearchResult = findViewById(R.id.lv_search_result)!!
        gvBiliResult = findViewById(R.id.gv_bili_result)!!
        progressBar = findViewById(R.id.progress_bar)!!
        tvSearchingHint = findViewById(R.id.tv_searching_hint)!!
        val btnSort = findViewById<Button>(R.id.btn_sort)
        btnSort?.visibility = View.GONE

        initSearchHistory()

        val btnClearSearch = findViewById<ImageButton>(R.id.btn_clear_search)
        btnClearSearch?.apply {
            visibility = View.GONE
            setOnClickListener { etSearch.text.clear() }
        }

        musicAdapter = MusicAdapter(this, searchResultList)
        lvSearchResult.adapter = musicAdapter

        biliVideoAdapter = BiliVideoGridAdapter(this)
        gvBiliResult.adapter = biliVideoAdapter

        gvBiliResult.setOnItemClickListener { _, _, position, _ ->
            if (position < biliVideoList.size && ::videoPlayer.isInitialized) {
                currentVideoIndex = position
                videoPlayer.play(biliVideoList[position])
            }
        }
        gvBiliResult.setOnItemLongClickListener { _, _, position, _ ->
            if (position < biliVideoList.size) {
                showDownloadQualityDialog(biliVideoList[position])
                true
            } else false
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                dismissSearchHistory()
                btnClearSearch?.visibility = if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
                if (s.isNullOrEmpty()) clearSearchResults()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        @Suppress("ClickableViewAccessibility")
        etSearch.setOnTouchListener { _, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                if (historyOverlay?.visibility == View.VISIBLE) dismissSearchHistory()
                else showSearchHistory()
            }
            false
        }

        etSearch.setOnEditorActionListener { _, actionId, event ->
            val isImeConfirm = actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE
            val isEnterKey = event != null &&
                event.keyCode == KeyEvent.KEYCODE_ENTER &&
                event.action == KeyEvent.ACTION_DOWN
            if (isImeConfirm || isEnterKey) {
                performSearch()
                true
            } else false
        }

        lvSearchResult.onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
            if (position < 0 || position >= searchResultList.size) return@OnItemClickListener
            val bean = searchResultList[position]
            if (bean.isBilibili) playBiliAudio(bean)
            else {
                val pos = allMusicList.indexOfFirst { it === bean }
                if (pos == -1) return@OnItemClickListener
                deliverPlayRequest(pos, allMusicList)
            }
        }
        musicAdapter.onAddToPlaylistClickListener = object : MusicAdapter.OnAddToPlaylistClickListener {
            override fun onAddToPlaylistClick(position: Int, musicBean: MusicBean) {
                PlaylistDialogHelper.showAddToPlaylistDialog(this@SearchPage, musicBean)
            }
        }
    }

    /**
     * 装配搜索结果页里的全屏视频层。
     *
     * 这个层叠在主界面之上，包含 TextureView、标题、进度条、控制按钮和弹幕层。
     * 真正的播放逻辑在 [BiliVideoPlayer] 里，这里只做"控件 → 播放器"的接线，
     * 以及全屏状态下的沉浸式系统栏切换（通过 [BiliVideoPlayer.Callback] 回传）。
     */
    private fun initFullscreenVideo() {
        val layout = findViewById<FrameLayout>(R.id.layout_fullscreen_video)!!
        val vv = findViewById<TextureView>(R.id.vv_fullscreen)!!

        val titleTv = findViewById<TextView>(R.id.tv_video_title)!!
        val playPauseBtn = findViewById<ImageButton>(R.id.btn_video_play_pause)!!
        val seekBar = findViewById<SeekBar>(R.id.sb_video_progress)!!
        val timeTv = findViewById<TextView>(R.id.tv_video_time)!!

        val btnAddToHistory = ImageButton(this).apply {
            setImageResource(R.drawable.ic_add_circle)
            background = null
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.VISIBLE
            setColorFilter(Color.parseColor("#2196F3"))
            setOnClickListener {
                if (currentVideoIndex in biliVideoList.indices) {
                    val video = biliVideoList[currentVideoIndex]
                    DialogHelper.createStyledDialog(activity,
                        AlertDialog.Builder(this@SearchPage)
                            .setTitle(R.string.add_to_target_title)
                            .setMessage(LanguageUtils.getString(this@SearchPage, R.string.add_to_target_message, video.title))
                            .setPositiveButton(R.string.add_to_playlist_title) { _, _ ->
                                PlaylistDialogHelper.showPlaylistSelector(this@SearchPage, video.toMusicBean())
                            }
                            .setNeutralButton(R.string.add_to_main_page) { _, _ ->
                                recordBiliEntry(video)
                                Toast.makeText(this@SearchPage, R.string.history_added, Toast.LENGTH_SHORT).show()
                            }
                            .setNegativeButton(R.string.btn_cancel, null)
                    )
                }
            }
        }
        danmakuView = findViewById<DanmakuView>(R.id.danmaku_view)!!

        val danmakuBtn = ImageButton(this).apply {
            setImageResource(R.drawable.ic_danmaku)
            background = null
            setBackgroundColor(Color.TRANSPARENT)
            visibility = View.VISIBLE
        }
        btnDanmaku = danmakuBtn
        val videoTopBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val btnSize = (44 * resources.displayMetrics.density).toInt()
        val barParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END
        ).apply { setMargins(0, (8 * resources.displayMetrics.density).toInt(), (8 * resources.displayMetrics.density).toInt(), 0) }
        videoTopBar.addView(btnAddToHistory, LinearLayout.LayoutParams(btnSize, btnSize).apply {
            setMargins(0, 0, (8 * resources.displayMetrics.density).toInt(), 0)
        })
        videoTopBar.addView(danmakuBtn, LinearLayout.LayoutParams(btnSize, btnSize))
        layout.addView(videoTopBar, barParams)
        updateDanmakuButton()

        val hostActivity = activity as? BaseActivity ?: return
        videoPlayer = BiliVideoPlayer(hostActivity).apply {
            callback = object : BiliVideoPlayer.Callback {
                override fun onFullscreenOpened() {
                    (activity as? MainPagerActivity)?.setVideoFullscreen(true)
                    registerVideoPredictiveBack()
                }

                override fun onFullscreenClosed() {
                    (activity as? MainPagerActivity)?.setVideoFullscreen(false)
                    PredictiveBack.unregister(activity, PredictiveBack.TAG_FULLSCREEN_VIDEO)
                }
                override fun setSystemUIForFullscreen() = setFullScreen()
                override fun restoreSystemUI() = this@SearchPage.restoreSystemUI()
                override fun setFullScreen() = this@SearchPage.setFullScreen()
                override fun onRequestSwitchNext() {
                    if (currentVideoIndex < biliVideoList.size - 1) {
                        currentVideoIndex++
                        videoPlayer.play(biliVideoList[currentVideoIndex])
                    }
                }
                override fun onRequestSwitchPrevious() {
                    if (currentVideoIndex > 0) {
                        currentVideoIndex--
                        videoPlayer.play(biliVideoList[currentVideoIndex])
                    }
                }
                override fun onDanmakuToggled(enabled: Boolean) = this@SearchPage.onDanmakuToggled(enabled)
                override fun onRequestNeighbor(direction: Int): BiliVideo? {
                    val target = currentVideoIndex + direction
                    return biliVideoList.getOrNull(target)
                }
            }
            initialize(
                layout, vv, titleTv, playPauseBtn, seekBar, timeTv,
                btnAddToHistory, danmakuView, danmakuBtn,
                findViewById(R.id.layout_switch_preview),
                findViewById(R.id.iv_switch_cover),
                findViewById(R.id.tv_switch_title),
                findViewById(R.id.tv_switch_author),
                findViewById(R.id.layout_switch_info)
            )
        }
    }

    fun onDanmakuToggled(enabled: Boolean) {
        updateDanmakuButton()
        Toast.makeText(
            this@SearchPage,
            LanguageUtils.getString(
                this@SearchPage,
                if (enabled) R.string.danmaku_toggle_on else R.string.danmaku_toggle_off
            ),
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun updateDanmakuButton() {
        val on = SpUtils.isDanmakuEnabled(this)
        btnDanmaku?.setColorFilter(
            if (on) Color.parseColor("#2196F3") else Color.WHITE
        )
    }

    private fun initBiliToggle() {
        btnBiliToggle = findViewById(R.id.btn_bili_toggle)!!
        updateBiliButtonState()
        btnBiliToggle.setOnClickListener {
            isBiliMode = !isBiliMode
            updateBiliButtonState()
            updateListVisibility()
            val kw = etSearch.text.toString().trim()
            submittedKeyword = kw
            if (kw.isNotEmpty()) filterMusic(kw)
            else clearSearchResults()
        }
    }

    private fun updateBiliButtonState() {
        btnBiliToggle.text = LanguageUtils.getString(
            this@SearchPage,
            if (isBiliMode) R.string.state_on else R.string.bili_toggle_off
        )
    }

    private fun updateListVisibility() {
        lvSearchResult.visibility = if (isBiliMode) View.GONE else View.VISIBLE
        gvBiliResult.visibility = if (isBiliMode) View.VISIBLE else View.GONE
    }

    private fun initPageButtons() {
        gvBiliResult.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {}
            override fun onScroll(view: AbsListView?, firstVisibleItem: Int, visibleItemCount: Int, totalItemCount: Int) {
                if (!isBiliMode || isLoadingMore || currentKeyword.isEmpty() || !hasMorePage) return
                if (firstVisibleItem + visibleItemCount >= totalItemCount - 1) {
                    loadPage(currentPage + 1)
                }
            }
        })
    }

    private fun performSearch() {
        dismissSearchHistory()
        val keyword = etSearch.text.toString().trim()
        submittedKeyword = keyword
        if (keyword.isNotEmpty()) SearchHistoryStore.add(keyword)
        hideSoftKeyboard()
        etSearch.clearFocus()
        filterMusic(keyword)
    }

    private fun initSearchHistory() {
        val overlay = findViewById<FrameLayout>(R.id.layout_search_history) ?: return
        val glass = findViewById<LiquidGlassLayout>(R.id.glass_search_history) ?: return
        val list = findViewById<ListView>(R.id.lv_search_history) ?: return

        glass.solidWhenDisabled = false
        glass.cornerRadiusDp = 28f
        glass.blurRadiusDp = 12f
        glass.tiltEnabled = true
        glass.pressEnabled = true

        val host = activity as? MainPagerActivity
        glass.backdropSource = host?.backgroundLayer
        glass.overlaySource = findViewById<View>(R.id.layout_search_root)
        // 初始 overlay 是 GONE，玻璃先按当前开关配好；show 时会再按开关同步一次。
        val enabled = SpUtils.getLiquidGlassCardsEnabled(this) && LiquidGlassLayout.isAvailable()
        glass.background = if (enabled) null
        else resources.getDrawable(R.drawable.card_background_semi, null)
        glass.adaptiveContent = enabled
        glass.glassEnabled = enabled
        val adapter = ArrayAdapter<String>(this, R.layout.item_search_history)
        list.adapter = adapter
        list.setOnItemClickListener { _, _, position, _ ->
            val keyword = adapter.getItem(position) ?: return@setOnItemClickListener
            dismissSearchHistory()
            etSearch.setText(keyword)
            etSearch.setSelection(keyword.length)
        }
        list.setOnItemLongClickListener { _, _, position, _ ->
            val keyword = adapter.getItem(position) ?: return@setOnItemLongClickListener false
            showDeleteHistoryDialog(keyword)
            true
        }

        @Suppress("ClickableViewAccessibility")
        overlay.setOnTouchListener { view, event ->
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                dismissSearchHistory()
                if (!isTouchInside(etSearch, event.rawX, event.rawY)) {
                    hideSoftKeyboard()
                    etSearch.clearFocus()
                }

                view.performClick()
            }
            true
        }

        historyOverlay = overlay
        historyGlass = glass
        lvSearchHistory = list
        searchHistoryAdapter = adapter
    }

    private fun showSearchHistory() {
        if (!::etSearch.isInitialized || etSearch.width <= 0) return
        val overlay = historyOverlay ?: return
        val glass = historyGlass ?: return
        val list = lvSearchHistory ?: return
        val adapter = searchHistoryAdapter ?: return
        if (overlay.visibility == View.VISIBLE) return
        val history = SearchHistoryStore.load()
        if (history.isEmpty()) return

        adapter.clear()
        adapter.addAll(history)

        val rowPx = (HISTORY_ROW_HEIGHT_DP * resources.displayMetrics.density).toInt()
        list.layoutParams = list.layoutParams.apply {
            height = rowPx * history.size.coerceAtMost(HISTORY_MAX_VISIBLE_ROWS)
        }

        val parent = overlay.parent as? View ?: return
        val origin = IntArray(2)
        parent.getLocationInWindow(origin)
        val anchor = IntArray(2)
        etSearch.getLocationInWindow(anchor)
        val left = anchor[0] - origin[0]
        overlay.setPadding(left, anchor[1] - origin[1] + etSearch.height, parent.width - left - etSearch.width, 0)

        val glassEnabled = SpUtils.getLiquidGlassCardsEnabled(this) && LiquidGlassLayout.isAvailable()
        glass.background = if (glassEnabled) null
        else resources.getDrawable(R.drawable.card_background_semi, null)
        glass.adaptiveContent = glassEnabled
        glass.glassEnabled = glassEnabled
        // 配置值可能在设置页被改过，show 时保持玻璃参数一致。
        glass.solidWhenDisabled = false
        glass.cornerRadiusDp = 28f
        glass.blurRadiusDp = 12f
        glass.tiltEnabled = true
        glass.pressEnabled = true
        overlay.visibility = View.VISIBLE
        glass.post { glass.refreshContentTint() }
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun dismissSearchHistory() {
        val overlay = historyOverlay ?: return
        if (overlay.visibility == View.GONE) return
        overlay.visibility = View.GONE
        historyGlass?.glassEnabled = false
        historyGlass?.adaptiveContent = false
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun showDeleteHistoryDialog(keyword: String) {
        DialogHelper.createStyledDialog(
            activity,
            AlertDialog.Builder(this@SearchPage, R.style.TransparentDialog)
                .setTitle(LanguageUtils.getString(this@SearchPage, R.string.delete_history_title))
                .setMessage(
                    LanguageUtils.getString(this@SearchPage, R.string.delete_history_message, keyword)
                )
                .setPositiveButton(LanguageUtils.getString(this@SearchPage, R.string.btn_ok)) { _, _ ->
                    SearchHistoryStore.remove(keyword)
                    refreshSearchHistory()
                }
                .setNegativeButton(LanguageUtils.getString(this@SearchPage, R.string.btn_cancel), null)
        )
    }

    private fun refreshSearchHistory() {
        val list = lvSearchHistory ?: return
        val adapter = searchHistoryAdapter ?: return
        val history = SearchHistoryStore.load()
        if (history.isEmpty()) {
            dismissSearchHistory()
            return
        }
        adapter.clear()
        adapter.addAll(history)
        val rowPx = (HISTORY_ROW_HEIGHT_DP * resources.displayMetrics.density).toInt()
        list.layoutParams = list.layoutParams.apply {
            height = rowPx * history.size.coerceAtMost(HISTORY_MAX_VISIBLE_ROWS)
        }
        historyGlass?.post { historyGlass?.refreshContentTint() }
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun clearSearchResults() {
        submittedKeyword = ""
        searchResultList.clear()
        biliVideoList.clear()
        refreshAdapters()
        hideSearchingHint()
        resetPagination()
    }

    private fun hideSoftKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(etSearch.windowToken, 0)
    }

    private fun isTouchInside(view: View, rawX: Float, rawY: Float): Boolean {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        return rawX >= loc[0] && rawX <= loc[0] + view.width &&
            rawY >= loc[1] && rawY <= loc[1] + view.height
    }

    private fun filterMusic(keyword: String) {
        if (keyword.isEmpty()) {
            searchResultList.clear()
            biliVideoList.clear()
            refreshAdapters()
            hideSearchingHint()
            resetPagination()
            return
        }
        if (!isBiliMode) {
            hideSearchingHint()
            resetPagination()
            searchResultList.clear()

            val normalizedKeyword = normalizeForSearch(keyword)
            if (normalizedKeyword.isEmpty()) {
                musicAdapter.notifyDataSetChanged()
                LiquidGlassLayout.notifyContentChanged()
                return
            }
            val keywordChars = normalizedKeyword.toSet()

            val scoredList = mutableListOf<Pair<MusicBean, Int>>()

            for (b in allMusicList) {
                val normalizedName = normalizeForSearch(DataFileUtils.getDisplayName(b.musicName))
                val nameChars = normalizedName.toSet()
                val score = keywordChars.count { it in nameChars }
                if (score > 0) {
                    scoredList.add(b to score)
                }
            }

            scoredList.sortByDescending { it.second }
            searchResultList.addAll(scoredList.map { it.first })

            musicAdapter.notifyDataSetChanged()
            LiquidGlassLayout.notifyContentChanged()
        } else {
            resetPagination()
            currentKeyword = keyword
            loadPage(1)
        }
    }

    private fun normalizeForSearch(input: String): String {
        return input.lowercase()
            .replace(Regex("\\.(mp3|flac|wav|aac|ogg|wma|m4a|opus)$"), "")
    }

    private fun biliCookie(): String = SpUtils.getBiliCookie(this)

    private fun loadPage(page: Int) {
        if (isLoadingMore) return
        isLoadingMore = true
        progressBar.visibility = View.VISIBLE
        tvSearchingHint.visibility = View.VISIBLE

        val id = biliSearchRequestId.incrementAndGet()
        AppExecutors.io.execute {
            val result = searchWithFallback(page)
            if (id != biliSearchRequestId.get()) {
                handler.post {
                    // 页面已销毁时不能再碰 View：onDestroy 的 removeCallbacksAndMessages
                    // 只清当时已入队的消息，网络请求在销毁之后才返回的仍会走这里。
                    if (pageView == null) return@post
                    isLoadingMore = false
                    progressBar.visibility = View.GONE
                    tvSearchingHint.visibility = View.GONE
                }
                return@execute
            }
            handler.post {
                if (pageView == null) return@post
                if (id != biliSearchRequestId.get()) return@post
                hideSearchingHint()

                if (BiliLoginHelper.isAuthInvalid(result.errorCode)) {
                    // 旧实现到这里只复位标记就 return —— 界面既无结果也无提示，
                    // 用户看到"转圈然后空白"，只能反复点。现在给出明确原因。
                    isLoadingMore = false
                    showSearchFailedToast(result.errorCode)
                    return@post
                }
                // 风控/网络失败：搜不到结果时必须告诉用户"是被限流了"，
                // 否则他会以为是关键词没匹配上，然后更频繁地重试。
                if (result.videos.isEmpty() && result.errorCode != 0) {
                    isLoadingMore = false
                    showSearchFailedToast(result.errorCode)
                    return@post
                }

                val videos = result.videos
                val hasMore = result.hasMore

                val visibleVideos = filterBlockedVideos(videos)

                if (page == 1) {
                    biliVideoList.clear()
                    biliVideoAdapter.clearData()
                }
                biliVideoList.addAll(visibleVideos)
                biliVideoAdapter.addData(visibleVideos)
                biliVideoAdapter.hasMore = hasMore
                biliVideoAdapter.notifyDataSetChanged()
                LiquidGlassLayout.notifyContentChanged()

                currentPage = page
                hasMorePage = hasMore
                isLoadingMore = false
            }
        }
    }

    /**
     * 带**回退**的搜索：一次请求失败后自动换成游客身份重试，而不是把空结果甩给界面。
     *
     * ### 为什么搜索页需要单独一段回退
     * 搜索接口是 B 站风控最敏感的一个（真机实测：cookie 有效时连打 10 次，
     * 约一半会返回风控页）。而它的失败在旧实现里是**完全静默**的：
     * 风控码只把 `isLoadingMore` 复位就 return，界面既没有结果也没有提示，
     * 用户看到的是"转圈然后空白"——只能反复点、越点越糟。
     *
     * ### 现在的顺序（登录身份 → 游客身份）
     * 1. 先用手上最合适的身份搜一次：[SpUtils.getBiliCookie] 已经在登录 Cookie 不可用时
     *    回退到游客身份，只有游客身份也还没取到时才返回空串（匿名）；
     * 2. 若结果是**风控**或**登录失效**，就**明确用游客身份**再试一次 —— 第 1 步可能
     *    带的还是登录 Cookie（登录态被风控连坐的典型情形），而 B 站允许游客搜索；
     * 3. 仍然失败 → 返回最后一次的结果，由界面负责提示（不再静默）。
     *
     * 第 2 步是"登陆饼干不可用时回退到游客饼干"这条需求的落点：取号走
     * [BiliGuestCookie.ensure]（会阻塞，本方法本来就在 io 线程），取不到就退化成匿名。
     *
     * 注意第 2 步**不**去碰 Cookie 的降级窗口（`BiliCookieStore`）：是否降级由
     * `BiliRateLimit.noteBusinessCode` / `noteHttpRateLimit` 根据"这次是不是登录身份"
     * 统一决定，这里只负责"换一种身份再给一次机会"。两处都改会互相覆盖。
     *
     * @return 最后一次请求的结果；调用方只关心它的 errorCode 与内容。
     */
    private fun searchWithFallback(page: Int): BiliSearchHelper.SearchResult {
        val cookie = biliCookie()
        val first = BiliSearchHelper.searchVideosPage(currentKeyword, page, cookie)
        if (!needsGuestRetry(first.errorCode, cookie)) return first
        // 走游客身份：已落盘就直接读，否则后台取一次号（本方法在 io 线程）。
        val guest = BiliGuestCookie.ensure()
        if (guest.isEmpty()) {
            // 取号失败：退回匿名，至少不要因为"没身份"直接放弃。
            AppLog.d(TAG, "搜索失败(code=${first.errorCode})，游客 Cookie 取号失败，改用匿名重试")
            return BiliSearchHelper.searchVideosPage(currentKeyword, page, cookie = "")
        }
        AppLog.d(TAG, "搜索失败(code=${first.errorCode})，改用游客身份重试")
        return BiliSearchHelper.searchVideosPage(currentKeyword, page, guest)
    }

    /**
     * 把搜索失败的原因告诉用户。
     *
     * 只区分"被限流"与"其它失败"两类：前者要用户**别再点**（越点窗口越长），
     * 后者多半是网络问题，稍后重试即可。文案复用「我的」页已有的限流说明，
     * 不新增字符串资源——同一件事在两处用两种说法会让用户以为是两个问题。
     */
    private fun showSearchFailedToast(errorCode: Int) {
        val message = when {
            errorCode == BiliAuthApi.CODE_RATE_LIMITED ||
                errorCode == BiliAuthApi.CODE_FORBIDDEN ||
                BiliRateLimit.isLimited() ->
                LanguageUtils.getString(this, R.string.me_status_limited_search_detail)
            BiliLoginHelper.isAuthInvalid(errorCode) ->
                LanguageUtils.getString(this, R.string.me_status_expired_detail)
            else -> LanguageUtils.getString(this, R.string.me_status_limited_detail)
        }
        ToastUtils.show(this, message)
    }

    /**
     * 这次失败值不值得换成游客身份重试。
     *
     * 两个条件都要满足：
     * - 失败原因必须指向**这个身份**（[BiliAuthApi.isIdentityRelatedFailure]）；
     * - 这次请求**带的不是游客身份**（[BiliCookieStore.isLoginIdentity]）——
     *   已经是游客身份（或退化成匿名）还失败，重试只会白打一次。
     */
    private fun needsGuestRetry(errorCode: Int, cookie: String): Boolean =
        BiliCookieStore.isLoginIdentity(cookie) && BiliAuthApi.isIdentityRelatedFailure(errorCode)

    /** 屏蔽词缓存：翻页时每页都会过滤一次，不能每次都读盘。 */
    private var blockedWordsCache: Set<String>? = null

    private fun blockedWords(): Set<String> =
        blockedWordsCache ?: DataFileUtils.loadBlockedWords().also { blockedWordsCache = it }

    private fun filterBlockedVideos(videos: List<BiliVideo>): List<BiliVideo> {
        val blockedWords = blockedWords()
        if (blockedWords.isEmpty()) return videos
        return videos.filterNot { video ->
            blockedWords.any { word -> video.title.contains(word, ignoreCase = true) }
        }
    }

    private fun hideSearchingHint() {
        progressBar.visibility = View.GONE
        tvSearchingHint.visibility = View.GONE
    }

    private fun refreshAdapters() {
        musicAdapter.notifyDataSetChanged()
        biliVideoAdapter.clearData()
        biliVideoAdapter.hasMore = false
        biliVideoAdapter.notifyDataSetChanged()
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun resetPagination() {
        currentPage = 1
        hasMorePage = false
        isLoadingMore = false
        biliVideoAdapter.hasMore = false
        biliVideoAdapter.notifyDataSetChanged()
    }

    private fun playBiliAudio(bean: MusicBean) {
        val existingIndex = allMusicList.indexOfFirst { it === bean }
        if (existingIndex != -1) allMusicList[existingIndex] = bean
        else allMusicList.add(bean)
        val playPos = allMusicList.indexOfFirst { it === bean }
        deliverPlayRequest(playPos, allMusicList)
    }

    private fun showDownloadQualityDialog(video: BiliVideo) {
        BiliLoginHelper.ensureLoggedIn(activity) {
            doShowDownloadQualityDialog(video, SpUtils.getBiliCookie(this))
        }
    }

    /**
     * 弹出"选择下载清晰度/字幕"对话框。
     *
     * 流程分三段，任何一段失败都只提示并中止，不抛异常：
     * 1. 取视频详情（拿 cid、标题）
     * 2. **并发**取播放地址与字幕轨道——两者互不依赖，串行会白白多等一个网络往返
     * 3. 回主线程拼装勾选框并展示
     *
     * 勾选规则：视频最多选 1 个、音频最多选 1 个（互斥，选中新的自动取消旧的），
     * 字幕可以多选。只选字幕也允许——那就是"只下载字幕"。
     */
    /**
     * 下载质量对话框解析期间展示的 loading。
     *
     * 以前它是局部变量，只在三条成功/失败分支里 dismiss；用户中途退出页面时
     * 没有任何销毁路径，会留下 WindowLeaked 并让已销毁的页面挂在 WindowManager 上。
     */
    private var downloadLoadingDialog: AlertDialog? = null

    private fun dismissDownloadLoading() {
        downloadLoadingDialog?.let { bestEffort { it.dismiss() } }
        downloadLoadingDialog = null
    }

    private fun doShowDownloadQualityDialog(video: BiliVideo, cookie: String) {
        val loading = DialogHelper.createLoadingDialog(
            this, LanguageUtils.getString(this@SearchPage, R.string.loading_fetch_quality)
        )
        downloadLoadingDialog = loading
        loading.show()
        AppExecutors.io.execute {
            val detail = BiliSearchHelper.getVideoDetail(video.bvid, cookie)
            if (detail == null) {
                handler.post {
                    if (pageView == null) return@post
                    dismissDownloadLoading()
                    ToastUtils.show(
                        this@SearchPage,
                        LanguageUtils.getString(this@SearchPage, R.string.video_info_fail)
                    )
                }
                return@execute
            }

            val fetched = fetchPlayUrlsAndSubtitles(detail, cookie)
            if (fetched == null) {
                handler.post {
                    if (pageView == null) return@post
                    dismissDownloadLoading()
                    ToastUtils.show(
                        this@SearchPage,
                        LanguageUtils.getString(this@SearchPage, R.string.quality_fetch_fail)
                    )
                }
                return@execute
            }

            handler.post {
                if (pageView == null) return@post
                dismissDownloadLoading()
                showQualityChoices(detail, fetched, cookie)
            }
        }
    }

    /**
     * 并发拉取播放地址与字幕轨道，任一失败返回 null。
     *
     * 播放地址是必需项（拿不到就没法下载），字幕是附加项（失败按空处理）。
     * 用 [CountDownLatch] 等两路都返回后再继续，等价于一次 `awaitAll`；
     * 被中断时保留已就绪的结果继续，不抛给上层。
     */
    private fun fetchPlayUrlsAndSubtitles(
        detail: BiliSearchHelper.VideoDetail,
        cookie: String
    ): QualityChoices? {
        val latch = CountDownLatch(2)
        var urls: BiliSearchHelper.PlayUrlResult? = null
        var subtitleTracks: List<BiliSubtitleTrack> = emptyList()

        AppExecutors.io.execute {
            try {
                urls = BiliSearchHelper.getPlayUrls(detail.bvid, detail.cid, cookie)
            } finally {
                latch.countDown()
            }
        }
        AppExecutors.io.execute {
            try {
                subtitleTracks = BiliSubtitleHelper.fetchTracks(detail.bvid, detail.cid, cookie)
            } finally {
                latch.countDown()
            }
        }
        try {
            latch.await()
        } catch (_: InterruptedException) {
            AppLog.d(TAG, "等待并发请求被中断，继续使用已就绪的数据")
        }

        val playUrls = urls ?: return null
        return QualityChoices(playUrls.videoQualities, playUrls.audioQualities, subtitleTracks)
    }

    /** 一次可见清晰度/字幕选择的结果集，避免在多个函数间传四个参数。 */
    private class QualityChoices(
        val videoQualities: List<BiliSearchHelper.QualityOption>,
        val audioQualities: List<BiliSearchHelper.QualityOption>,
        val subtitleTracks: List<BiliSubtitleTrack>
    )

    /** 勾选框上挂的数据。`index` 为 -1 表示这一行是分隔标题，不可点。 */
    private class QualityTag(
        val kind: QualityKind,
        val index: Int,
        val description: String
    )

    /** 一行勾选框属于哪一类。 */
    private enum class QualityKind { VIDEO, AUDIO, SUBTITLE, HEADER }

    /** 用户在对话框里的勾选状态。视频、音频各自单选，字幕可多选。 */
    private class QualitySelection {
        var videoIndex = -1
        var audioIndex = -1
        val subtitleIndices = mutableSetOf<Int>()
    }

    /** 在主线程拼装并展示选择对话框。 */
    private fun showQualityChoices(
        detail: BiliSearchHelper.VideoDetail,
        choices: QualityChoices,
        cookie: String
    ) {
        val rows = buildQualityRows(choices)
        val selection = QualitySelection()
        val checkBoxes = mutableListOf<CheckBox>()
        // 预先声明，供勾选框回调内部互相引用（单选互斥需要回访其它勾选框）
        lateinit var listenerFactory: (CheckBox, QualityTag) -> CompoundButton.OnCheckedChangeListener

        listenerFactory = { cb, tag ->
            CompoundButton.OnCheckedChangeListener { _, isChecked ->
                if (isChecked) {
                    selectTag(tag, selection, checkBoxes, listenerFactory)
                } else {
                    unselectTag(tag, selection)
                }
            }
        }

        val dialogView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 8, 16, 8)
        }
        val fontColor = DialogHelper.fontColor(this)
        for ((label, tag) in rows) {
            val isHeader = tag.kind == QualityKind.HEADER
            val cb = CheckBox(this).apply {
                text = label
                setTextColor(fontColor)
                isEnabled = !isHeader
                this.tag = tag
                if (!isHeader) setOnCheckedChangeListener(listenerFactory(this, tag))
            }
            checkBoxes.add(cb)
            dialogView.addView(cb)
        }

        val scrollView = ScrollView(this).apply { addView(dialogView) }
        DialogHelper.createStyledDialog(activity,
            AlertDialog.Builder(this)
                .setTitle(R.string.quality_select_title)
                .setView(scrollView)
                .setPositiveButton(R.string.btn_ok) { _, _ ->
                    if (selection.subtitleIndices.isNotEmpty()) {
                        downloadSubtitles(
                            detail.title,
                            choices.subtitleTracks,
                            selection.subtitleIndices.sorted(),
                            cookie
                        )
                    }
                    startDownload(detail.title, choices, selection)
                }
                .setNegativeButton(R.string.btn_cancel, null)
        )
    }

    /**
     * 把清晰度与字幕拍平成"显示文本 → 标签"的行列表。
     * 分隔标题（视频/音频/字幕）也占一行，但在对话框里不可选中。
     */
    private fun buildQualityRows(choices: QualityChoices): List<Pair<String, QualityTag>> {
        val rows = mutableListOf<Pair<String, QualityTag>>()
        choices.videoQualities.forEachIndexed { i, q ->
            rows.add(
                LanguageUtils.getString(this, R.string.video_quality_format, q.description) to
                    QualityTag(QualityKind.VIDEO, i, q.description)
            )
        }
        if (choices.audioQualities.isNotEmpty()) {
            rows.add(
                LanguageUtils.getString(this, R.string.separator_audio) to
                    QualityTag(QualityKind.HEADER, -1, "")
            )
            choices.audioQualities.forEachIndexed { i, q ->
                rows.add(
                    LanguageUtils.getString(this, R.string.audio_quality_format, q.description) to
                        QualityTag(QualityKind.AUDIO, i, q.description)
                )
            }
        }
        rows.add(
            LanguageUtils.getString(this, R.string.subtitle_separator) to
                QualityTag(QualityKind.HEADER, -1, "")
        )
        if (choices.subtitleTracks.isEmpty()) {
            rows.add(
                LanguageUtils.getString(this, R.string.subtitle_none) to
                    QualityTag(QualityKind.HEADER, -1, "")
            )
        } else {
            choices.subtitleTracks.forEachIndexed { i, t ->
                rows.add(
                    LanguageUtils.getString(this, R.string.subtitle_option, t.displayName) to
                        QualityTag(QualityKind.SUBTITLE, i, "")
                )
            }
        }
        return rows
    }

    /**
     * 处理"勾上某一行"。
     *
     * 视频和音频是单选：勾新的之前要把同类旧的那个程序化取消。
     * 取消时会触发它的监听器、进而错误地清空 selection，所以这里必须先摘掉
     * 监听器再改 `isChecked`，改完再把监听器挂回去——这就是 [listenerFactory]
     * 需要能自我引用的原因。
     */
    private fun selectTag(
        tag: QualityTag,
        selection: QualitySelection,
        checkBoxes: List<CheckBox>,
        listenerFactory: (CheckBox, QualityTag) -> CompoundButton.OnCheckedChangeListener
    ) {
        when (tag.kind) {
            QualityKind.SUBTITLE -> selection.subtitleIndices.add(tag.index)
            QualityKind.VIDEO -> {
                deselectPrevious(QualityKind.VIDEO, selection.videoIndex, checkBoxes, listenerFactory)
                selection.videoIndex = tag.index
            }
            QualityKind.AUDIO -> {
                deselectPrevious(QualityKind.AUDIO, selection.audioIndex, checkBoxes, listenerFactory)
                selection.audioIndex = tag.index
            }
            QualityKind.HEADER -> Unit
        }
    }

    /** 处理"取消勾选某一行"。 */
    private fun unselectTag(tag: QualityTag, selection: QualitySelection) {
        when (tag.kind) {
            QualityKind.VIDEO -> selection.videoIndex = -1
            QualityKind.AUDIO -> selection.audioIndex = -1
            QualityKind.SUBTITLE -> selection.subtitleIndices.remove(tag.index)
            QualityKind.HEADER -> Unit
        }
    }

    /** 把同类中上一个被勾选的行静默取消勾选。 */
    private fun deselectPrevious(
        kind: QualityKind,
        previousIndex: Int,
        checkBoxes: List<CheckBox>,
        listenerFactory: (CheckBox, QualityTag) -> CompoundButton.OnCheckedChangeListener
    ) {
        if (previousIndex == -1) return
        for (cb in checkBoxes) {
            val tag = cb.tag as? QualityTag ?: continue
            if (tag.kind != kind || tag.index != previousIndex) continue
            cb.setOnCheckedChangeListener(null)
            cb.isChecked = false
            cb.setOnCheckedChangeListener(listenerFactory(cb, tag))
            return
        }
    }

    /** 按勾选结果发起下载；什么都没选时提示用户。 */
    private fun startDownload(
        title: String,
        choices: QualityChoices,
        selection: QualitySelection
    ) {
        val video = choices.videoQualities.getOrNull(selection.videoIndex)
        val audio = choices.audioQualities.getOrNull(selection.audioIndex)
        when {
            video != null && audio != null -> {
                if (video.videoUrl.isNullOrEmpty() || audio.audioUrl.isNullOrEmpty()) {
                    ToastUtils.show(this, LanguageUtils.getString(this, R.string.url_not_available))
                    return
                }
                BiliDownloadManager.downloadVideoWithQuality(
                    this, title, video.videoUrl, audio.audioUrl,
                    "${video.description}+${audio.description}"
                )
            }
            video != null -> {
                if (video.videoUrl.isNullOrEmpty()) {
                    ToastUtils.show(this, LanguageUtils.getString(this, R.string.video_url_not_available))
                    return
                }
                BiliDownloadManager.downloadVideoWithQuality(this, title, video.videoUrl, "", video.description)
            }
            audio != null -> {
                if (audio.audioUrl.isNullOrEmpty()) {
                    ToastUtils.show(this, LanguageUtils.getString(this, R.string.audio_url_not_available))
                    return
                }
                BiliDownloadManager.downloadAudioOnly(this, title, audio.audioUrl, audio.description)
            }
            selection.subtitleIndices.isEmpty() ->
                ToastUtils.show(this, LanguageUtils.getString(this, R.string.select_at_least_one_quality))
        }
    }

    private fun downloadSubtitles(
        title: String,
        tracks: List<BiliSubtitleTrack>,
        indices: List<Int>,
        cookie: String
    ) {
        AppExecutors.io.execute {
            val saved = mutableListOf<String>()
            var failed = 0
            for (idx in indices) {
                val track = tracks.getOrNull(idx) ?: continue
                val file = BiliDownloadManager.downloadSubtitle(this, title, track, cookie, idx)
                if (file != null) saved.add(file.name) else failed++
            }
            handler.post {
                when {
                    saved.isEmpty() ->
                        ToastUtils.show(this@SearchPage, LanguageUtils.getString(this@SearchPage, R.string.subtitle_failed))
                    saved.size == 1 ->
                        ToastUtils.show(this@SearchPage,
                            LanguageUtils.getString(this@SearchPage, R.string.subtitle_complete, saved[0])
                        )
                    else -> ToastUtils.show(this@SearchPage,
                        LanguageUtils.getString(
                            this@SearchPage,
                            R.string.subtitle_complete_multi,
                            saved.size,
                            failed
                        )
                    )
                }
            }
        }
    }

    private fun recordBiliEntry(video: BiliVideo) {
        AppExecutors.io.execute {
            BiliHistoryHelper.addEntry(video)
        }
    }

    private fun BiliVideo.toMusicBean() = MusicBean(title, "").apply {
        isBilibili = true
        bvid = this@toMusicBean.bvid
        author = this@toMusicBean.author
        duration = this@toMusicBean.duration.toIntOrNull() ?: 0
        coverUrl = this@toMusicBean.coverUrl.takeIf { it.isNotEmpty() }
    }

    private fun applySettings() {
        etSearch.setTextColor(FontUtils.color(this, 0xFFFFFFFF.toInt()))
        etSearch.textSize = SpUtils.getFontSize(this).toFloat()
        LiquidGlassLayout.notifyContentChanged()
    }
}
