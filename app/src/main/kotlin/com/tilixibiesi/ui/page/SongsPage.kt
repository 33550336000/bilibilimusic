package com.tilixibiesi.ui.page

import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliHistoryHelper
import com.tilixibiesi.bili.BiliMusicZone
import com.tilixibiesi.bili.BiliVideoPlayer
import com.tilixibiesi.data.AppPermissionsBridge
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.PlaybackStatsManager
import com.tilixibiesi.data.PlaylistManager
import com.tilixibiesi.data.ProtectedWords
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.data.StoragePaths
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.network.HttpUtils
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.ui.AccessibleTextView
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.ui.NowPlayingPage
import com.tilixibiesi.ui.adapter.MusicAdapter
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.ui.widget.PlaybackBar
import com.tilixibiesi.ui.widget.PullToRefreshLayout
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.MusicServiceCommands
import com.tilixibiesi.util.PlaylistDialogHelper
import com.tilixibiesi.util.ShareHelper
import com.tilixibiesi.util.ToastUtils

import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView

import java.io.File
import java.lang.ref.WeakReference
import org.json.JSONObject

/**
 * 主页面 2「歌曲」——应用的主界面，列表 + 底部播放条 + 悬浮搜索按钮。
 *
 * 数据源由设置决定，可切换成 B 站音乐区；列表渲染后通过
 * [MusicPlayerService.syncQueue] 推给播放服务（点歌时用 setQueue 换成整表队列），
 * 之后所有播放操作都只是发 `ACTION_*` 命令，本页面**不直接持有 MediaPlayer**。
 *
 * 播放状态通过 [MusicPlayerService.BROADCAST_PLAY_STATE] 广播异步回传，
 * 由内部的 PlayStateReceiver 更新进度条与按钮——所以界面上的"正在播放"
 * 可能比实际播放晚一个广播周期，这是有意的（避免每次点击都同步查询服务）。
 */
class SongsPage(base: Context) : BasePage(base) {

    companion object {
        private const val TAG = "SongsPage"

        internal var pendingPlay: Pair<Int, List<MusicBean>>? = null
        internal var pendingAdjustMode: Boolean = false

        var musicList = mutableListOf<MusicBean>()
    }

    private val handler = Handler(Looper.getMainLooper())

    private lateinit var lvMusic: ListView
    private lateinit var pullRefresh: PullToRefreshLayout
    private lateinit var musicAdapter: MusicAdapter
    private lateinit var playStateReceiver: PlayStateReceiver
    private lateinit var btnSearchFloat: AccessibleTextView
    private lateinit var tvTodayDuration: TextView
    private lateinit var tvTotalTodayDuration: TextView

    /**
     * 底部播放条。控件、广播接收、进度拖动、播放模式、定时与详情弹窗都在
     * [PlaybackBar] 里，本页只负责回答"现在播的是哪首"和"点条体开哪个页面"。
     */
    private val playbackBar: PlaybackBar by lazy {
        PlaybackBar(activity, playbackBarHost) { builder ->
            DialogHelper.createStyledDialog(activity, builder, makeMessageBoldItalic = true, overrideListViewItemColors = true)
        }
    }

    private val playbackBarHost = object : PlaybackBar.Host {
        // 必须显式写成 this@SongsPage：不限定接收者时，Kotlin 会优先解析成本方法自身（无限递归）
        override fun resolveCurrentBean(): MusicBean? = this@SongsPage.resolveCurrentBean()

        override fun onBarVisibleChanged(visible: Boolean) {
            (activity as? MainPagerActivity)?.setFloatingPlayerBarVisible(visible)
        }

        override fun onPlayingChanged(isPlaying: Boolean) {
            if (isPlaying) {
                PlaybackStatsManager.startUpdater()
            } else {
                PlaybackStatsManager.refresh()
                PlaybackStatsManager.stopUpdater()
            }
        }

        override fun onPlaybackStopped() {
            currentPlayPosition = -1
            musicList.forEach { it.isPlaying = false }
            musicAdapter.notifyDataSetChanged()
        }
    }

    private var currentPlayPosition = -1
    private var isAdjustMode = false
    private var isDragging = false
    private var startTranslationX = 0f
    private var startTranslationY = 0f
    private var downRawX = 0f
    private var downRawY = 0f

    private val biliHistoryLock = Any()
    private var isLoadingBiliHistory = false

    private var zoneNextPage = 1
    private var zoneHasMore = true
    private var zoneLoading = false

    private var zoneEmptyStreak = 0

    private var zoneRefreshing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        setContentView(R.layout.activity_main)
        setVolumeControlStream(AudioManager.STREAM_MUSIC)

