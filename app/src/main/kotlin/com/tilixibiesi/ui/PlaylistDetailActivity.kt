package com.tilixibiesi.ui
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.R
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.PlaylistManager
import com.tilixibiesi.data.ProtectedWords
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.model.PlaylistBean
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.ui.adapter.MusicAdapter
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.ui.widget.PlaybackBar
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.BackgroundHelper
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.PredictiveBack
import com.tilixibiesi.util.ShareHelper
import com.tilixibiesi.util.WindowUtils

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.*
import android.view.MotionEvent
import android.widget.*

import java.io.File
import java.util.Collections
/**
 * 单个歌单的详情页：查看/排序/移除其中的歌曲。
 *
 * 与 [MusicPlayerService] 的交互方式和主界面一致——把列表推给服务，然后发
 * `ACTION_PLAY`；底部播放条与主界面共用同一个 [PlaybackBar] 实现。
 *
 * **注意**：这里推给服务的只是"本次要播放的队列"（[MusicPlayerService.setQueue]），
 * 不要把它写回 `music.txt`。`music.txt` 是主界面「歌曲」页的歌曲库，歌单只是它
 * 上面的一层组织方式；往那里写歌单，会让用户播一首歌就丢掉整个歌曲库。
 */
class PlaylistDetailActivity : BaseActivity() {
    private lateinit var lvMusic: ListView
    private lateinit var musicAdapter: MusicAdapter
    private lateinit var musicList: MutableList<MusicBean>
    private var playlistId: String? = null
    private lateinit var bgHost: View
    private var allMusicList: List<MusicBean> = emptyList()
    private lateinit var etSearch: EditText
    private val filteredMusicList = mutableListOf<MusicBean>()

    private var pendingSubPlaylistId: String? = null

    /**
     * 底部播放条。与主界面共用 [PlaybackBar]，因此控件绑定、广播订阅、进度拖动、
     * 定时与详情弹窗都不需要在这里再写一遍。
     */
    private val playbackBar: PlaybackBar by lazy {
        PlaybackBar(this, playbackBarHost) { builder ->
            DialogHelper.createStyledDialog(this, builder)
        }
    }

    private val playbackBarHost = object : PlaybackBar.Host {
        // 必须显式写成 this@PlaylistDetailActivity：不限定接收者时会递归到本方法自身
        override fun resolveCurrentBean(): MusicBean? = this@PlaylistDetailActivity.resolveCurrentBean()

        override fun onBarVisibleChanged(visible: Boolean) {
            if (visible) applyPlayerBarInset() else clearPlayerBarInset()
        }
    }

    private var listBottomInset = 0

    private var isDragging = false
    private var dragImageView: ImageView? = null
    private var dragPosition = -1
    private var dragItemView: View? = null
    private var itemHeight = 0
    private var lastSwappedPosition = -1

