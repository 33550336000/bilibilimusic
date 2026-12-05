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
import com.tilixibiesi.util.FontUtils
import com.tilixibiesi.util.PlayTimer
import com.tilixibiesi.util.ToastUtils

import android.app.Activity
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView

/**
 * 底部播放条的唯一实现，[com.tilixibiesi.ui.MainPagerActivity] 与
 * [com.tilixibiesi.ui.PlaylistDetailActivity] 共用。
 *
 * ## 为什么单独抽出来
 * 播放条原先直接长在 `SongsPage` 里，控件都是 `activity.findViewById` 拿的、
 * 逻辑也写在页面里，于是独立成一个 Activity 的歌单详情页想加播放条就只能再抄一份。
 * 现在控件绑定、广播接收、进度拖动、播放模式、封面同步、定时与详情弹窗，以及
 * 「正在播放」全屏页，全部收在这里。宿主只需要做两件事（见 [Host]）：告诉它
 * 现在播的是哪首歌、把播放条占掉的高度让给列表。
 *
 * ## 与播放服务的关系
 * 和以前一样：**不持有 MediaPlayer**，所有操作都是给 [MusicPlayerService] 发
 * `ACTION_*` 命令；状态则通过 [MusicPlayerService.BROADCAST_PLAY_STATE] 广播回来。
 * 界面上的"正在播放"可能比实际播放晚一个广播周期，这是有意的。
 */