        // initRenameMap 要读改名表文件并全部解析。放到 io 线程，读完再刷新一次列表；
        // 这之前列表按原始名展示，属于可接受的瞬时状态。
        AppExecutors.io.execute {
            DataFileUtils.initRenameMap()
            runOnUiThread {
                if (pageView == null) return@runOnUiThread
                musicAdapter.notifyDataSetChanged()
            }
        }
        startMusicService()
        AppPermissionsBridge.request(this)
        initView()
        applyTitleStyle()
        initReceiver()
        loadMusicList()
        SpUtils.clearCacheFilesOnly(applicationContext)
    }

    override fun onPageShow() {
        applyPendingRequests()
        LiquidGlassLayout.notifyContentChanged()
    }

    override fun onResume() {
        stopBiliBackgroundPlayback()
        applyTitleStyle()
        updateSearchFloatVisibility()
        btnSearchFloat.post {
            applySearchButtonPosition()
            applySearchButtonStyle()
        }
        loadBiliHistoryToMusicList()
        syncPlayerControlState(notifyList = false)
        PlaybackStatsManager.refresh()
        if (MusicPlayerService.isPlaying && MusicPlayerService.currentPlayingName != null) {
            PlaybackStatsManager.startUpdater()
        } else {
            PlaybackStatsManager.stopUpdater()
        }
        applyMainRowButtonSettings()
        musicAdapter.notifyDataSetChanged()
        LiquidGlassLayout.notifyContentChanged()
    }

    override fun onPause() {
        if (isAdjustMode) exitAdjustMode()
        PlaybackStatsManager.stopUpdater()
    }

    private fun applyMainRowButtonSettings() {
        if (!::musicAdapter.isInitialized) return
        val biliZone = SpUtils.isMainSourceBiliZone(this)
        val showAdd = SpUtils.isMainAddButtonVisible(this)

        val showDelete = !biliZone && SpUtils.isMainDeleteButtonVisible(this)

        if (::pullRefresh.isInitialized) pullRefresh.refreshEnabled = biliZone
        if (musicAdapter.showAddButton == showAdd &&
            musicAdapter.showDeleteButton == showDelete &&
            musicAdapter.showCoverInsteadOfIndex == biliZone
        ) return
        musicAdapter.showAddButton = showAdd
        musicAdapter.showDeleteButton = showDelete
        musicAdapter.showCoverInsteadOfIndex = biliZone
        musicAdapter.notifyDataSetChanged()
        (activity as? MainPagerActivity)?.invalidateGlassBackdrop()
    }

    internal fun onMainSourceChanged() {
        if (!::musicAdapter.isInitialized) return
        applyMainRowButtonSettings()
        loadMusicList()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        playbackBar.onConfigurationChanged()
    }

    override fun onDestroy() {
        playbackBar.release()
        PlaybackStatsManager.stopUpdater()
        PlaybackStatsManager.releaseViews()
        unregisterPageReceiver(playStateReceiver)
        // 本页自己的 handler 与 BasePage.mainHandler 是两套队列，后台任务回主线程的
        // post 都排在它上面；销毁时一并清空，否则回调继续持有已销毁的页面。
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun applyPendingRequests() {
        pendingPlay?.let { (pos, list) ->
            pendingPlay = null
            applyMusicListUpdate(list)
            checkLocalFiles()
            playAtPosition(pos, musicList)
            lvMusic.post { lvMusic.smoothScrollToPosition(pos) }
            loadBiliHistoryToMusicList()
        }
        if (pendingAdjustMode) {
            pendingAdjustMode = false
            enterAdjustMode()
        }
    }

    fun enterAdjustModeFromHost() {
        enterAdjustMode()
    }

    /** 供调试桥读取搜索按钮的实际呈现状态，用于对照"设置值"与"界面真实状态"。 */
    internal fun debugSearchButtonState(): JSONObject = JSONObject()
        .put("visible", ::btnSearchFloat.isInitialized && btnSearchFloat.visibility == View.VISIBLE)
        .put("adjustMode", isAdjustMode)
        .put("text", if (::btnSearchFloat.isInitialized) btnSearchFloat.text.toString() else "")
        .put(
            "background",
            if (::btnSearchFloat.isInitialized) btnSearchFloat.background?.javaClass?.simpleName ?: "none"
            else "uninitialized"
        )
        .put("x", if (::btnSearchFloat.isInitialized) btnSearchFloat.translationX.toDouble() else 0.0)
        .put("y", if (::btnSearchFloat.isInitialized) btnSearchFloat.translationY.toDouble() else 0.0)

    override fun onNewIntent(intent: Intent) {
        applyStorageRootFromIntent(intent)
        stopBiliBackgroundPlayback()
        if (intent.getBooleanExtra(MainPagerActivity.EXTRA_ADJUST_SEARCH_BUTTON, false)) {
            enterAdjustMode()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (SpUtils.getVolumeKeySwitch(this) && currentPlayPosition != -1 && musicList.isNotEmpty()) {
            when (keyCode) {
                KeyEvent.KEYCODE_VOLUME_UP -> {
                    playPrevious(); return true
                }
                KeyEvent.KEYCODE_VOLUME_DOWN -> {
                    playNext(); return true
                }
            }
        }
        return false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        AppPermissionsBridge.onResult(this, requestCode, permissions, grantResults)
    }

    private fun startMusicService() {
        startForegroundService(Intent(this, MusicPlayerService::class.java))
    }

    /**
     * 绑定主界面控件并挂上交互监听。
     *
     * 这里做的事很杂，但都属于"初始化时一次性装配"，拆成多个方法反而要来回传十几个
     * lateinit 字段，因此保留为整体。阅读时可按注释分成四段：控件绑定 → 样式应用 →
     * 列表与下拉刷新 → 播放条与搜索悬浮按钮。
     */
    private fun initView() {
        lvMusic = findViewById(R.id.lv_music)!!
        pullRefresh = findViewById(R.id.pull_refresh)!!
        btnSearchFloat = findViewById(R.id.btn_search_float)!!
        tvTodayDuration = findViewById(R.id.tv_today_duration)!!
        tvTodayDuration.visibility = View.GONE
        tvTotalTodayDuration = findViewById(R.id.tv_total_today_duration)!!
        tvTotalTodayDuration.visibility = View.GONE

        PlaybackStatsManager.initViews(tvTodayDuration, tvTotalTodayDuration)

        playbackBar.bind()

        btnSearchFloat.setOnClickListener {
            if (isAdjustMode) exitAdjustMode()
            else gotoPage(MainPagerActivity.PAGE_SEARCH, true)
        }

        musicAdapter = MusicAdapter(this, musicList).apply {
            val biliZone = SpUtils.isMainSourceBiliZone(this@SongsPage)
            showAddButton = SpUtils.isMainAddButtonVisible(this@SongsPage)
            showDeleteButton = !biliZone && SpUtils.isMainDeleteButtonVisible(this@SongsPage)
            showCoverInsteadOfIndex = biliZone
        }
        lvMusic.adapter = musicAdapter

        lvMusic.onItemClickListener =
            android.widget.AdapterView.OnItemClickListener { _, _, position, _ ->
                if (position !in musicList.indices) return@OnItemClickListener
                playAtPosition(position, musicList, toggleIfCurrent = true)
            }

        lvMusic.onItemLongClickListener =
            android.widget.AdapterView.OnItemLongClickListener { _, _, position, _ ->
                if (position in musicList.indices) {
                    showLongPressActionDialog(musicList[position])
                }
                true
            }

        lvMusic.setOnScrollListener(object : android.widget.AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: android.widget.AbsListView?, scrollState: Int) {}
            override fun onScroll(
                view: android.widget.AbsListView?,
                firstVisibleItem: Int,
                visibleItemCount: Int,
                totalItemCount: Int
            ) {
                if (!SpUtils.isMainSourceBiliZone(this@SongsPage)) return
                if (zoneLoading || !zoneHasMore || totalItemCount == 0) return
                if (firstVisibleItem + visibleItemCount >= totalItemCount - 1) {
                    loadNextZonePage()
                }
            }
        })

        pullRefresh.refreshEnabled = SpUtils.isMainSourceBiliZone(this)
        pullRefresh.onRefresh = { refreshZoneFromTop() }

        musicAdapter.onAddToPlaylistClickListener =
            object : MusicAdapter.OnAddToPlaylistClickListener {
                override fun onAddToPlaylistClick(position: Int, musicBean: MusicBean) {
                    PlaylistDialogHelper.showAddToPlaylistDialog(this@SongsPage, musicBean)
                }
            }
        musicAdapter.onDeleteClickListener = object : MusicAdapter.OnDeleteClickListener {
            override fun onDeleteClick(position: Int, musicBean: MusicBean) {
                showDeleteSongDialog(musicBean)
            }
        }

        updateSearchFloatVisibility()
    }

    private fun initReceiver() {
        playStateReceiver = PlayStateReceiver()
        val filter = IntentFilter().apply {
            addAction(MusicPlayerService.BROADCAST_PLAY_STATE)
        }
        registerPageReceiver(playStateReceiver, filter)
    }

    /**
     * 加载主列表。数据源由设置项「主界面数据源」决定：
     * - B 站音乐区：[loadBiliZoneMusicList]（带 24 小时缓存）
     * - 默认：本地 `music.txt` + 远程目录列表 + B 站观看历史
     *
     * 缓存命中与否只影响"要不要顺带刷新远程列表"，本地列表总是先渲染出来，
     * 保证冷启动时界面立刻有内容。
     */
    private fun loadMusicList() {
        if (SpUtils.isMainSourceBiliZone(this)) {
            loadBiliZoneMusicList()
            return
        }
        // loadMusicList() 内部是 readText + JSONArray 解析，checkLocalFiles() 还要
        // 遍历整个音乐目录 —— 两者对外部存储都是一次实打实的 IO，不能放在
        // onCreate 的主线程上。缓存有效性仍在主线程判断（只是一次 stat）。
        val musicFile = StoragePaths.resolveRead("music.txt")
        val now = System.currentTimeMillis()
        val isCacheValid =
            musicFile.exists() && (now - musicFile.lastModified()) < 24 * 60 * 60 * 1000L

        AppExecutors.io.execute {
            val localList = DataFileUtils.loadMusicList().toMutableList()
            DataFileUtils.removeInvisible(localList)
            runOnUiThread {
                if (pageView == null) return@runOnUiThread
                if (localList.isNotEmpty()) {
                    applyMusicListUpdate(localList)
                    checkLocalFiles()
                    musicAdapter.notifyDataSetChanged()
                    playbackBar.setVisible(true)
                }
                if (isCacheValid) {
                    // 缓存新鲜：直接渲染，不再打远程目录
                    loadBiliHistoryToMusicList()
                } else {
                    fetchRemoteMusicList()
                }
                LiquidGlassLayout.notifyContentChanged()
            }
        }
    }

    /** 远程目录列表：只在本地列表过期或为空时拉一次。 */
    private fun fetchRemoteMusicList() {

        HttpUtils.getMusicListAsync(this, object : HttpUtils.OnMusicListLoadListener {
            override fun onSuccess(musicList: List<MusicBean>) {
                runOnUiThread {
                    val filtered = musicList.toMutableList()
                    DataFileUtils.removeInvisible(filtered)
                    // applyMusicListUpdate 内部已经负责落盘（走 persistLocalMusicList），
                    // 这里再写一次会把 B 站条目也写进 music.txt，且多一次无谓的文件写入。
                    applyMusicListUpdate(filtered)
                    checkLocalFiles()
                    musicAdapter.notifyDataSetChanged()
                    ToastUtils.show(this@SongsPage,
                        LanguageUtils.getString(this@SongsPage, R.string.music_list_updated, musicList.size)
                    )
                    loadBiliHistoryToMusicList()
                }
            }

            override fun onFailed(errorMsg: String) {
                runOnUiThread {
                    if (musicList.isEmpty()) {
                        ToastUtils.show(this@SongsPage, errorMsg)
                    }
                    loadBiliHistoryToMusicList()
                }
            }
        })
    }

    private fun loadBiliZoneMusicList() {
        val cached = BiliMusicZone.loadCached()
        if (cached.isNotEmpty()) {
            zoneNextPage = BiliMusicZone.loadCachedNextPage()
            applyZoneListUpdate(cached)
            showZoneList()
        } else {
            zoneNextPage = 1
        }
        val cacheFresh = cached.isNotEmpty() && BiliMusicZone.isCacheFresh()
        if (cacheFresh) return
        val pageRef = WeakReference<SongsPage>(this)
        AppExecutors.io.execute {
            val cookie = SpUtils.getBiliCookie(this)
            val fetched = BiliMusicZone.fetchPage(1, cookie)
            if (fetched.isEmpty()) {
                if (cached.isEmpty()) {
                    handler.post {
                        val page = pageRef.get() ?: return@post
                        if (!SpUtils.isMainSourceBiliZone(page)) return@post
                        ToastUtils.show(page, LanguageUtils.getString(page, R.string.zone_fetch_fail))
                    }
                }
                return@execute
            }

            val merged = LinkedHashMap<String, MusicBean>()
            for (bean in fetched) bean.biliKey?.let { merged[it] = bean }
            for (bean in cached) bean.biliKey?.let { merged.putIfAbsent(it, bean) }
            val mergedList = merged.values.toList()
            val nextPage = maxOf(BiliMusicZone.loadCachedNextPage(), 2)
            BiliMusicZone.saveCache(mergedList, nextPage)
            handler.post {
                val page = pageRef.get() ?: return@post
                if (!SpUtils.isMainSourceBiliZone(page)) return@post
                page.zoneEmptyStreak = 0
                page.zoneNextPage = nextPage
                page.zoneHasMore = BiliMusicZone.canFetch(nextPage)
                page.applyZoneListUpdate(mergedList)
                page.showZoneList()
            }
        }
    }

    private fun refreshZoneFromTop() {
        if (!SpUtils.isMainSourceBiliZone(this)) {
            pullRefresh.finishRefresh(false)
            return
        }
        if (zoneRefreshing) {
            pullRefresh.finishRefresh(false)
            return
        }
        zoneRefreshing = true
        val pageRef = WeakReference<SongsPage>(this)
        val startPage = BiliMusicZone.nextRefreshStart(zoneNextPage)
        AppExecutors.io.execute {
            val cookie = SpUtils.getBiliCookie(this)
            val fetched = BiliMusicZone.fetchPage(startPage, cookie)
            handler.post {
                val page = pageRef.get() ?: return@post
                page.zoneRefreshing = false
                if (fetched.isEmpty()) {
                    page.pullRefresh.finishRefresh(false)
                    return@post
                }
                page.zoneEmptyStreak = 0
                page.zoneNextPage = startPage + 1
                page.zoneHasMore = BiliMusicZone.canFetch(startPage + 1)

                page.applyZoneListUpdate(fetched)
                page.showZoneList()
                page.lvMusic.setSelection(0)
                // 这里必须存"缓存应处的全量"：applyZoneListUpdate 已把 musicList
                // 换成"仅这一页"，直接存会把几十页的缓存截断成一页，
                // 下次冷启动列表就明显变短。已有缓存先读出来与新页合并。
                val persisted = BiliMusicZone.loadCached().toMutableList()
                val known = persisted.mapNotNull { it.bvid }.toHashSet()
                fetched.forEach { if (it.bvid !in known) persisted.add(it) }
                BiliMusicZone.saveCache(persisted, startPage + 1)
                page.pullRefresh.finishRefresh(true)
            }
        }
    }

    private fun loadNextZonePage() {
        if (!SpUtils.isMainSourceBiliZone(this)) return
        if (zoneLoading || !zoneHasMore) return
        zoneLoading = true
        val pageRef = WeakReference<SongsPage>(this)
        val pageIndex = zoneNextPage
        AppExecutors.io.execute {
            val cookie = SpUtils.getBiliCookie(this)
            val fetched = BiliMusicZone.fetchPage(pageIndex, cookie)
            handler.post {
                val page = pageRef.get() ?: return@post
                page.zoneLoading = false
                if (!SpUtils.isMainSourceBiliZone(page)) return@post
                if (fetched.isEmpty()) {

                    page.zoneEmptyStreak++
                    if (page.zoneEmptyStreak >= 3) {
                        page.zoneHasMore = false
                    } else {
                        page.zoneNextPage = pageIndex + 1
                        page.zoneHasMore = BiliMusicZone.canFetch(pageIndex + 1)
                    }
                    return@post
                }
                page.zoneEmptyStreak = 0
                page.zoneNextPage = pageIndex + 1
                page.zoneHasMore = BiliMusicZone.canFetch(pageIndex + 1)
                page.appendZoneBeans(fetched)

                BiliMusicZone.saveCache(musicList, pageIndex + 1)
            }
        }
    }

    private fun showZoneList() {
        musicAdapter.notifyDataSetChanged()
        playbackBar.setVisible(true)
        restorePlayingHighlight()
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun applyZoneListUpdate(newList: List<MusicBean>) {
        val anchorName = currentPlayPosition.takeIf { it in musicList.indices }
            ?.let { musicList[it].musicName }
            ?: MusicPlayerService.currentPlayingName
        val visible = DataFileUtils.filterBlocked(newList, DataFileUtils.loadBlockedWords())
        musicList.clear()
        musicList.addAll(visible)
        MusicPlayerService.syncQueue(musicList)
        if (anchorName != null) {
            val newPos = musicList.indexOfFirst { it.musicName == anchorName }
            if (newPos != -1) {
                currentPlayPosition = newPos
                musicList.forEachIndexed { i, bean -> bean.isPlaying = (i == newPos) }
            } else {

                currentPlayPosition = -1
                musicList.forEach { it.isPlaying = false }
            }
        }
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun appendZoneBeans(beans: List<MusicBean>) {
        val existing = musicList.mapNotNullTo(HashSet()) { it.biliKey }
        val added = DataFileUtils.filterBlocked(beans, DataFileUtils.loadBlockedWords())
            .filter { key -> key.biliKey?.let { it !in existing } ?: false }
        if (added.isEmpty()) return
        musicList.addAll(added)
        MusicPlayerService.syncQueue(musicList)
        musicAdapter.notifyDataSetChanged()
    }

    /**
     * 按"用户真实修改了歌曲库"的语义落盘。
     *
     * 主界面列表在音乐区模式下全部是 B 站条目（`isBilibili = true`），
     * 过滤后必然为空。以前这里直接把空列表写进 `music.txt`，等于清空用户歌曲库；
     * 现在统一走这一个入口，空列表由 [DataFileUtils.saveMusicList] 的守卫挡掉。
     *
     * @param allowEmpty 用户**主动删掉**了最后一首歌时必须传 true，
     *   否则守卫会拦住这次删除，重启后删掉的歌又回来了。
     */
    private fun persistLocalMusicList(allowEmpty: Boolean = false) {
        if (SpUtils.isMainSourceBiliZone(this)) return
        DataFileUtils.saveMusicList(musicList.filter { !it.isBilibili }, allowEmpty = allowEmpty)
    }

    private fun applyMusicListUpdate(newList: List<MusicBean>) {
        musicList.clear()
        musicList.addAll(newList)
        MusicPlayerService.syncQueue(musicList)
        persistLocalMusicList()
        LiquidGlassLayout.notifyContentChanged()
    }

    /**
     * 把本地已有文件标记到列表条目上。
     *
     * 每次调用都会 `listFiles()` 整个音乐目录，`onResume` 里**不再**调用它 ——
     * 只在列表内容真的变化后（加载、刷新、导入）跑一次。
     */
    private fun checkLocalFiles() {
        AppPaths.musicDir().listFiles()?.forEach { f ->
            musicList.find { it.musicName == f.name }?.apply {
                isDownloaded = true
                localPath = f.absolutePath
            }
        }
    }

    private fun loadBiliHistoryToMusicList() {

        if (SpUtils.isMainSourceBiliZone(this)) return
        synchronized(biliHistoryLock) {
            if (isLoadingBiliHistory) return
            isLoadingBiliHistory = true
        }
        val pageRef = WeakReference<SongsPage>(this)
        val mainHandler = handler
        AppExecutors.io.execute {
            try {
                val biliBeans = BiliHistoryHelper.loadAll()
                if (biliBeans.isEmpty()) {
                    synchronized(biliHistoryLock) { isLoadingBiliHistory = false }
                    return@execute
                }
                mainHandler.post {
                    val page = pageRef.get()
                    if (page == null) {
                        synchronized(biliHistoryLock) { isLoadingBiliHistory = false }
                        return@post
                    }
                    page.applyBiliBeans(biliBeans)
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "加载 B 站观看历史失败: ${e.message}")
                synchronized(biliHistoryLock) { isLoadingBiliHistory = false }
            }
        }
    }

    private fun applyBiliBeans(biliBeans: List<MusicBean>) {
        val anchorName = currentPlayPosition.takeIf { it in musicList.indices }
            ?.let { musicList[it].musicName }
            ?: MusicPlayerService.currentPlayingName
        val visibleBili = DataFileUtils.filterBlocked(biliBeans, DataFileUtils.loadBlockedWords())
        musicList.removeAll { it.isBilibili }
        musicList.addAll(0, visibleBili)
        MusicPlayerService.syncQueue(musicList)
        if (anchorName != null) {
            val newPos = musicList.indexOfFirst { it.musicName == anchorName }
            if (newPos != -1) {
                currentPlayPosition = newPos
                musicList.forEachIndexed { i, bean -> bean.isPlaying = (i == newPos) }
            }
        }
        restorePlayingHighlight()
        musicAdapter.notifyDataSetChanged()
        synchronized(biliHistoryLock) { isLoadingBiliHistory = false }
    }

    private fun restorePlayingHighlight() {
        val playingName = MusicPlayerService.currentPlayingName ?: return
        val pos = musicList.indexOfFirst { DataFileUtils.matchesName(it.musicName, playingName) }
        if (pos != -1) {
            currentPlayPosition = pos
            musicList.forEachIndexed { i, bean -> bean.isPlaying = (i == pos) }
        }
    }

    private fun playAtPosition(position: Int, list: List<MusicBean>, toggleIfCurrent: Boolean = false) {
        if (position !in list.indices) return
        val bean = list[position]
        val isCurrentTrack = toggleIfCurrent &&
            MusicPlayerService.currentPlayingName?.let {
                DataFileUtils.matchesName(bean.musicName, it)
            } == true
        for (b in musicList) b.isPlaying = false
        bean.isPlaying = true
        // 用户点歌：整表换队列，这是唯一允许无条件替换播放队列的入口
        MusicPlayerService.setQueue(list)
        persistLocalMusicList()
        sendServiceAction(
            MusicPlayerService.ACTION_PLAY,
            MusicPlayerService.EXTRA_POSITION to position,
            MusicPlayerService.EXTRA_TOGGLE_IF_CURRENT to toggleIfCurrent
        )
        currentPlayPosition = position
        musicAdapter.notifyDataSetChanged()
        if (isCurrentTrack) {
            playbackBar.onTrackSelected(bean)
            sendServiceAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
        } else {
            playbackBar.onTrackSelected(bean)
        }
    }

    private fun playPrevious() {
        if (currentPlayPosition == -1 || musicList.isEmpty()) return
        val prevPos = if (currentPlayPosition - 1 < 0) musicList.size - 1 else currentPlayPosition - 1
        playAtPosition(prevPos, musicList)
    }

    private fun playNext() {
        if (currentPlayPosition == -1 || musicList.isEmpty()) return
        val nextPos = (currentPlayPosition + 1) % musicList.size
        playAtPosition(nextPos, musicList)
    }

    /** 向 [MusicPlayerService] 发一条命令，见 [MusicServiceCommands]。 */
    private fun sendServiceAction(action: String, vararg extras: Pair<String, Any>) =
        MusicServiceCommands.send(this, action, *extras)

    /**
     * 列表里"正在播放"的下标变化后，同步文字高亮与滚动位置。
     *
     * 播放条本身的标题/封面/进度由 [PlaybackBar] 自己维护，这里只管列表。
     */
    private fun updateCurrentMusicInfo(
        musicName: String?,
        position: Int?,
        notifyList: Boolean = true
    ) {
        if (position != null && position != -1) {
            currentPlayPosition = position
            for (i in musicList.indices) musicList[i].isPlaying = (i == position)
            if (notifyList) musicAdapter.notifyDataSetChanged()
            lvMusic.smoothScrollToPosition(position)
        }
    }

    private fun resolveCurrentBean(): MusicBean? {
        musicList.getOrNull(currentPlayPosition)?.let { return it }
        val playingName = MusicPlayerService.currentPlayingName ?: return null
        val index = musicList.indexOfFirst { DataFileUtils.matchesName(it.musicName, playingName) }
        // 本页列表里找不到时（例如这首歌只在某个歌单里）回落到服务记下的那一首，
        // 否则封面会一直停在占位图、正在播放页也拿不到曲目信息。
        return musicList.getOrNull(index)
            ?: MusicPlayerService.currentPlayingBeanForUi()
                ?.takeIf { DataFileUtils.matchesName(it.musicName, playingName) }
    }

    fun handleNowPlayingBack(): Boolean = playbackBar.handleNowPlayingBack()

    private fun refreshPlayerUIForStop() {
        currentPlayPosition = -1
        playbackBar.resetForStop()
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun syncPlayerControlState(notifyList: Boolean = true) {
        val playingName = MusicPlayerService.currentPlayingName
        if (playingName != null) {
            currentPlayPosition =
                musicList.indexOfFirst { DataFileUtils.matchesName(it.musicName, playingName) }
            playbackBar.refreshState()
            musicList.forEachIndexed { i, bean -> bean.isPlaying = (i == currentPlayPosition) }
            if (notifyList) musicAdapter.notifyDataSetChanged()
        } else {
            refreshPlayerUIForStop()
            if (notifyList) musicAdapter.notifyDataSetChanged()
        }
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun enterAdjustMode() {
        isAdjustMode = true
        ToastUtils.show(this@SongsPage, LanguageUtils.getString(this@SongsPage, R.string.adjust_mode_hint))
        setupDragForSearchButton()
        btnSearchFloat.visibility = View.VISIBLE
        applySearchButtonPosition()
    }

    private fun exitAdjustMode() {
        isAdjustMode = false
        lvMusic.isEnabled = true
        btnSearchFloat.setOnTouchListener(null)
        ToastUtils.show(this@SongsPage, LanguageUtils.getString(this@SongsPage, R.string.position_saved))
        updateSearchFloatVisibility()
    }

    fun repositionSearchButton() {
        if (!::btnSearchFloat.isInitialized) return
        btnSearchFloat.post { applySearchButtonPosition() }
    }

    private fun applySearchButtonPosition() {
        val parent = btnSearchFloat.parent as? View ?: return
        if (parent.height <= 0 || btnSearchFloat.height <= 0) return

        val marginBottom = (16 * resources.displayMetrics.density).toInt()
        val restTop = parent.height - btnSearchFloat.height - marginBottom
        val barInset = (activity as? MainPagerActivity)?.floatingPlayerBarInset ?: 0
        val gap = (12 * resources.displayMetrics.density).toInt()
        val lift = barInset + gap

        val x = SpUtils.getSearchButtonX(this)
        val y = SpUtils.getSearchButtonY(this)
        if (x == -1f || y == -1f) {
            btnSearchFloat.translationX = 0f
            btnSearchFloat.translationY = -lift.toFloat()
            return
        }
        val maxTx = parent.width - btnSearchFloat.width - marginBottom
        val minTy = -(restTop.toFloat())
        val maxTy = -lift.toFloat()
        btnSearchFloat.translationX = x.coerceIn(-marginBottom.toFloat(), maxTx.toFloat())
        btnSearchFloat.translationY = y.coerceIn(minTy, maxTy)
    }

    private fun setupDragForSearchButton() {
        btnSearchFloat.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent.requestDisallowInterceptTouchEvent(true)
                    startTranslationX = v.translationX
                    startTranslationY = v.translationY
                    downRawX = event.rawX
                    downRawY = event.rawY
                    isDragging = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val deltaX = event.rawX - downRawX
                    val deltaY = event.rawY - downRawY
                    if (Math.abs(deltaX) > 10 || Math.abs(deltaY) > 10) {
                        isDragging = true
                        val parent = v.parent as View
                        val originalLeft = v.left - v.translationX
                        val originalTop = v.top - v.translationY
                        val minTx = -originalLeft
                        val maxTx = parent.width - v.width - originalLeft
                        val minTy = -originalTop
                        val maxTy = parent.height - v.height - originalTop
                        v.translationX = (startTranslationX + deltaX).coerceIn(minTx, maxTx)
                        v.translationY = (startTranslationY + deltaY).coerceIn(minTy, maxTy)
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.parent.requestDisallowInterceptTouchEvent(false)
                    if (isDragging) {
                        SpUtils.saveSearchButtonPosition(this@SongsPage, v.translationX, v.translationY)
                        true
                    } else {
                        if (isAdjustMode) true else {
                            v.performClick()
                            true
                        }
                    }
                }
                else -> false
            }
        }
    }

    private fun updateSearchFloatVisibility() {
        btnSearchFloat.visibility =
            if (isAdjustMode || !SpUtils.getSearchMode(this)) View.VISIBLE else View.GONE
    }

    private fun applySearchButtonStyle() {
        btnSearchFloat.setTextColor(FontUtils.color(this))
    }

    private fun applyTitleStyle() {
        val titleTv = findViewById<TextView>(R.id.tv_title) ?: return
        val fontColor = FontUtils.color(this)
        titleTv.text = LanguageUtils.getString(this@SongsPage, R.string.all_songs)
        btnSearchFloat.text = LanguageUtils.getString(this@SongsPage, R.string.search)
        titleTv.setTextColor(fontColor)
        titleTv.textSize = SpUtils.getFontSize(this).toFloat()
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun stopBiliBackgroundPlayback() {
        try {
            BiliVideoPlayer.stopCurrentVideo()
        } catch (e: Exception) { AppLog.d(TAG, "停止背景视频失败: ${e.message}") }
    }

    private fun applyStorageRootFromIntent(intent: Intent?) {
        if (intent == null) return
        val copyFrom = intent.getStringExtra(StoragePaths.EXTRA_COPY_FROM)
        val copyTo = intent.getStringExtra(StoragePaths.EXTRA_COPY_TO)
        if (!copyFrom.isNullOrBlank() && !copyTo.isNullOrBlank()) {
            val copied = StoragePaths.copyFileTo(copyFrom, copyTo)
            ToastUtils.show(this@SongsPage,
                if (copied) LanguageUtils.getString(this@SongsPage, R.string.toast_file_copied)
                else LanguageUtils.getString(this@SongsPage, R.string.toast_file_copy_failed)
            )
            return
        }
        val path = intent.getStringExtra(StoragePaths.EXTRA_STORAGE_ROOT) ?: return
        if (path == StoragePaths.root()) return
        val success = StoragePaths.applyNewRoot(this, path)
        if (success) {
            ToastUtils.show(this@SongsPage,
                LanguageUtils.getString(this@SongsPage, R.string.toast_storage_switched, StoragePaths.root())
            )
        }
    }

    private fun showMaterialDialog(builder: AlertDialog.Builder): AlertDialog =
        DialogHelper.createStyledDialog(this, builder, makeMessageBoldItalic = true, overrideListViewItemColors = true)

    private fun showSimpleDialog(title: String, message: String, action: (() -> Unit)? = null) {
        val builder = AlertDialog.Builder(this, R.style.TransparentDialog)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(LanguageUtils.getString(this@SongsPage, R.string.btn_ok)) { _, _ -> action?.invoke() }
        showMaterialDialog(builder)
    }
    private fun showLongPressActionDialog(bean: MusicBean) {
        showMaterialDialog(
            AlertDialog.Builder(this, R.style.TransparentDialog)
                .setTitle(DataFileUtils.getDisplayName(bean.musicName))
                .setNeutralButton(LanguageUtils.getString(this@SongsPage, R.string.now_playing_share)) { _, _ ->
                    ShareHelper.shareMusic(this@SongsPage, bean)
                }
                .setNegativeButton(
                    LanguageUtils.getString(this@SongsPage, R.string.long_press_restore_original)
                ) { _, _ -> restoreOriginalName(bean) }
                .setPositiveButton(LanguageUtils.getString(this@SongsPage, R.string.rename_button)) { _, _ ->
                    showRenameDialog(bean)
                }
        )
    }

    private fun restoreOriginalName(bean: MusicBean) {
        val original = bean.musicName
        val removed = DataFileUtils.removeRenameEntry(original)
        if (removed) {
            onRenameMapChanged()
            ToastUtils.show(this@SongsPage, LanguageUtils.getString(this@SongsPage, R.string.restore_original_success))
        } else {
            ToastUtils.show(this@SongsPage, LanguageUtils.getString(this@SongsPage, R.string.restore_original_not_needed))
        }
    }

    /**
     * 重命名表变了之后，把所有"按展示名显示当前曲目"的地方刷一遍。
     *
     * 不能只在"改的这首正好在 [currentPlayPosition]"时才刷新：正在播放的那首可能
     * 根本不在本页列表里（从歌单点开的），而且**系统通知栏与锁屏**这一侧本地怎么刷
     * 都刷不到——它只能由服务重新推送。所以这里统一交给服务，由它按真实播放态重发，
     * 本页只负责列表文字与播放条标题。
     */
    private fun onRenameMapChanged() {
        musicAdapter.notifyDataSetChanged()
        playbackBar.refreshTitle()
        MusicPlayerService.refreshCurrentTrackInfo(this)
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun showRenameDialog(bean: MusicBean) {
        showMaterialDialog(
            AlertDialog.Builder(this, R.style.TransparentDialog)
                .setTitle(LanguageUtils.getString(this@SongsPage, R.string.rename_song_title))
                .setMessage(
                    LanguageUtils.getString(
                        this@SongsPage, R.string.rename_current_name,
                        DataFileUtils.getDisplayName(bean.musicName)
                    )
                )
                .setPositiveButton(LanguageUtils.getString(this@SongsPage, R.string.rename_button)) { _, _ ->
                    showRenameInputDialog(bean.musicName)
                }
                .setNegativeButton(LanguageUtils.getString(this@SongsPage, R.string.btn_cancel), null)
        )
    }

    private fun showRenameInputDialog(originalName: String) {
        val fontColor = FontUtils.color(this)
        val input = EditText(this).apply {
            setText(DataFileUtils.getDisplayName(originalName))
            setSelection(text.length)
            background = resources.getDrawable(R.drawable.edittext_bg, null)
            setTextColor(fontColor)
            setHintTextColor(Color.GRAY)
            setPadding(12, 12, 12, 12)
        }
        showMaterialDialog(
            AlertDialog.Builder(this, R.style.TransparentDialog)
                .setTitle(LanguageUtils.getString(this@SongsPage, R.string.rename_input_title))
                .setView(input)
                .setPositiveButton(LanguageUtils.getString(this@SongsPage, R.string.btn_ok)) { _, _ ->
                    val newName = input.text.toString().trim()
                    if (newName.isEmpty()) {
                        ToastUtils.show(this@SongsPage, LanguageUtils.getString(this@SongsPage, R.string.rename_empty_error))
                        return@setPositiveButton
                    }
                    if (ProtectedWords.KEYWORDS.any { originalName.contains(it) }) {
                        showSimpleDialog(
                            LanguageUtils.getString(this@SongsPage, R.string.delete_restricted_title),
                            LanguageUtils.getString(this@SongsPage, R.string.rename_restricted)
                        )
                        return@setPositiveButton
                    }
                    DataFileUtils.saveRenameEntry(originalName, newName)
                    onRenameMapChanged()
                    ToastUtils.show(this@SongsPage, LanguageUtils.getString(this@SongsPage, R.string.rename_success))
                }
                .setNegativeButton(LanguageUtils.getString(this@SongsPage, R.string.btn_cancel), null)
        )
    }

    private fun showDeleteSongDialog(bean: MusicBean) {
        val musicName = bean.musicName
        val displayName = DataFileUtils.getDisplayName(musicName)
        if (ProtectedWords.KEYWORDS.any { musicName.contains(it) }) {
            showSimpleDialog(
                LanguageUtils.getString(this@SongsPage, R.string.delete_restricted_title),
                LanguageUtils.getString(this@SongsPage, R.string.delete_restricted_message, displayName)
            )
            return
        }
        showMaterialDialog(
            AlertDialog.Builder(this, R.style.TransparentDialog)
                .setTitle(LanguageUtils.getString(this@SongsPage, R.string.delete_song_title))
                .setMessage(
                    LanguageUtils.getString(this@SongsPage, R.string.delete_history_message, displayName)
                )
                .setPositiveButton(LanguageUtils.getString(this@SongsPage, R.string.btn_ok)) { _, _ ->
                    executeDeleteMusic(bean)
                }
                .setNegativeButton(LanguageUtils.getString(this@SongsPage, R.string.btn_cancel), null)
        )
    }

    private fun executeDeleteMusic(bean: MusicBean) {
        val displayName = DataFileUtils.getDisplayName(bean.musicName)
        // 一次性把所有歌单里的这首删掉：走 update 的锁内读改写，避免与后台的
        // 拖拽落盘、其它页面的增删互相覆盖（旧写法读一次写一次，中间无保护）。
        // 所有歌单里都没有这首时返回 SKIP_WRITE：不产生无谓的整份重写，
        // 也避免在 Playlist.txt 恰好损坏（读到空表）时把空表落回去。
        val removeFromPlaylists = {
            PlaylistManager.update(this) { playlists ->
                var changed = false
                playlists.forEach { pl ->
                    if (pl.musicList.removeAll { m -> m.musicName == bean.musicName }) {
                        changed = true
                    }
                }
                if (changed) Unit else PlaylistManager.SKIP_WRITE
            }
        }
        if (bean.isBilibili) {
            bean.localPath?.let { File(it).delete() }
            bean.bvid?.let { removeBiliEntryFromHistory(it) }
            musicList.remove(bean)
            removeFromPlaylists()
            syncServiceMusicListAfterRemoval()
            if (MusicPlayerService.currentPlayingName == displayName) {
                sendServiceAction(MusicPlayerService.ACTION_STOP)
                refreshPlayerUIForStop()
            }
            musicAdapter.notifyDataSetChanged()
            ToastUtils.show(this@SongsPage, LanguageUtils.getString(this@SongsPage, R.string.delete_success, displayName))
            return
        }

        if (!DataFileUtils.saveDeletedMusicNameSafe(bean.musicName, this)) return
        musicList.remove(bean)
        removeFromPlaylists()

        syncServiceMusicListAfterRemoval()
        if (MusicPlayerService.currentPlayingName == displayName) {
            sendServiceAction(MusicPlayerService.ACTION_STOP)
            refreshPlayerUIForStop()
        }
        musicAdapter.notifyDataSetChanged()

        // 用户主动删歌：允许写成空列表，否则删掉最后一首会被守卫拦下、重启后又出现
        persistLocalMusicList(allowEmpty = true)

        ToastUtils.show(this@SongsPage, LanguageUtils.getString(this@SongsPage, R.string.delete_success, displayName))
    }

    /**
     * 从列表里删掉条目后，把新列表同步给播放服务。
     *
     * setQueue/syncQueue 内部都会拷贝一份列表（避免 UI 层与播放进度相互影响），
     * 所以页面上的 `musicList.remove(...)` 服务那边是看不到的。不同步的话，
     * 删掉正在播放的歌曲再按"下一首"，服务会拿着旧副本和过期下标继续解析。
     *
     * 这里必须用 [MusicPlayerService.setQueue]（强制替换）而不是 syncQueue：
     * 删歌时新列表里"正好没有"正在播放的那首歌，这正是用户想要的结果，
     * 不该被 syncQueue 的"缺歌就放弃同步"保护挡下来。
     */
    private fun syncServiceMusicListAfterRemoval() {
        MusicPlayerService.setQueue(musicList)
    }

    private fun removeBiliEntryFromHistory(bvid: String) {
        AppExecutors.io.execute {
            BiliHistoryHelper.removeByBvid(bvid)
        }
    }

    /**
     * 广播里只关心"列表怎么显示"这一件事：正在播放的是哪一首、要不要高亮/滚动。
     *
     * 播放条自身的按钮、进度、封面由 [PlaybackBar] 自己订阅同一份广播处理，
     * 两边订阅同一个 action 互不干扰，也不需要通过页面转发。
     */
    private inner class PlayStateReceiver : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != MusicPlayerService.BROADCAST_PLAY_STATE) return

            val musicName = intent.getStringExtra(MusicPlayerService.EXTRA_MUSIC_NAME)
            if (!musicName.isNullOrEmpty()) {
                val index = musicList.indexOfFirst { DataFileUtils.matchesName(it.musicName, musicName) }
                updateCurrentMusicInfo(musicName, index, notifyList = false)
                musicAdapter.notifyDataSetChanged()
            }
        }
    }
}