    companion object {
        private const val REQUEST_SELECT_MUSIC = 1001
        private const val TAG = "PlaylistDetail"

        /** 与 [PlaylistPage] 约定的歌单 id 传参键。 */
        const val EXTRA_PLAYLIST_ID = "playlist_id"

        /**
         * 在歌单树里按 id 查找（递归子歌单）。
         *
         * 放在 companion 里而不是实例方法：拖拽收尾的落盘任务在 io 线程跑，
         * 它需要这个查找，写成实例方法就会把整个 Activity 一起捕获进后台任务。
         */
        private fun findPlaylistById(list: List<PlaylistBean>, id: String): PlaylistBean? {
            for (pl in list) {
                if (pl.id == id) return pl
                val found = findPlaylistById(pl.subPlaylists, id)
                if (found != null) return found
            }
            return null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playlist_detail)
        setFullScreen()

        // 背景要挂在 detail_content 上：播放条的液态玻璃采样源就是它，
        // 挂到外层 detail_bg_host 会导致采样层里没有背景图，玻璃只剩列表文字。
        bgHost = findViewById(R.id.detail_content)
        lvMusic = findViewById(R.id.lv_music_detail)
        etSearch = findViewById(R.id.et_search)
        etSearch.setTextColor(FontUtils.color(this))
        etSearch.setHintTextColor(FontUtils.dimmed(this))
        val lvSubPlaylist = findViewById<ListView>(R.id.lv_sub_playlist)
        val btnAddPlaylist = findViewById<ImageButton>(R.id.btn_add_playlist)
        btnAddPlaylist.setOnClickListener { showCreateSubPlaylistDialog() }

        playlistId = intent.getStringExtra(EXTRA_PLAYLIST_ID)
        refreshMusicList()

        // 播放条的父容器必须是外层的 detail_bg_host，采样源才是内层的 detail_content。
        // 这两者一旦搞混（把播放条挂进自己的采样源里），玻璃就会把播放条自己也画一遍，
        // 表现为按钮/文字出现一层模糊重影。
        playbackBar.attachTo(
            findViewById(R.id.detail_bg_host),
            findViewById(R.id.detail_content)
        )
        playbackBar.bind()

        applyBackground()

        musicAdapter = MusicAdapter(this, filteredMusicList).apply {
            showDeleteButton = true
            showMoveButton = true
            onMoveClickListener = object : MusicAdapter.OnMoveClickListener {
                override fun onMoveClick(position: Int, musicBean: MusicBean) {
                    showLongPressActionDialog(musicBean)
                }
            }
        }
        lvMusic.adapter = musicAdapter

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterMusicInPlaylist(s.toString())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        lvMusic.onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
            val musicBean = filteredMusicList.getOrNull(position) ?: return@OnItemClickListener
            val realPos = musicList.indexOf(musicBean)
            if (realPos == -1) return@OnItemClickListener
            checkLocalFileForBean(musicBean)
            MusicPlayerService.setQueue(musicList)
            val intent = Intent(this@PlaylistDetailActivity, MusicPlayerService::class.java).apply {
                action = MusicPlayerService.ACTION_PLAY
                putExtra(MusicPlayerService.EXTRA_POSITION, realPos)
                putExtra(MusicPlayerService.EXTRA_TOGGLE_IF_CURRENT, true)
            }
            startService(intent)
            // 本页不持有进度状态，点歌后先让播放条把标题/封面换成这一首，
            // 之后再靠广播把播放状态和进度补齐。
            playbackBar.onTrackSelected(musicBean)
        }

        lvMusic.setOnItemLongClickListener { _, view, position, _ ->
            if (position >= 0 && position < filteredMusicList.size) {
                startDrag(view, position)
            }
            true
        }