class PlaybackBar(
    private val activity: Activity,
    private val host: Host,
    private val dialogFactory: (AlertDialog.Builder) -> AlertDialog
) {

    /**
     * 宿主（页面 / Activity）需要提供的几件事。播放条不依赖任何页面类型，
     * 所以这里只用这几个回调，不 import 具体页面。
     */
    interface Host {
        /** 当前应该显示在播放条上的歌曲；返回 null 表示没有正在播放的歌曲。 */
        fun resolveCurrentBean(): MusicBean?

        /**
         * 播放条可见性变化。
         *
         * 主界面把它同步给宿主的悬浮层（[com.tilixibiesi.ui.MainPagerActivity.setFloatingPlayerBarVisible]），
         * 歌单详情页直接控制自己的视图。
         */
        fun onBarVisibleChanged(visible: Boolean) {}

        /** 播放/暂停状态变化，宿主可以用它同步按钮之外的 UI（统计等）。 */
        fun onPlayingChanged(isPlaying: Boolean) {}

        /** 播放被彻底停止（不是暂停）：宿主该清掉列表里的"正在播放"高亮。 */
        fun onPlaybackStopped() {}

        /** 播放模式变化。 */
        fun onPlayModeChanged(mode: SpUtils.PlayMode) {}
    }

    companion object {
        private const val TAG = "PlaybackBar"

        private const val DEFAULT_SEEK_MAX = 100

        private val IC_PLAY = R.drawable.ic_media_play
        private val IC_PAUSE = R.drawable.ic_media_pause

        private val IC_MODE_SEQUENCE = R.drawable.ic_play_mode_sequence
        private val IC_MODE_RANDOM = R.drawable.ic_play_mode_random
        private val IC_MODE_SINGLE_LOOP = R.drawable.ic_play_mode_single_loop
    }

    /**
     * 播放条根视图。
     *
     * **不能在这里 findViewById**：歌单详情页的布局里没有播放条，是 [attachTo] 现
     * inflate 的；构造时就取会拿到 null 并直接崩溃。两个入口各自负责把 [root] 定下来：
     * - 主界面：[bind] 从布局里找现成的那一份
     * - 歌单详情页：[attachTo] inflate 后赋给它
     */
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

    private val songDetailDialogs = SongDetailDialogs(activity) { dialogFactory(it) }

    /**
     * 「正在播放」全屏页，由播放条统一持有。
     *
     * 放在这里而不是各个宿主里，是因为它需要的数据（曲目、进度、播放状态）正是
     * 播放条已经在消费的那份广播；放在宿主里就得再订阅一次广播、再同步一遍。
     */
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

    /**
     * 宿主没有现成播放条时用它：inflate 一份、按主界面同样的布局参数挂到 [host] 上，
     * 并把它下面的内容层交给液态玻璃当采样源。
     *
     * @param host 播放条的父容器（必须是 FrameLayout，才能吃到 `layout_gravity=bottom`）
     * @param backdrop 玻璃要采样的下层视图，通常是「背景 + 列表」那一层
     */
    fun attachTo(host: android.widget.FrameLayout, backdrop: View?) {
        if (::root.isInitialized) return
        val inflated = activity.layoutInflater
            .inflate(R.layout.layout_floating_player, host, false)
        (inflated as? LiquidGlassLayout)?.apply {
            backdropSource = backdrop
            glassEnabled = SpUtils.getLiquidGlassEnabled(activity)
            pressEnabled = true
        }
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

    /**
     * 绑定布局、装配监听并开始接收播放状态广播。
     *
     * 调用方必须已经 inflate 过 `layout_floating_player`（主界面由
     * [com.tilixibiesi.ui.MainPagerActivity] 加，歌单详情页用 `<include>`），
     * 否则这里 findViewById 会抛 NullPointerException——这是刻意的，缺布局是编码错误。
     */
    fun bind() {
        if (bound) return
        bound = true

        if (!::root.isInitialized) {
            root = activity.findViewById<View>(R.id.layout_player_control)
                ?: error("PlaybackBar.bind() 前必须先 attachTo() 或在布局里提供 layout_floating_player")
        }
        rebindViews()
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

    private fun registerReceiver() {
        if (receiverRegistered) return
        val filter = IntentFilter(MusicPlayerService.BROADCAST_PLAY_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(playStateReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            activity.registerReceiver(playStateReceiver, filter)
        }
        receiverRegistered = true
    }

    /**
     * 注销广播、取消定时、关闭弹窗、释放正在播放页。宿主销毁时必须调用，否则会泄漏。
     *
     * 从未 [bind] 过（例如页面还没建出来就被销毁）时直接返回：此时既没有注册广播，
     * 也不该为了取消一个从没启动过的定时器而白建一个对象。
     */
    fun release() {
        if (!bound) return
        songDetailDialogs.dismiss()
        playTimer.cancel()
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

    /**
     * 按服务当前的静态状态刷一遍播放条。
     *
     * 主界面页面重建、从别的 Activity 返回时用它恢复显示；不依赖有没有广播到达。
     */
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
        setVisible(true)
        seekBar.visibility = View.VISIBLE
        sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
    }

    /** 用户刚点了某首歌：先本地把标题和封面填上，不等广播回来。 */
    fun onTrackSelected(bean: MusicBean) {
        tvTitle.text = DataFileUtils.getDisplayName(bean.musicName)
        syncCover(bean)
        setVisible(true)
        seekBar.visibility = View.VISIBLE
        updatePlayPauseButton(true)
        resetSeekBar()
    }

    /**
     * 重命名/恢复原名后刷一次标题与封面。
     *
     * 服务那边广播回来的仍是同一个展示名（改名映射是本地文件），
     * 所以这里要主动重新解析一次宿主当前的曲目。
     */
    fun refreshTitle() {
        val bean = host.resolveCurrentBean()
        tvTitle.text = bean?.let { DataFileUtils.getDisplayName(it.musicName) }.orEmpty()
        syncCover(bean)
    }

    /** 没有正在播放的歌曲时把播放条恢复成空闲态。 */
    fun resetForStop() {        updatePlayPauseButton(false)
        tvTitle.text = ""
        BiliCoverLoader.loadForBean(ivCover, null)
        setVisible(true)
        seekBar.visibility = View.GONE
        resetSeekBar()
    }

    fun currentMode(): SpUtils.PlayMode = currentPlayMode

    /**
     * 打开「正在播放」全屏页。
     *
     * 返回手势由 [NowPlayingPage.show] 自己注册的预测性返回回调消费，
     * 宿主不需要再注册，否则一次返回会被处理两遍。
     */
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

    /** 正在播放页是否盖在最上层。宿主的滑动手势要据此避让，别把背后的页面划走。 */
    fun isNowPlayingVisible(): Boolean = nowPlayingPage?.isVisible == true

    fun onConfigurationChanged() {
        nowPlayingPage?.onConfigurationChanged()
    }

    /**
     * "正在播放"页的三个回调直接转成服务命令。
     *
     * 上一首/下一首刻意走 [MusicPlayerService.ACTION_PREV] / `ACTION_NEXT` 而不是
     * 宿主列表下标：用户可能是从歌单里点开的歌，此时"下一首"应该是歌单里的下一首，
     * 而不是主界面歌曲库里的下一首。服务那边现在维护的是真正的播放队列。
     */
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

    fun requestProgress() {
        sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
    }

    fun isPlayingNow(): Boolean = isPlaying

    fun hasValidDurationNow(): Boolean = hasValidDuration

    private fun handlePlayStateBroadcast(intent: Intent) {
        if (intent.hasExtra(MusicPlayerService.EXTRA_IS_PLAYING)) {
            val playing = intent.getBooleanExtra(MusicPlayerService.EXTRA_IS_PLAYING, false)
            updatePlayPauseButton(playing)
            // 服务停止时会发一条 musicName 为空的广播；此时列表里的"正在播放"
            // 高亮必须一起清掉，否则那首歌会一直保持播放中的颜色。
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
            host.onPlayModeChanged(currentPlayMode)
        }

        if (intent.hasExtra(MusicPlayerService.EXTRA_CURRENT_POSITION)) {
            updateSeekBarState(
                intent.getIntExtra(MusicPlayerService.EXTRA_CURRENT_POSITION, 0),
                intent.getIntExtra(MusicPlayerService.EXTRA_DURATION, 0)
            )
        }

        syncNowPlayingPage(intent, musicName)
    }

    /**
     * 把广播里那一帧的数据喂给正在播放页。
     *
     * 曲目对象优先问宿主（它知道自己的列表里是哪一条），找不到再回落到服务记下的
     * 那一首——"只在某个歌单里存在"的歌曲走的就是这条回落路径。
     */
    private fun syncNowPlayingPage(intent: Intent, musicName: String?) {
        val page = nowPlayingPage ?: return
        if (!musicName.isNullOrEmpty()) {
            val bean = host.resolveCurrentBean()?.takeIf {
                DataFileUtils.getDisplayName(it.musicName) == musicName
            }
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
        // 按广播里的曲目名解析封面。以前直接问宿主"现在播哪首"，可广播到达时
        // 服务侧的 currentPlayingName 与宿主列表可能还没对齐，拿回的是上一首，
        // 于是出现"歌名换了、封面没换"，退回上一页又变回去。
        syncCover(beanByDisplayName(musicName))
        setVisible(true)
        seekBar.visibility = View.VISIBLE
        isUserSeeking = false
        if (nameChanged) {
            resetSeekBar()
            sendAction(MusicPlayerService.ACTION_REQUEST_PROGRESS)
        }
    }

    private fun updatePlayModeIcon() {
        val iconRes = when (currentPlayMode) {
            SpUtils.PlayMode.SEQUENCE -> IC_MODE_SEQUENCE
            SpUtils.PlayMode.RANDOM -> IC_MODE_RANDOM
            SpUtils.PlayMode.SINGLE_LOOP -> IC_MODE_SINGLE_LOOP
        }
        btnPlayMode.setImageResource(iconRes)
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
        host.onPlayModeChanged(currentPlayMode)
        val modeName = when (currentPlayMode) {
            SpUtils.PlayMode.SEQUENCE -> LanguageUtils.getString(activity, R.string.mode_sequence)
            SpUtils.PlayMode.RANDOM -> LanguageUtils.getString(activity, R.string.mode_random)
            SpUtils.PlayMode.SINGLE_LOOP -> LanguageUtils.getString(activity, R.string.mode_single_loop)
        }
        ToastUtils.show(activity, modeName)
    }

    private fun updatePlayPauseButton(playing: Boolean) {
        isPlaying = playing
        btnPlayPause.setImageResource(if (playing) IC_PAUSE else IC_PLAY)
    }

    private fun resetSeekBar() {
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
            // 新歌还没 prepare 完时 duration 为 0，这时**必须**把 max 清掉。
            // 否则进度条仍按上一首的时长（可能 6 分钟）显示，用户拖出来的目标值
            // 会超过新歌实际时长，服务端 seek 被丢弃，看起来就是"被拉回 0 秒"。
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

    /**
     * 同步封面。曲目解析交给宿主——主界面要能在自己的列表里找，
     * 歌单详情页只看自己的歌单，两边的"当前曲目"来源不同。
     */
    private fun syncCover() = syncCover(host.resolveCurrentBean())

    /**
     * 按展示名找曲目：先看宿主的列表，再回落到服务记住的那一首。
     *
     * 歌单详情页的列表里可能没有这首歌（用户从别的歌单点进来的），所以必须有回落。
     */
    private fun beanByDisplayName(displayName: String): MusicBean? {
        host.resolveCurrentBean()
            ?.takeIf { DataFileUtils.getDisplayName(it.musicName) == displayName }
            ?.let { return it }
        return MusicPlayerService.currentPlayingBeanForUi()
            ?.takeIf { DataFileUtils.getDisplayName(it.musicName) == displayName }
    }

    /**
     * 按指定曲目同步封面。
     *
     * [onTrackSelected] 必须走这个重载：用户点歌那一刻服务还没处理完命令，
     * `MusicPlayerService.currentPlayingName` 仍是上一首，靠 host 反查只会拿回旧曲目，
     * 结果就是"歌名换了、封面没换"。
     */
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

    private fun sendAction(action: String, vararg extras: Pair<String, Any>) {
        val intent = Intent(activity, MusicPlayerService::class.java).apply {
            this.action = action
            extras.forEach { (key, value) -> putExtraSafely(this, key, value) }
        }
        activity.startService(intent)
    }

    private fun putExtraSafely(intent: Intent, key: String, value: Any) {
        when (value) {
            is Boolean -> intent.putExtra(key, value)
            is Int -> intent.putExtra(key, value)
            is Long -> intent.putExtra(key, value)
            is Float -> intent.putExtra(key, value)
            is String -> intent.putExtra(key, value)
            else -> AppLog.d(
                TAG,
                "sendAction 不支持参数类型 ${value.javaClass.simpleName}（key=$key），该参数已丢弃"
            )
        }
    }
}
