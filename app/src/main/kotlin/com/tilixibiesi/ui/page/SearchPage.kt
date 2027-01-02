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
import com.tilixibiesi.util.TvCompat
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
 * 主页面 3「搜索」：歌曲与 B 站视频共用输入框，由设置项 `search_mode` 决定展示哪一种。
 * 结果分页（[currentPage] / [hasMorePage]），滚动到底自动加载；标题过 [DataFileUtils.loadBlockedWords] 过滤。
 * 全屏视频层叠在主界面之上而非新建 Activity，切后台再回来不重建播放器；
 * 全屏状态通过 [isVideoFullscreenActive] 影响 [HorizontalPager] 手势（见 MainPagerActivity 的 dragGuard）。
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

    /** 读盘请求号：按请求号丢弃迟到的旧结果，与 [biliSearchRequestId] 同一模式（见 [refreshSearchSource]）。 */
    private val sourceRequestId = AtomicInteger(0)
    private lateinit var progressBar: ProgressBar
    private lateinit var tvSearchingHint: TextView
    private var historyOverlay: FrameLayout? = null
    private var historyGlass: LiquidGlassLayout? = null
    private var lvSearchHistory: ListView? = null
    private var searchHistoryAdapter: ArrayAdapter<String>? = null

    private lateinit var videoPlayer: BiliVideoPlayer
    private lateinit var danmakuView: DanmakuView
    private val biliVideoList = mutableListOf<BiliVideo>()
    private var currentVideoIndex = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        setContentView(R.layout.activity_search)

        // 屏蔽词与搜索历史预读到内存，避免首次过滤/弹历史时在 UI 线程读盘。
        AppExecutors.io.execute {
            blockedWords()
            SearchHistoryStore.load()
        }

        allMusicList = mutableListOf()

        searchResultList = mutableListOf()

        initView()
        initBiliToggle()
        initPageButtons()
        initFullscreenVideo()
        applySettings()

        // [SongsPage.musicList] 只由主线程增删改，进后台前复制快照；与 refreshSearchSource 共用 sourceRequestId。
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
        // 切回页面时背景可能已变，通知所有玻璃重采。
        LiquidGlassLayout.notifyContentChanged()
    }

    override fun initialFocusView(): View? = etSearch

    override fun interceptsDpadNavigation(): Boolean = isVideoFullscreenActive

    override fun blocksHorizontalPageSwipe(): Boolean = isVideoFullscreenActive

    override fun onPageHide() {
        dismissSearchHistory()
        if (::biliVideoAdapter.isInitialized) biliVideoAdapter.releaseCovers()
    }

    private fun refreshSearchSource() {
        val sourceSize = SongsPage.musicList.size
        if (sourceSize == lastSourceSize && ::allMusicList.isInitialized && sourceSize != 0) return
        // 先写 lastSourceSize 记账，避免 onPageShow/onResume 连入时对同一 size 提交多份读盘任务。
        lastSourceSize = sourceSize

        // 快照必须在主线程取，避免与主线程对 [SongsPage.musicList] 的增删改并发。
        val snapshot = SongsPage.musicList.toList()
        val requestId = sourceRequestId.incrementAndGet()

        // buildSourceList 需读盘并解析整份 JSON，只在 [AppExecutors.io] 执行，回主线程替换。
        AppExecutors.io.execute {
            val source = buildSourceList(snapshot)
            runOnUiThread {
                if (pageView == null) return@runOnUiThread
                // 已有更新请求在路上，丢弃本次过期结果。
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
        // 本页 handler 与 BasePage.mainHandler 是两套队列，销毁时一并清空，防止回调持有已销毁页面。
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

        initSearchHistory()

        val btnClearSearch = findViewById<ImageButton>(R.id.btn_clear_search)
        btnClearSearch?.apply {
            visibility = View.GONE
            setOnClickListener { etSearch.text.clear() }
        }

        musicAdapter = MusicAdapter(this, searchResultList)
        lvSearchResult.adapter = musicAdapter
        TvCompat.attachRowSelectionHighlight(lvSearchResult)

        biliVideoAdapter = BiliVideoGridAdapter(this)
        gvBiliResult.adapter = biliVideoAdapter
        TvCompat.attachRowSelectionHighlight(gvBiliResult)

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

        // 方向键在输入框内：光标未到边界时交给输入框移动光标；到边界再按则让焦点移到相邻控件，
        // 否则遥控器/键盘进了输入框后就无法到达右侧的 B 站切换按钮。
        etSearch.setOnKeyListener { _, keyCode, event ->
            if (event.action != KeyEvent.ACTION_DOWN || event.isShiftPressed) return@setOnKeyListener false
            if (keyCode != KeyEvent.KEYCODE_DPAD_LEFT && keyCode != KeyEvent.KEYCODE_DPAD_RIGHT) {
                return@setOnKeyListener false
            }
            val textLen = etSearch.text?.length ?: 0
            val start = etSearch.selectionStart
            val end = etSearch.selectionEnd
            val atEdge = when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> start == 0 && end == 0
                else -> start == textLen && end == textLen
            }
            if (!atEdge) return@setOnKeyListener false
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT && ::btnBiliToggle.isInitialized) {
                TvCompat.requestFocusCompat(btnBiliToggle)
                true
            } else {
                false
            }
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
        musicAdapter.onAddToPlaylistClick = MusicAdapter.RowAction { _, musicBean ->
            PlaylistDialogHelper.showAddToPlaylistDialog(this@SearchPage, musicBean)
        }
    }

    /** 装配叠在主界面之上的全屏视频层：只做「控件 → [BiliVideoPlayer]」接线与沉浸式系统栏切换。 */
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
        Toast.makeText(
            this@SearchPage,
            LanguageUtils.getString(
                this@SearchPage,
                if (enabled) R.string.danmaku_toggle_on else R.string.danmaku_toggle_off
            ),
            Toast.LENGTH_SHORT
        ).show()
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
        // 左键从切换按钮回到输入框，保证焦点能在输入框与切换按钮间往返。
        btnBiliToggle.setOnKeyListener { _, keyCode, event ->
            if (event.action == KeyEvent.ACTION_DOWN && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                TvCompat.requestFocusCompat(etSearch)
                true
            } else {
                false
            }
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
        // 搜索后把焦点交还切换按钮：clearFocus 若无人接手会变成无焦点，方向键将无从回到模式切换。
        // 仅遥控器/键盘场景（TV 或开启“左右键优先聚焦浮层”）生效，手机软键盘搜索不抢焦点。
        if (::btnBiliToggle.isInitialized &&
            (TvCompat.isTv(this) || SpUtils.getDpadNavPriority(this))
        ) {
            TvCompat.requestFocusCompat(btnBiliToggle)
        }
        filterMusic(keyword)
    }

    private fun initSearchHistory() {
        val overlay = findViewById<FrameLayout>(R.id.layout_search_history) ?: return
        val glass = findViewById<LiquidGlassLayout>(R.id.glass_search_history) ?: return
        val list = findViewById<ListView>(R.id.lv_search_history) ?: return

        applySearchHistoryGlassStyle(glass)

        val host = activity as? MainPagerActivity
        glass.backdropSource = host?.backgroundLayer
        glass.overlaySource = findViewById<View>(R.id.layout_search_root)
        applySearchHistoryGlassEnabled(glass)
        val adapter = ArrayAdapter<String>(this, R.layout.item_search_history)
        list.adapter = adapter
        TvCompat.attachRowSelectionHighlight(list)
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

        applySearchHistoryGlassEnabled(glass)
        applySearchHistoryGlassStyle(glass)
        overlay.visibility = View.VISIBLE
        glass.post { glass.refreshContentTint() }
        LiquidGlassLayout.notifyContentChanged()
    }

    /** 搜索历史浮层玻璃外观，由 [initSearchHistory] 与 [showSearchHistory] 共用，避免两处字面量漂移。 */
    private fun applySearchHistoryGlassStyle(glass: LiquidGlassLayout) {
        glass.solidWhenDisabled = false
        glass.cornerRadiusDp = 28f
        glass.blurRadiusDp = 12f
        glass.tiltEnabled = true
        glass.pressEnabled = true
    }

    /** 按「液态玻璃卡片」开关与设备能力同步浮层启停与降级背景。 */
    private fun applySearchHistoryGlassEnabled(glass: LiquidGlassLayout) {
        val enabled = SpUtils.getLiquidGlassCardsEnabled(this) && LiquidGlassLayout.isAvailable()
        glass.background = if (enabled) null
        else resources.getDrawable(R.drawable.card_background_semi, null)
        glass.adaptiveContent = enabled
        glass.glassEnabled = enabled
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
                    // 销毁后网络请求仍可能返回，此时不能再碰 View（pageView == null）。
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
                    isLoadingMore = false
                    showSearchFailedToast(result.errorCode)
                    return@post
                }
                // 搜不到结果且非 0 错误码时明确提示限流/失败原因。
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
     * 带游客身份回退的搜索：先用 [biliCookie]，若身份相关失败则换游客身份重试一次。
     * 取号走 [BiliGuestCookie.ensure]（阻塞，调用方在 io 线程），取不到退化为匿名。
     * Cookie 降级窗口由 [BiliRateLimit] 按身份统一决定，本方法不碰 [BiliCookieStore]，避免互相覆盖。
     * @return 最后一次请求的结果，调用方只关心 errorCode 与内容。
     */
    private fun searchWithFallback(page: Int): BiliSearchHelper.SearchResult {
        val cookie = biliCookie()
        val first = BiliSearchHelper.searchVideosPage(currentKeyword, page, cookie)
        if (!needsGuestRetry(first.errorCode, cookie)) return first
        // 走游客身份：已落盘直接读，否则 io 线程取号。
        val guest = BiliGuestCookie.ensure()
        if (guest.isEmpty()) {
            // 取号失败退化为匿名，不放弃重试。
            AppLog.d(TAG, "搜索失败(code=${first.errorCode})，游客 Cookie 取号失败，改用匿名重试")
            return BiliSearchHelper.searchVideosPage(currentKeyword, page, cookie = "")
        }
        AppLog.d(TAG, "搜索失败(code=${first.errorCode})，改用游客身份重试")
        return BiliSearchHelper.searchVideosPage(currentKeyword, page, guest)
    }

    /** 把失败原因提示给用户：区分限流（提示勿再点）与其它失败；文案复用「我的」页限流说明。 */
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

    /** 身份相关失败且当前为登录身份时才值得换游客身份重试（见 [searchWithFallback]）。 */
    private fun needsGuestRetry(errorCode: Int, cookie: String): Boolean =
        BiliCookieStore.isLoginIdentity(cookie) && BiliAuthApi.isIdentityRelatedFailure(errorCode)

    /** 屏蔽词缓存：翻页逐页过滤，避免重复读盘。 */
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
 * 下载清晰度/字幕选择的完整流程（[doShowDownloadQualityDialog]）：取详情 → 并发取播放地址与字幕
 * → 回主线程展示勾选框；任一段失败只提示并中止。勾选规则：视频/音频各单选互斥，字幕可多选。
 */
    /** 解析期间的 loading，由 [dismissDownloadLoading] 在 [onDestroy] 与各失败分支统一关闭。 */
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

    /** 并发拉取播放地址（必需）与字幕轨道（失败按空）；用 [CountDownLatch] 等待，中断时保留已就绪结果。 */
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
        val index: Int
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
        // 预先声明，供勾选框回调内互相引用（单选互斥需回访其它勾选框）。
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
                    QualityTag(QualityKind.VIDEO, i)
            )
        }
        if (choices.audioQualities.isNotEmpty()) {
            rows.add(
                LanguageUtils.getString(this, R.string.separator_audio) to
                    QualityTag(QualityKind.HEADER, -1)
            )
            choices.audioQualities.forEachIndexed { i, q ->
                rows.add(
                    LanguageUtils.getString(this, R.string.audio_quality_format, q.description) to
                        QualityTag(QualityKind.AUDIO, i)
                )
            }
        }
        rows.add(
            LanguageUtils.getString(this, R.string.subtitle_separator) to
                QualityTag(QualityKind.HEADER, -1)
        )
        if (choices.subtitleTracks.isEmpty()) {
            rows.add(
                LanguageUtils.getString(this, R.string.subtitle_none) to
                QualityTag(QualityKind.HEADER, -1)
            )
        } else {
            choices.subtitleTracks.forEachIndexed { i, t ->
                rows.add(
                    LanguageUtils.getString(this, R.string.subtitle_option, t.displayName) to
                        QualityTag(QualityKind.SUBTITLE, i)
                )
            }
        }
        return rows
    }

    /** 勾选一行：视频/音频单选，改 [selection] 前需经 [deselectPrevious] 静默取消同类旧项。 */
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