        musicAdapter.onDeleteClickListener = object : MusicAdapter.OnDeleteClickListener {
            override fun onDeleteClick(position: Int, musicBean: MusicBean) {
                confirmRemoveFromPlaylist(musicBean)
            }
        }
    }

    /**
     * `launchMode="singleTask"` 会复用本 Activity：从当前歌单再点进子歌单时，
     * 系统不会新建实例，而是把 Intent 打到这里。不处理的话点进去还停在原歌单。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val newId = intent.getStringExtra(EXTRA_PLAYLIST_ID) ?: return
        if (newId == playlistId) return
        playlistId = newId
        etSearch.text.clear()
        refreshMusicList()
        playbackBar.refreshState()
    }

    private fun startDrag(itemView: View, position: Int) {
        if (etSearch.text.isNotEmpty()) {
            etSearch.text.clear()
            filterMusicInPlaylist("")
            val bean = filteredMusicList.getOrNull(position) ?: return
            val newPos = filteredMusicList.indexOf(bean)
            if (newPos == -1) return
            val newView = getViewByPosition(newPos) ?: return
            startDrag(newView, newPos)
            return
        }

        val bitmap = Bitmap.createBitmap(itemView.width, itemView.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        itemView.draw(canvas)

        val decorView = window.decorView as FrameLayout
        dragImageView = ImageView(this).apply {
            setImageBitmap(bitmap)
            alpha = 0.5f
            val lp = FrameLayout.LayoutParams(itemView.width, itemView.height)
            val loc = IntArray(2)
            itemView.getLocationOnScreen(loc)
            lp.leftMargin = loc[0]
            lp.topMargin = loc[1]
            decorView.addView(this, lp)
        }

        dragItemView = itemView
        itemView.visibility = View.INVISIBLE
        dragPosition = position
        lastSwappedPosition = position
        isDragging = true
        itemHeight = itemView.height
    }

    private fun getViewByPosition(pos: Int): View? {
        val firstPos = lvMusic.firstVisiblePosition
        val index = pos - firstPos
        return if (index in 0 until lvMusic.childCount) lvMusic.getChildAt(index) else null
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (isDragging) {
            when (ev.action) {
                MotionEvent.ACTION_MOVE -> {
                    moveDrag(ev.rawX, ev.rawY)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    stopDrag()
                    return true
                }
            }
        }
        // 本页不再响应左右滑动返回：滑动手势一律交给子视图，
        // 避免误触把整个歌单页划走（拖拽排序仍由上面的 isDragging 分支处理）。
        return super.dispatchTouchEvent(ev)
    }

    private fun moveDrag(rawX: Float, rawY: Float) {
        dragImageView?.let { img ->
            val lp = img.layoutParams as FrameLayout.LayoutParams
            lp.leftMargin = 0
            lp.topMargin = (rawY - itemHeight / 2).toInt()
            img.layoutParams = lp
        }

        val listLoc = IntArray(2)
        lvMusic.getLocationOnScreen(listLoc)
        val listTop = listLoc[1]
        val listBottom = listTop + lvMusic.height
        val scrollThreshold = 200
        val scrollSpeed = 30

        if (rawY < listTop + scrollThreshold) {
            if (lvMusic.firstVisiblePosition > 0) {
                lvMusic.smoothScrollBy(-scrollSpeed, 0)
            }
        } else if (rawY > listBottom - scrollThreshold) {
            if (lvMusic.lastVisiblePosition < filteredMusicList.size - 1) {
                lvMusic.smoothScrollBy(scrollSpeed, 0)
            }
        }

        val targetPos = lvMusic.pointToPosition(0, (rawY - listTop).toInt())
        if (targetPos != -1 && targetPos != lastSwappedPosition && targetPos != dragPosition) {
            Collections.swap(filteredMusicList, dragPosition, targetPos)
            Collections.swap(musicList, dragPosition, targetPos)
            musicAdapter.notifyDataSetChanged()
            lastSwappedPosition = targetPos
            dragPosition = targetPos
            dragItemView?.visibility = View.VISIBLE
            dragItemView = getViewByPosition(dragPosition)
            dragItemView?.visibility = View.INVISIBLE
        }
    }

    private fun stopDrag() {
        dragImageView?.let { (window.decorView as FrameLayout).removeView(it) }
        dragImageView = null
        dragItemView?.visibility = View.VISIBLE
        dragItemView = null
        isDragging = false
        dragPosition = -1
        lastSwappedPosition = -1

        val currentPlaylistId = playlistId ?: return
        // 拖拽收尾要整份重写 Playlist.txt：读盘 + 全量 JSON 序列化 + 原子写，
        // 三样都是磁盘操作，而松手的那一刻正是动画收尾的关键帧。这里在调用线程只取
        // 一份内存快照，读-改-写整段丢给 io 线程；UI 立即用快照刷新，不等落盘。
        // 快照是不可变 List，后台线程不会与主线程同时遍历 musicList。
        // 后台任务只捕获 id、快照和 applicationContext，不把 Activity 带进去。
        //
        // 必须走 PlaylistManager.update：它内部加的锁与主线程的删除/添加/重命名
        // 共用同一把，否则这个后台写会用旧快照覆盖用户在那之后做的改动。
        val reordered = musicList.toList()
        val appContext = applicationContext
        AppExecutors.io.execute {
            PlaylistManager.update(appContext) { allPlaylists ->
                val targetPlaylist = findPlaylistById(allPlaylists, currentPlaylistId)
                    ?: return@update PlaylistManager.SKIP_WRITE
                targetPlaylist.musicList.clear()
                targetPlaylist.musicList.addAll(reordered)
            }
        }
        allMusicList = reordered
        musicAdapter.notifyDataSetChanged()
    }

    private fun filterMusicInPlaylist(keyword: String) {
        filteredMusicList.clear()
        if (keyword.isEmpty()) {
            filteredMusicList.addAll(allMusicList)
        } else {
            val lowerKeyword = keyword.lowercase()
            for (bean in allMusicList) {
                if (DataFileUtils.getDisplayName(bean.musicName).lowercase().contains(lowerKeyword)) {
                    filteredMusicList.add(bean)
                }
            }
        }
        musicAdapter.notifyDataSetChanged()
    }

    private fun showLongPressActionDialog(musicBean: MusicBean) {
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(DataFileUtils.getDisplayName(musicBean.musicName))
                .setNeutralButton(R.string.now_playing_share) { _, _ ->
                    ShareHelper.shareMusic(this@PlaylistDetailActivity, musicBean)
                }
                .setNegativeButton(R.string.rename_button) { _, _ -> showRenameDialog(musicBean) }
                .setPositiveButton(R.string.remove) { _, _ -> confirmRemoveFromPlaylist(musicBean) }
        )
    }

    /**
     * 用一份"已经读过盘的歌单快照"刷新本页，[playlists] 为 null 时自己读一次。
     *
     * 之所以允许外部传快照进来：[onResume] 必须先读一次判断"有没有变化"，
     * 若变化再让本方法自己读一次，同一次 onResume 就会解析两遍整份 Playlist.txt。
     * 由调用方读一次、把结果传进来，就只剩一次解析。
     */
    private fun refreshMusicList(playlists: List<PlaylistBean>? = null) {
        val snapshot = playlists ?: PlaylistManager.getPlaylists(this)
        val currentPlaylist = playlistId?.let { findPlaylistById(snapshot, it) }
        musicList = currentPlaylist?.musicList?.toMutableList() ?: mutableListOf()
        DataFileUtils.removeInvisible(musicList)

        allMusicList = musicList.toList()
        filteredMusicList.clear()
        filteredMusicList.addAll(musicList)
        if (::musicAdapter.isInitialized) {
            musicAdapter.notifyDataSetChanged()
        }
        refreshSubPlaylists(snapshot)
        LiquidGlassLayout.notifyContentChanged()
    }

    private fun refreshSubPlaylists(playlists: List<PlaylistBean>? = null) {
        val lvSubPlaylist = findViewById<ListView>(R.id.lv_sub_playlist)
        val subPlaylists: List<PlaylistBean> = playlistId?.let { id ->
            val snapshot = playlists ?: PlaylistManager.getPlaylists(this)
            findPlaylistById(snapshot, id)?.subPlaylists
        } ?: emptyList()
        if (subPlaylists.isEmpty()) {
            lvSubPlaylist.visibility = View.GONE
        } else {
            lvSubPlaylist.visibility = View.VISIBLE
            lvSubPlaylist.adapter = SubPlaylistAdapter(this, subPlaylists)
            lvSubPlaylist.post { fitSubPlaylistHeight(lvSubPlaylist) }
        }
    }

    private fun fitSubPlaylistHeight(listView: ListView) {
        val adapter = listView.adapter ?: return
        if (adapter.count == 0) return

        val maxHeight = (resources.displayMetrics.heightPixels * 0.5f).toInt()
        var total = 0
        var item = 0
        val widthSpec = View.MeasureSpec.makeMeasureSpec(
            listView.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels,
            View.MeasureSpec.AT_MOST
        )
        while (item < adapter.count) {
            val child = adapter.getView(item, null, listView)
            child.measure(widthSpec, View.MeasureSpec.UNSPECIFIED)
            total += child.measuredHeight
            if (total >= maxHeight) {
                total = maxHeight
                break
            }
            item++
        }
        if (item >= adapter.count) {
            total += listView.dividerHeight * (adapter.count - 1)
            total += listView.paddingTop + listView.paddingBottom
        }

        val lp = listView.layoutParams
        if (lp != null && lp.height != total) {
            lp.height = total
            listView.layoutParams = lp
        }
    }

    private fun confirmRemoveFromPlaylist(musicBean: MusicBean) {
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.delete_song_title)
                .setMessage(LanguageUtils.getString(this@PlaylistDetailActivity, R.string.remove_from_playlist_message, DataFileUtils.getDisplayName(musicBean.musicName)))
                .setPositiveButton(R.string.delete) { _, _ ->
                    val targetId = playlistId ?: return@setPositiveButton
                    PlaylistManager.removeMusicFromPlaylist(this, targetId, musicBean)
                    refreshMusicList()
                    Toast.makeText(this, R.string.removed_from_playlist, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(R.string.btn_cancel, null)
        )
    }

    private fun showRenameDialog(musicBean: MusicBean) {
        val original = musicBean.musicName
        val currentDisplay = DataFileUtils.getDisplayName(original)
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.rename_song_title)
                .setMessage(LanguageUtils.getString(this@PlaylistDetailActivity, R.string.rename_current_name, currentDisplay))
                .setPositiveButton(R.string.rename_button) { _, _ -> showRenameInputDialog(original) }
                .setNegativeButton(R.string.btn_cancel, null)
        )
    }

    private fun showRenameInputDialog(originalName: String) {
        val input = EditText(this).apply {
            setText(DataFileUtils.getDisplayName(originalName))
            setSelection(text.length)
            setTextColor(FontUtils.color(this@PlaylistDetailActivity))
            setHintTextColor(FontUtils.dimmed(this@PlaylistDetailActivity))
            background = resources.getDrawable(R.drawable.edittext_bg, null)
        }
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.rename_input_title)
                .setView(input)
                .setPositiveButton(R.string.btn_ok) { _, _ ->
                    val newName = input.text.toString().trim()
                    if (newName.isEmpty()) {
                        Toast.makeText(this, R.string.rename_empty_error, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    for (keyword in ProtectedWords.KEYWORDS) {
                        if (originalName.contains(keyword)) {
                            showMaterialDialog(
                                AlertDialog.Builder(this)
                                    .setTitle(R.string.delete_restricted_title)
                                    .setMessage(LanguageUtils.getString(this@PlaylistDetailActivity, R.string.rename_restricted_message, DataFileUtils.getDisplayName(originalName)))
                                    .setPositiveButton(R.string.btn_ok, null)
                            )
                            return@setPositiveButton
                        }
                    }
                    DataFileUtils.saveRenameEntry(originalName, newName)
                    // 本页列表 + 播放条标题，以及**服务侧**的通知栏/锁屏元数据。
                    // 后者只能由服务重新推送：界面这边怎么刷都刷不到系统通知栏。
                    musicAdapter.notifyDataSetChanged()
                    playbackBar.refreshTitle()
                    MusicPlayerService.refreshCurrentTrackInfo(this)
                    Toast.makeText(this, R.string.rename_success, Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton(R.string.btn_cancel, null)
        )
    }
    private fun showCreateSubPlaylistDialog() {
        val input = EditText(this).apply {
            hint = LanguageUtils.getString(this@PlaylistDetailActivity, R.string.sub_playlist_name_hint)
            setTextColor(FontUtils.color(this@PlaylistDetailActivity))
            setHintTextColor(FontUtils.dimmed(this@PlaylistDetailActivity))
            background = resources.getDrawable(R.drawable.edittext_bg, null)
        }
        showMaterialDialog(
            AlertDialog.Builder(this)
                .setTitle(R.string.create_sub_playlist_title)
                .setView(input)
                .setPositiveButton(R.string.create) { _, _ ->
                    val name = input.text.toString().trim()
                    if (name.isEmpty()) {
                        Toast.makeText(this, R.string.rename_empty_error, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    val parentId = playlistId ?: run {
                        Toast.makeText(this, R.string.playlist_info_error, Toast.LENGTH_SHORT).show()
                        return@setPositiveButton
                    }
                    PlaylistManager.addSubPlaylist(this, parentId, name)
                    Toast.makeText(this, LanguageUtils.getString(this@PlaylistDetailActivity, R.string.sub_playlist_created, name), Toast.LENGTH_SHORT).show()
                    refreshSubPlaylists()
                }
                .setNegativeButton(R.string.btn_cancel, null)
        )
    }
    private fun setFullScreen() {
            WindowUtils.setFullScreen(this)
    }

    private fun checkLocalFileForBean(bean: MusicBean) {
        val musicDir = AppPaths.musicDir()
        if (!musicDir.exists()) return
        val localFile = File(musicDir, bean.musicName)
        if (localFile.exists()) {
            bean.isDownloaded = true
            bean.localPath = localFile.absolutePath
        }
    }

    internal fun applyBackground(landscape: Boolean? = null) {
        val alphaPercent = SpUtils.getBackgroundAlpha(this)
        BackgroundHelper.applyBackground(this, bgHost, alphaPercent, landscape)
        // 背景更换后通知玻璃重新采样
        LiquidGlassLayout.notifyContentChanged()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_SELECT_MUSIC && resultCode == RESULT_OK && data != null) {
            val selectedMusic = SelectMusicActivity.readSelectedMusic(data)
            val targetSubPlaylist = pendingSubPlaylistId
            if (selectedMusic.isNotEmpty() && targetSubPlaylist != null) {
                for (music in selectedMusic) {
                    PlaylistManager.addMusicToPlaylist(this, targetSubPlaylist, music)
                }
                refreshMusicList()
                Toast.makeText(this, LanguageUtils.getString(this@PlaylistDetailActivity, R.string.songs_added_format, selectedMusic.size), Toast.LENGTH_SHORT).show()
            }
            pendingSubPlaylistId = null
        }
    }
    override fun onResume() {
        super.onResume()
        // 与 MainPagerActivity 保持一致：每次获得焦点都重设一次全屏。
        // 系统在窗口重新应用 insets 之后才会正常派发返回手势的进度帧，
        // 主界面因此在预热之后就连播放页的预测性返回也正常，而本页只在
        // onCreate 设过一次，于是播放页始终拿不到进度帧。
        setFullScreen()
        // 只有数据真的变了才重建列表：从"正在播放"页返回时歌单内容通常一成不变，
        // 而 refreshMusicList 会重建子歌单 adapter 并触发 fitSubPlaylistHeight 的
        // 逐行测量，每次都跑一遍会明显卡顿。
        //
        // 这里的判定与刷新**共用同一次读盘**：改造前 playlistContentChanged() 读一次
        // Playlist.txt、确认变化后 refreshMusicList() 再读一次，每次 onResume 至少
        // 全量解析两遍。现在只读一次，读到的快照直接喂给刷新。
        //
        // 拖拽落盘还没完成时不能比对：PlaylistManager.getPlaylists 会拿锁排队，
        // 所以这里读到的**必然**是落盘之后的内容，不会再出现"用旧快照把刚拖好的
        // 顺序刷回原样"。这正是 getPlaylists 也要加锁的原因。
        val playlists = PlaylistManager.getPlaylists(this)
        if (playlistContentChanged(playlists)) refreshMusicList(playlists)
        playbackBar.refreshState()
        // 设置页切换「液态玻璃」开关后返回本页，播放条也要跟上新配置。
        playbackBar.applyGlassStyle()
        applyBackground()
        BackgroundHelper.setActive(bgHost, true)
        LiquidGlassLayout.notifyContentChanged()
    }

    /**
     * 歌单内容有没有变化（与当前内存里的列表比对）。
     *
     * 失焦期间用户可能通过"添加歌曲"返回本页，那种情况必须重建；
     * 只是去看了眼正在播放页就没必要。
     *
     * [playlists] 是本轮已经读过盘的快照，调用方传进来即可避免重复解析 Playlist.txt。
     */
    private fun playlistContentChanged(playlists: List<PlaylistBean>? = null): Boolean {
        if (!::musicAdapter.isInitialized) return true
        val snapshot = playlists ?: PlaylistManager.getPlaylists(this)
        val current = playlistId?.let { findPlaylistById(snapshot, it) } ?: return false
        val loaded = current.musicList.toMutableList()
        DataFileUtils.removeInvisible(loaded)
        if (loaded.size != allMusicList.size) return true
        return loaded.indices.any { loaded[it].musicName != allMusicList[it].musicName }
    }

    /**
     * 清单里给本页加了 `configChanges`（与主界面一致，避免旋转重建时打断播放条），
     * 所以旋转不会走 onCreate，需要在这里自己把依赖尺寸的东西重新算一遍。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyBackground(BackgroundHelper.isLandscapeFromOrientation(newConfig.orientation))
        playbackBar.onConfigurationChanged()
        (playbackBar.root as? LiquidGlassLayout)?.invalidateBackdrop()
        LiquidGlassLayout.notifyContentChanged()
        findViewById<View>(R.id.detail_content)?.forceLayout()
        bgHost.forceLayout()
        findViewById<View>(R.id.detail_bg_host)?.forceLayout()
    }

    override fun onPause() {
        super.onPause()
        // 拖拽中按返回/被系统回收时，ACTION_UP 不会再来：不主动收尾会留下
        // 挂在 decorView 上的 ImageView（连带一张 Bitmap），原行也永久 INVISIBLE。
        // 只在真的在拖拽时才走完整收尾——stopDrag 会重写整份歌单，不能无条件调。
        if (isDragging) stopDrag()
        BackgroundHelper.setActive(bgHost, false)
    }

    /**
     * 返回手势的兜底路径（仅 30~32 会走到）。
     *
     * 33+ 的预测性返回由 [PlaybackBar] 里的 [com.tilixibiesi.ui.NowPlayingPage]
     * 自己注册的 [PredictiveBack.TAG_NOW_PLAYING] 回调处理——它在本页"
     * 正在播放"浮层可见时 `onInvoke` 消费掉手势，不可见时那个回调自己会
     * `unregister`，于是手势自然落到系统默认行为（退出本页）。
     *
     * 这里**不要再注册新的 PRIORITY_DEFAULT 回调**：同一个 dispatcher 上挂两个
     * 默认优先级回调会互相截断，表现为返回手势既不关浮层也不退页面，
     * 预测性返回的进度动画也会消失。
     */
    @Deprecated("Deprecated in Java")
    @Suppress("DEPRECATION", "GestureBackNavigation")
    override fun onBackPressed() {
        if (playbackBar.handleNowPlayingBack()) return
        super.onBackPressed()
    }

    override fun onDestroy() {
        // 不要在这里 clearAll：那会把播放条里 NowPlayingPage 注册的回调一起清掉。
        // 本页自己不注册任何预测性返回回调（见 onBackPressed 的说明）。
        if (isDragging) stopDrag()
        playbackBar.release()
        BackgroundHelper.release(bgHost)
        super.onDestroy()
    }

    /**
     * 播放条遮住的底部区域要让出来，否则列表最后几首会被挡住。
     *
     * 与 [MainPagerActivity.applyPlayerBarInsetTo] 同样的做法：给可滚动内容加
     * bottom padding 并关掉 clipToPadding，让滚动内容可以滑到播放条下面。
     */
    private fun applyPlayerBarInset() {
        val bar = playbackBar.root
        bar.post {
            val margin = (bar.layoutParams as? ViewGroup.MarginLayoutParams)?.bottomMargin ?: 0
            val inset = bar.height + margin
            if (listBottomInset == inset) return@post
            listBottomInset = inset
            lvMusic.setPadding(
                lvMusic.paddingLeft,
                lvMusic.paddingTop,
                lvMusic.paddingRight,
                inset
            )
            lvMusic.clipToPadding = false
        }
    }

    private fun clearPlayerBarInset() {
        if (listBottomInset == 0) return
        listBottomInset = 0
        lvMusic.setPadding(lvMusic.paddingLeft, lvMusic.paddingTop, lvMusic.paddingRight, 0)
    }

    private fun resolveCurrentBean(): MusicBean? {
        val playingName = MusicPlayerService.currentPlayingName ?: return null
        val hit = musicList.firstOrNull { DataFileUtils.matchesName(it.musicName, playingName) }
        return hit ?: MusicPlayerService.currentPlayingBeanForUi()
            ?.takeIf { DataFileUtils.matchesName(it.musicName, playingName) }
    }

    private fun showMaterialDialog(builder: AlertDialog.Builder): AlertDialog {
        return DialogHelper.createStyledDialog(this, builder)
    }

    class ViewHolder(val tvName: TextView, val btnAdd: ImageButton)
    inner class SubPlaylistAdapter(
        private val context: android.content.Context,
        private val list: List<PlaylistBean>
    ) : BaseAdapter() {

        private val inflater = LayoutInflater.from(context)

        override fun getCount(): Int = list.size
        override fun getItem(pos: Int): Any = list[pos]
        override fun getItemId(pos: Int): Long = pos.toLong()

        override fun getView(pos: Int, convertView: View?, parent: ViewGroup): View {
            var view = convertView
            val holder: ViewHolder
            if (view == null) {
                view = inflater.inflate(R.layout.item_playlist, parent, false)
                holder = ViewHolder(
                    tvName = view.findViewById(R.id.tv_playlist_name),
                    btnAdd = view.findViewById(R.id.btn_add_to_playlist)
                )
                view.tag = holder
            } else {
                holder = view.tag as ViewHolder
            }

            val sub = list[pos]
            holder.tvName.text = LanguageUtils.getString(context, R.string.playlist_item_format, sub.name, sub.musicList.size)

            holder.tvName.setTextColor(FontUtils.color(context))
            holder.tvName.textSize = (SpUtils.getFontSize(context) + 2).toFloat()

            view!!.setOnClickListener {
                // singleTask 下同一时刻只保留一个详情页实例，子歌单复用当前实例，
                // 由 onNewIntent 换掉内容；否则子歌单会叠在父歌单之上退不回去。
                val intent = Intent(context, PlaylistDetailActivity::class.java)
                intent.putExtra(EXTRA_PLAYLIST_ID, sub.id)
                startActivity(intent)
            }

            view.setOnLongClickListener {
                showSubPlaylistOptionsDialog(sub)
                true
            }

            holder.btnAdd.setOnClickListener {
                pendingSubPlaylistId = sub.id
                val intent = Intent(context, SelectMusicActivity::class.java)
                intent.putExtra(SelectMusicActivity.EXTRA_PLAYLIST_ID, sub.id)
                startActivityForResult(intent, REQUEST_SELECT_MUSIC)
            }

            return view
        }

        private fun showSubPlaylistOptionsDialog(sub: PlaylistBean) {
            this@PlaylistDetailActivity.showMaterialDialog(
                AlertDialog.Builder(context)
                    .setTitle(sub.name)
                    .setItems(arrayOf(
                        LanguageUtils.getString(this@PlaylistDetailActivity, R.string.now_playing_share),
                        LanguageUtils.getString(this@PlaylistDetailActivity, R.string.sub_playlist_delete),
                        LanguageUtils.getString(this@PlaylistDetailActivity, R.string.rename_button)
                    )) { _, which ->
                        when (which) {
                            0 -> ShareHelper.sharePlaylist(this@PlaylistDetailActivity, sub)
                            1 -> showSubPlaylistDeleteConfirm(sub)
                            else -> showSubPlaylistRenameDialog(sub)
                        }
                    }
            )
        }

        private fun showSubPlaylistDeleteConfirm(sub: PlaylistBean) {
            this@PlaylistDetailActivity.showMaterialDialog(
                AlertDialog.Builder(context)
                    .setTitle(R.string.sub_playlist_delete)
                    .setMessage(LanguageUtils.getString(this@PlaylistDetailActivity, R.string.sub_playlist_delete_message, sub.name))
                    .setPositiveButton(R.string.delete) { _, _ ->
                        val parentId = playlistId ?: return@setPositiveButton
                        // 走 update 的锁内读改写：与后台的拖拽落盘、其它页面的
                        // 增删共用同一把锁，避免用旧快照覆盖掉别人的改动。
                        PlaylistManager.update(context) { allPlaylists ->
                            val parent = findPlaylistById(allPlaylists, parentId)
                                ?: return@update PlaylistManager.SKIP_WRITE
                            parent.subPlaylists.removeAll { it.id == sub.id }
                        }

                        refreshSubPlaylists()
                        Toast.makeText(context, R.string.sub_playlist_deleted, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
            )
        }

        private fun showSubPlaylistRenameDialog(sub: PlaylistBean) {
            val input = EditText(this@PlaylistDetailActivity).apply {
                setText(sub.name)
                setSelection(text.length)
                setTextColor(FontUtils.color(this@PlaylistDetailActivity))
                setHintTextColor(FontUtils.dimmed(this@PlaylistDetailActivity))
                background = resources.getDrawable(R.drawable.edittext_bg, null)
            }
            this@PlaylistDetailActivity.showMaterialDialog(
                AlertDialog.Builder(context)
                    .setTitle(R.string.rename_playlist_title)
                    .setView(input)
                    .setPositiveButton(R.string.btn_ok) { _, _ ->
                        val newName = input.text.toString().trim()
                        if (newName.isEmpty()) {
                            Toast.makeText(context, R.string.rename_empty_error, Toast.LENGTH_SHORT).show()
                            return@setPositiveButton
                        }

                        val parentId = playlistId ?: return@setPositiveButton
                        // 同上：锁内读改写，避免与拖拽落盘/其它修改互相覆盖。
                        PlaylistManager.update(context) { allPlaylists ->
                            val parent = findPlaylistById(allPlaylists, parentId)
                                ?: return@update PlaylistManager.SKIP_WRITE
                            val target = parent.subPlaylists.find { it.id == sub.id }
                                ?: return@update PlaylistManager.SKIP_WRITE
                            target.name = newName
                        }

                        refreshSubPlaylists()
                        Toast.makeText(context, R.string.rename_success, Toast.LENGTH_SHORT).show()
                    }
                    .setNegativeButton(R.string.btn_cancel, null)
            )
        }
    }
}
