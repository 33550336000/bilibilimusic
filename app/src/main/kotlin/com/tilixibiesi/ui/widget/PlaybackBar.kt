package com.tilixibiesi.ui.widget

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliCoverLoader
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.ui.NowPlayingPage
import com.tilixibiesi.ui.SongDetailDialogs
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.BroadcastReceiverCompat
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.MusicServiceCommands
import com.tilixibiesi.util.PlayTimer
import com.tilixibiesi.util.ToastUtils
import com.tilixibiesi.util.TvCompat

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.view.KeyEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView

/**
 * 底部播放条的唯一实现，[com.tilixibiesi.ui.MainPagerActivity] 与
 * [com.tilixibiesi.ui.PlaylistDetailActivity] 共用；宿主只需提供 [Host] 并让出高度。
 * 不持有 MediaPlayer：命令经 `ACTION_*` 发给 [MusicPlayerService]，状态由
 * [MusicPlayerService.BROADCAST_PLAY_STATE] 广播回传，UI 可能晚一个广播周期。
 */
class PlaybackBar(
    private val activity: Activity,
    private val host: Host,
    /** 只负责展示对话框；返回值不对外暴露，避免调用点产生未使用噪音。 */
    private val dialogFactory: (AlertDialog.Builder) -> Unit
) {

    /** 宿主须提供的回调；不依赖具体页面类型，避免 import 页面。 */
    interface Host {
        /** 当前应该显示在播放条上的歌曲；返回 null 表示没有正在播放的歌曲。 */
        fun resolveCurrentBean(): MusicBean?

        /** 播放条可见性变化：主界面同步悬浮层，歌单详情页控制自己的视图。 */
        fun onBarVisibleChanged(visible: Boolean) {}

        /** 播放/暂停状态变化，宿主可以用它同步按钮之外的 UI（统计等）。 */
        fun onPlayingChanged(isPlaying: Boolean) {}

        /** 播放被彻底停止（不是暂停）：宿主该清掉列表里的"正在播放"高亮。 */
        fun onPlaybackStopped() {}
    }

    companion object {
        private const val TAG = "PlaybackBar"

        private const val DEFAULT_SEEK_MAX = 100

        private val IC_PLAY = R.drawable.ic_media_play
        private val IC_PAUSE = R.drawable.ic_media_pause

        private val IC_MODE_SEQUENCE = R.drawable.ic_play_mode_sequence
        private val IC_MODE_RANDOM = R.drawable.ic_play_mode_random
        private val IC_MODE_SINGLE_LOOP = R.drawable.ic_play_mode_single_loop

        /**
         * 配成播放条统一的玻璃外观：开关开且设备支持（Android 12+）才启用，否则退回半透明卡片底并关闭自适应。
         * @param backdrop 采样源；null 时保留 [LiquidGlassLayout.backdropSource]，不覆盖宿主设定。
         */
        fun configureGlass(view: LiquidGlassLayout, backdrop: View?) {
            val enabled =
                SpUtils.getLiquidGlassEnabled(view.context) && LiquidGlassLayout.isAvailable()
            view.backdropSource = backdrop ?: view.backdropSource
            view.applyGlassStyle(
                enabled = enabled,
                backdrop = null,
                overlay = null,
                style = GLASS_STYLE
            )
            view.refreshContentTint()
        }

        /** 播放条统一的玻璃外观：胶囊圆角、默认模糊、按背景明暗映射文字/图标。 */
        private val GLASS_STYLE = GlassStyle(
            cornerDp = 999f,
            blurDp = 12f,
            adaptiveContent = true
        )
    }

    /** 播放条根视图：由 [bind]（找现成布局）或 [attachTo]（inflate）赋值，不能在构造时 findViewById。 */
    lateinit var root: View
        private set

    private lateinit var tvTitle: TextView
    private lateinit var ivCover: ImageView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var btnPrev: ImageButton
    private lateinit var btnNext: ImageButton
    private lateinit var btnPlayMode: ImageButton
    private lateinit var btnTimer: ImageButton
    private lateinit var btnDetail: Button
    private lateinit var seekBar: SeekBar

    private val songDetailDialogs = SongDetailDialogs(activity) {
        val dialog = DialogHelper.createStyledDialog(activity, it)
        dialog
    }

    /** 「正在播放」全屏页，由本类统一持有并复用播放条已消费的广播，避免宿主重复订阅。 */
    private var nowPlayingPage: NowPlayingPage? = null
    private var syncedBean: MusicBean? = null

    private val playTimer by lazy {
        PlayTimer(activity) {
            sendAction(MusicPlayerService.ACTION_STOP)
            resetForStop()
        }
    }

    private var isPlaying = false
    private var currentPlayMode: SpUtils.PlayMode = SpUtils.PlayMode.SINGLE_LOOP
    private var hasValidDuration = false
    private var isUserSeeking = false
    private var bound = false
    private var receiverRegistered = false

    private val playStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action != MusicPlayerService.BROADCAST_PLAY_STATE) return
            handlePlayStateBroadcast(intent)
        }
    }

    /** inflate 播放条并挂到 [host]（须为 FrameLayout 以生效 `layout_gravity=bottom`），[backdrop] 交给玻璃采样。 */
    fun attachTo(host: android.widget.FrameLayout, backdrop: View?) {
        if (::root.isInitialized) return
        val inflated = activity.layoutInflater
            .inflate(R.layout.layout_floating_player, host, false)
        (inflated as? LiquidGlassLayout)?.let { configureGlass(it, backdrop) }
        host.addView(inflated)
        root = inflated
        rebindViews()
    }

    private fun rebindViews() {
        tvTitle = root.findViewById(R.id.tv_current_music)
        ivCover = root.findViewById(R.id.iv_control_cover)
        btnPlayPause = root.findViewById(R.id.btn_play_pause)
        btnPrev = root.findViewById(R.id.btn_prev)
        btnNext = root.findViewById(R.id.btn_next)
        btnPlayMode = root.findViewById(R.id.btn_play_mode)
        btnTimer = root.findViewById(R.id.btn_timer)
        btnDetail = root.findViewById(R.id.btn_detail)
        seekBar = root.findViewById(R.id.seekbar_progress)
    }

    /** 绑定控件、装配监听并注册广播；调用方须已 inflate `layout_floating_player`，否则抛 NPE（编码错误）。 */
    fun bind() {
        if (bound) return
        bound = true

        if (!::root.isInitialized) {
            root = activity.findViewById<View>(R.id.layout_player_control)
                ?: error("PlaybackBar.bind() 前必须先 attachTo() 或在布局里提供 layout_floating_player")
        }
        rebindViews()
        (root as? LiquidGlassLayout)?.let { glass ->
            // 保留宿主设好的采样源（主界面 contentLayer / 歌单详情页 detail_content）。
            configureGlass(glass, glass.backdropSource)
            glass.onBackdropLumaChanged = { luma -> updateSeekBarTint(luma) }
            updateSeekBarTint(glass.backdropLuma)
            glass.refreshContentTint()
        }
        ivCover.clipToOutline = true
        btnDetail.text = LanguageUtils.getString(activity, R.string.detail)
        btnDetail.setOnClickListener { songDetailDialogs.showDetailDialog() }
        btnTimer.setOnClickListener { showTimerDialog() }

        currentPlayMode = SpUtils.PlayMode.values()[SpUtils.getPlayMode(activity)]
        updatePlayModeIcon()

        seekBar.visibility = View.VISIBLE
        seekBar.max = DEFAULT_SEEK_MAX
        seekBar.progress = 0
        seekBar.progressDrawable =
            activity.resources.getDrawable(R.drawable.floating_seekbar_track, null)
        seekBar.thumb = activity.resources.getDrawable(R.drawable.floating_seekbar_thumb, null)
            // 刚换过 progressDrawable/thumb，按当前亮度再应用一次配色。
        (root as? LiquidGlassLayout)?.let { updateSeekBarTint(it.backdropLuma) }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = false
                if (!hasValidDuration) {
                    ToastUtils.show(activity, LanguageUtils.getString(activity, R.string.seek_not_available))
                    return
                }
                val targetMs = seekBar?.progress ?: 0
                sendAction(
                    MusicPlayerService.ACTION_SEEK,
                    MusicPlayerService.EXTRA_SEEK_POSITION to targetMs
                )
                sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
            }
        })

        // 键盘/遥控器焦点落在进度条上：上下键离开到同栏按钮；左右键由本类接管（不让 SeekBar 自行处理），
        // 按当前进度计算目标值并在抬起/超时后提交 ACTION_SEEK —— API21 的 SeekBar 方向键不会触发 onStopTrackingTouch，
        // 且其内部步长与广播回写会相互覆盖，必须自己维护待提交目标。
        seekBar.setOnKeyListener { _, keyCode, event ->
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                    finishKeySeek()
                    val target = btnPlayPause.takeIf { it.isFocusable && it.visibility == View.VISIBLE }
                        ?: btnPrev.takeIf { it.isFocusable && it.visibility == View.VISIBLE }
                        ?: btnDetail.takeIf { it.isFocusable && it.visibility == View.VISIBLE }
                        ?: return@setOnKeyListener false
                    TvCompat.requestFocusCompat(target)
                    true
                }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (event.action == KeyEvent.ACTION_DOWN) {
                        adjustSeekByKey(if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1)
                        true
                    } else if (event.action == KeyEvent.ACTION_UP) {
                        finishKeySeek()
                        true
                    } else true
                }
                else -> false
            }
        }

        btnPlayPause.setOnClickListener { togglePlayPause() }
        btnPrev.setOnClickListener { playPrev() }
        btnNext.setOnClickListener { playNext() }
        btnPlayMode.setOnClickListener { switchPlayMode() }

        root.isFocusable = true
        root.isFocusableInTouchMode = true
        root.setOnClickListener { openNowPlaying() }
        tvTitle.setOnClickListener { openNowPlaying() }

        registerReceiver()
        setVisible(true)
    }

    /** 开关切换后刷新外观：主界面设置变更与歌单详情页 [com.tilixibiesi.ui.PlaylistDetailActivity.onResume] 调用。 */
    fun applyGlassStyle() {
        if (!::root.isInitialized) return
        val glass = root as? LiquidGlassLayout ?: return
        configureGlass(glass, glass.backdropSource)
        updateSeekBarTint(glass.backdropLuma)
    }

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(MusicPlayerService.BROADCAST_PLAY_STATE)
        BroadcastReceiverCompat.registerExported(activity, playStateReceiver, filter)
        receiverRegistered = true
    }

    /** 宿主销毁时调用：注销广播、取消定时、关闭弹窗与全屏页；未 [bind] 过时直接返回。 */
    fun release() {
        if (!bound) return
        cancelKeySeek()
        songDetailDialogs.dismiss()
        playTimer.cancel(notify = false)
        nowPlayingPage?.release()
        nowPlayingPage = null
        syncedBean = null
        if (receiverRegistered) {
            runCatching { activity.unregisterReceiver(playStateReceiver) }
                .onFailure { AppLog.d(TAG, "注销播放条广播失败，可能已注销") }
            receiverRegistered = false
        }
    }

    fun setVisible(visible: Boolean) {
        val currentlyVisible = root.visibility == View.VISIBLE
        if (currentlyVisible != visible) {
            root.visibility = if (visible) View.VISIBLE else View.GONE
        }
        host.onBarVisibleChanged(visible)
    }

    /** 显示播放条与进度条；三处调用点共用，避免漏写。 */
    private fun showWithProgress() {
        setVisible(true)
        seekBar.visibility = View.VISIBLE
    }

    /** 按服务静态状态恢复显示（页面重建、从其他 Activity 返回），不依赖广播到达。 */
    fun refreshState() {
        val playingName = MusicPlayerService.currentPlayingName
        if (playingName == null) {
            resetForStop()
            return
        }
        isPlaying = MusicPlayerService.isPlaying
        tvTitle.text = playingName
        syncCover()
        updatePlayPauseButton(isPlaying)
        showWithProgress()
        sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
        refreshGlassContent()
    }

    /** 用户刚点了某首歌：先本地把标题和封面填上，不等广播回来。 */
    fun onTrackSelected(bean: MusicBean) {
        tvTitle.text = DataFileUtils.getDisplayName(bean.musicName)
        syncCover(bean)
        showWithProgress()
        updatePlayPauseButton(true)
        resetSeekBar()
        refreshGlassContent()
    }

    /** 重命名后先本地刷新标题与封面避免闪烁；曲目走 [beanByDisplayName] 匹配，不用宿主下标。 */
    fun refreshTitle() {
        val playingName = MusicPlayerService.currentPlayingName
        val bean = playingName?.let { beanByDisplayName(it) } ?: host.resolveCurrentBean()
        tvTitle.text = playingName
            ?: bean?.let { DataFileUtils.getDisplayName(it.musicName) }
            ?: ""
        syncCover(bean)
        refreshGlassContent()
    }

    /** 没有正在播放的歌曲时把播放条恢复成空闲态。 */
    fun resetForStop() {
        updatePlayPauseButton(false)
        tvTitle.text = ""
        BiliCoverLoader.loadForBean(ivCover, null)
        setVisible(true)
        cancelKeySeek()
        seekBar.visibility = View.GONE
        resetSeekBar()
        refreshGlassContent()
    }

    /** 打开「正在播放」全屏页；返回手势由 [NowPlayingPage.show] 注册的回调消费，宿主勿重复注册。 */
    fun openNowPlaying() {
        val bean = host.resolveCurrentBean() ?: return
        val page = nowPlayingPage ?: NowPlayingPage(activity, object : NowPlayingPage.Commands {
            override fun onPlayPause() = togglePlayPause()
            override fun onPrev() = playPrev()
            override fun onNext() = playNext()
            override fun onSeek(positionMs: Int) = seekTo(positionMs)
        }).also { nowPlayingPage = it }
        syncedBean = bean
        page.updateTrack(bean)
        page.show()
        requestProgress()
    }

    /** 宿主在返回键处理里调用；返回 true 表示这次返回被正在播放页消费了。 */
    fun handleNowPlayingBack(): Boolean = nowPlayingPage?.handleBack() == true

    /** 「正在播放」全屏页是否正在显示；宿主据此屏蔽后台页面的 D-pad 导航。 */
    fun isNowPlayingVisible(): Boolean = nowPlayingPage?.isVisible == true

    fun onConfigurationChanged() {
        nowPlayingPage?.onConfigurationChanged()
    }

    /** 上下首走服务 [MusicPlayerService.ACTION_PREV] / `ACTION_NEXT` 的播放队列，不走宿主列表下标。 */
    fun togglePlayPause() {
        if (isPlaying) {
            sendAction(MusicPlayerService.ACTION_PAUSE)
            updatePlayPauseButton(false)
        } else {
            if (MusicPlayerService.currentPlayingName != null) {
                sendAction(MusicPlayerService.ACTION_PLAY)
                updatePlayPauseButton(true)
            } else {
                ToastUtils.show(
                    activity,
                    LanguageUtils.getString(activity, R.string.select_song_first)
                )
            }
        }
    }

    fun playPrev() {
        if (MusicPlayerService.currentPlayingName == null) return
        sendAction(MusicPlayerService.ACTION_PREV)
    }

    fun playNext() {
        if (MusicPlayerService.currentPlayingName == null) return
        sendAction(MusicPlayerService.ACTION_NEXT)
    }

    fun seekTo(positionMs: Int) {
        sendAction(
            MusicPlayerService.ACTION_SEEK,
            MusicPlayerService.EXTRA_SEEK_POSITION to positionMs
        )
        sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
    }

    private fun requestProgress() {
        sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
    }

    private fun handlePlayStateBroadcast(intent: Intent) {
        if (intent.hasExtra(MusicPlayerService.EXTRA_IS_PLAYING)) {
            val playing = intent.getBooleanExtra(MusicPlayerService.EXTRA_IS_PLAYING, false)
            updatePlayPauseButton(playing)
            // 停止广播的 musicName 为空，须同步清掉列表里的「正在播放」高亮。
            if (!playing && intent.getStringExtra(MusicPlayerService.EXTRA_MUSIC_NAME).isNullOrEmpty()) {
                host.onPlaybackStopped()
            }
            host.onPlayingChanged(playing)
        }

        val musicName = intent.getStringExtra(MusicPlayerService.EXTRA_MUSIC_NAME)
        if (!musicName.isNullOrEmpty()) {
            updateCurrentMusicInfo(musicName)
        }

        if (intent.hasExtra(MusicPlayerService.EXTRA_PLAY_MODE)) {
            currentPlayMode = SpUtils.PlayMode.values()[
                intent.getIntExtra(MusicPlayerService.EXTRA_PLAY_MODE, 0)
            ]
            updatePlayModeIcon()
        }

        if (intent.hasExtra(MusicPlayerService.EXTRA_CURRENT_POSITION)) {
            updateSeekBarState(
                intent.getIntExtra(MusicPlayerService.EXTRA_CURRENT_POSITION, 0),
                intent.getIntExtra(MusicPlayerService.EXTRA_DURATION, 0)
            )
        }

        syncNowPlayingPage(intent, musicName)
    }

    /** 把广播帧喂给正在播放页：曲目优先问宿主，找不到回落到服务记住的那一首。 */
    private fun syncNowPlayingPage(intent: Intent, musicName: String?) {
        val page = nowPlayingPage ?: return
        if (!musicName.isNullOrEmpty()) {
            val bean = host.resolveCurrentBean()
                ?.takeIf { DataFileUtils.matchesName(it.musicName, musicName) }
            if (bean != null && bean !== syncedBean) {
                syncedBean = bean
                page.updateTrack(bean)
            }
        }
        page.updateProgress(
            positionMs = intent.takeIf {
                it.hasExtra(MusicPlayerService.EXTRA_CURRENT_POSITION)
            }?.getIntExtra(MusicPlayerService.EXTRA_CURRENT_POSITION, 0),
            durationMs = intent.takeIf {
                it.hasExtra(MusicPlayerService.EXTRA_DURATION)
            }?.getIntExtra(MusicPlayerService.EXTRA_DURATION, 0),
            isPlaying = intent.takeIf {
                it.hasExtra(MusicPlayerService.EXTRA_IS_PLAYING)
            }?.getBooleanExtra(MusicPlayerService.EXTRA_IS_PLAYING, false)
                ?: MusicPlayerService.isPlaying
        )
    }

    private fun updateCurrentMusicInfo(musicName: String) {
        val nameChanged =
            DataFileUtils.getDisplayName(musicName) != tvTitle.text.toString()
        tvTitle.text = DataFileUtils.getDisplayName(musicName)
        // 按广播里的曲目名解析封面，此时服务侧 currentPlayingName 与宿主列表未必已对齐。
        syncCover(beanByDisplayName(musicName))
        showWithProgress()
        if (nameChanged) {
            cancelKeySeek()
            resetSeekBar()
            sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
            // 仅名字真变了才通知玻璃重采，避免进度广播每帧整树重采样。
            refreshGlassContent()
        }
    }

    private fun updatePlayModeIcon() {
        val iconRes = when (currentPlayMode) {
            SpUtils.PlayMode.SEQUENCE -> IC_MODE_SEQUENCE
            SpUtils.PlayMode.RANDOM -> IC_MODE_RANDOM
            SpUtils.PlayMode.SINGLE_LOOP -> IC_MODE_SINGLE_LOOP
        }
        btnPlayMode.setImageResource(iconRes)
        refreshGlassContent()
    }

    private fun switchPlayMode() {
        val nextModeOrdinal = (currentPlayMode.ordinal + 1) % SpUtils.PlayMode.values().size
        currentPlayMode = SpUtils.PlayMode.values()[nextModeOrdinal]
        SpUtils.savePlayMode(activity, currentPlayMode.ordinal)
        sendAction(
            MusicPlayerService.ACTION_SWITCH_MODE,
            MusicPlayerService.EXTRA_MODE to currentPlayMode.ordinal
        )
        updatePlayModeIcon()
        val modeName = when (currentPlayMode) {
            SpUtils.PlayMode.SEQUENCE -> LanguageUtils.getString(activity, R.string.mode_sequence)
            SpUtils.PlayMode.RANDOM -> LanguageUtils.getString(activity, R.string.mode_random)
            SpUtils.PlayMode.SINGLE_LOOP -> LanguageUtils.getString(activity, R.string.mode_single_loop)
        }
        ToastUtils.show(activity, modeName)
    }

    private fun updatePlayPauseButton(playing: Boolean) {
        val changed = isPlaying != playing
        isPlaying = playing
        btnPlayPause.setImageResource(if (playing) IC_PAUSE else IC_PLAY)
        // 进度广播每帧带播放状态，状态没变就不重采。
        if (changed) refreshGlassContent()
    }

    /** 内容变化时刷新文字/图标自适应并通知玻璃重采；进度广播不调用，见 [updateSeekBarTint]。 */
    private fun refreshGlassContent() {
        if (::root.isInitialized) {
            (root as? LiquidGlassLayout)?.refreshContentTint()
        }
        LiquidGlassLayout.notifyContentChanged()
    }

    /** 按玻璃背景亮度给进度条配色；未采到首帧亮度时按暗底兜底。 */
    private fun updateSeekBarTint(luma: Float) {
        if (!::seekBar.isInitialized) return
        val glass = if (::root.isInitialized) root as? LiquidGlassLayout else null
        val dark = if (glass != null && !glass.hasSampledBackdrop) {
            true
        } else {
            luma < GlassContentTint.DARK_LUMA_THRESHOLD
        }
        val progressColor = if (dark) 0xE6FFFFFF.toInt() else 0xCC16181D.toInt()
        val backgroundColors = if (dark) 0x40FFFFFF else 0x33000000
        val thumbColor = if (dark) 0xFFFFFFFF.toInt() else 0xFF16181D.toInt()
        seekBar.progressTintList = ColorStateList.valueOf(progressColor)
        seekBar.progressBackgroundTintList = ColorStateList.valueOf(backgroundColors)
        seekBar.thumbTintList = ColorStateList.valueOf(thumbColor)
    }

    private val keySeekHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val keySeekCommitRunnable = Runnable { finishKeySeek() }

    /** 方向键调进度期间维护的待提交目标（毫秒）；-1 表示当前没有待提交的键盘调进度。 */
    private var pendingKeySeekMs = -1

    /** 按左右键把进度移动一档；先更新本地进度并记录待提交目标，抬起/超时后统一发 ACTION_SEEK。 */
    private fun adjustSeekByKey(direction: Int) {
        if (!hasValidDuration || seekBar.max <= 0) {
            ToastUtils.show(activity, LanguageUtils.getString(activity, R.string.seek_not_available))
            return
        }
        val step = (seekBar.max / 20).coerceAtLeast(1000)
        val base = if (pendingKeySeekMs >= 0) pendingKeySeekMs else seekBar.progress
        val target = (base + direction * step).coerceIn(0, seekBar.max)
        pendingKeySeekMs = target
        // 调进度期间压住进度广播回写，否则服务端旧位置会把本地刚调的目标盖回去。
        isUserSeeking = true
        seekBar.progress = target
        keySeekHandler.removeCallbacks(keySeekCommitRunnable)
        keySeekHandler.postDelayed(keySeekCommitRunnable, 500L)
    }

    /** 提交键盘调进度的目标位置并恢复广播回写。 */
    private fun finishKeySeek() {
        keySeekHandler.removeCallbacks(keySeekCommitRunnable)
        val targetMs = pendingKeySeekMs
        pendingKeySeekMs = -1
        if (targetMs < 0) return
        isUserSeeking = false
        sendAction(
            MusicPlayerService.ACTION_SEEK,
            MusicPlayerService.EXTRA_SEEK_POSITION to targetMs
        )
        sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
    }

    /** 清掉尚未提交的键盘调进度（切歌/停止/销毁时必须丢弃，避免把旧曲目目标 seek 到新曲目上）。 */
    private fun cancelKeySeek() {
        keySeekHandler.removeCallbacks(keySeekCommitRunnable)
        pendingKeySeekMs = -1
        isUserSeeking = false
    }

    private fun resetSeekBar() {
        cancelKeySeek()
        hasValidDuration = false
        seekBar.max = DEFAULT_SEEK_MAX
        seekBar.progress = 0
        seekBar.isEnabled = false
    }

    private fun updateSeekBarState(current: Int, duration: Int) {
        if (duration > 0) {
            seekBar.max = duration
            seekBar.isEnabled = true
            hasValidDuration = true
        } else {
            // duration 为 0 时必须清掉 max，否则会沿用上一首时长导致 seek 越界被丢弃。
            if (hasValidDuration) {
                hasValidDuration = false
                seekBar.max = DEFAULT_SEEK_MAX
                seekBar.isEnabled = false
            }
            if (!isUserSeeking) seekBar.progress = 0
            return
        }
        if (!isUserSeeking) {
            seekBar.progress = current.coerceIn(0, seekBar.max)
        }
    }

    /** 同步封面；曲目解析交给宿主（主界面与歌单详情页的当前曲目来源不同）。 */
    private fun syncCover() = syncCover(host.resolveCurrentBean())

    /** 按展示名找曲目：先问宿主，再回落服务；匹配同时接受展示名与原始名（见 [DataFileUtils.matchesName]）。 */
    private fun beanByDisplayName(displayName: String): MusicBean? {
        fun MusicBean.matches(): Boolean = DataFileUtils.matchesName(musicName, displayName)

        host.resolveCurrentBean()?.takeIf { it.matches() }?.let { return it }
        return MusicPlayerService.currentPlayingBeanForUi()?.takeIf { it.matches() }
    }

    /** 按指定曲目同步封面；[onTrackSelected] 必须走此重载，此时服务侧 currentPlayingName 仍是上一首。 */
    private fun syncCover(bean: MusicBean?) {
        if (ivCover.tag == bean) return
        BiliCoverLoader.loadForBean(ivCover, bean, BiliCoverLoader.THUMBNAIL_WIDTH)
    }

    private fun showTimerDialog() {
        val dialogView = activity.layoutInflater.inflate(R.layout.dialog_timer, null)
        val etHour = dialogView.findViewById<EditText>(R.id.et_hour)
        val etMinute = dialogView.findViewById<EditText>(R.id.et_minute)
        val etSecond = dialogView.findViewById<EditText>(R.id.et_second)
        val fontColor = FontUtils.color(activity)
        val hintColor = FontUtils.dimmed(activity)
        listOf(etHour, etMinute, etSecond).forEach { input ->
            input.setTextColor(fontColor)
            input.setHintTextColor(hintColor)
        }
        dialogFactory(
            AlertDialog.Builder(activity, R.style.TransparentDialog)
                .setTitle(LanguageUtils.getString(activity, R.string.timer))
                .setView(dialogView)
                .setPositiveButton(LanguageUtils.getString(activity, R.string.btn_ok)) { _, _ ->
                    val hour = etHour.text.toString().toIntOrNull() ?: 0
                    val minute = etMinute.text.toString().toIntOrNull() ?: 0
                    val second = etSecond.text.toString().toIntOrNull() ?: 0
                    val totalSeconds = hour * 3600 + minute * 60 + second
                    if (totalSeconds <= 0) {
                        ToastUtils.show(
                            activity,
                            LanguageUtils.getString(activity, R.string.timer_zero_error)
                        )
                        return@setPositiveButton
                    }
                    playTimer.start(totalSeconds)
                }
                .setNegativeButton(LanguageUtils.getString(activity, R.string.btn_cancel), null)
                .setNeutralButton(LanguageUtils.getString(activity, R.string.timer_cancel_btn)) { _, _ ->
                    playTimer.cancel()
                }
        )
    }

    private fun sendAction(action: String, vararg extras: Pair<String, Any>) =
        MusicServiceCommands.send(activity, action, *extras)
}
