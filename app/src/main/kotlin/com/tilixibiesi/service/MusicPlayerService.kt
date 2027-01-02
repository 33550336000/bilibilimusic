package com.tilixibiesi.service

import com.tilixibiesi.util.MusicServiceCommands
import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliHistoryHelper
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.service.playback.BiliUrlResolver
import com.tilixibiesi.service.playback.FocusController
import com.tilixibiesi.service.playback.MediaDurationProbe
import com.tilixibiesi.service.playback.MediaPlayerHolder
import com.tilixibiesi.service.playback.NotificationPresenter
import com.tilixibiesi.service.playback.Lyrics
import com.tilixibiesi.service.playback.PlaybackDuration
import com.tilixibiesi.service.playback.PlaybackResolver
import com.tilixibiesi.service.playback.PlayQueue
import com.tilixibiesi.service.playback.ProgressTicker
import com.tilixibiesi.service.playback.PlaybackSession
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AudioFocusController
import com.tilixibiesi.util.CacheManager
import com.tilixibiesi.util.MediaSessionCallback
import com.tilixibiesi.util.MediaSessionManager
import com.tilixibiesi.util.NotificationHelper
import com.tilixibiesi.util.PlatformCompat
import com.tilixibiesi.util.PlaybackStatsWriter
import com.tilixibiesi.util.bestEffort

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.widget.Toast

import java.io.File

/**
 * 音乐播放服务：命令总线 + 生命周期编排。
 *
 * 分层：可变状态与代际号在 [PlaybackSession]，播放器持有在 [MediaPlayerHolder]，
 * 队列与推进在 [PlayQueue]，地址解析与失败推进在 [PlaybackResolver]，
 * 焦点策略在 [FocusController]，通知栏与前台服务在 [NotificationPresenter]。
 *
 * 通信模型：无 bindService；控件、通知、耳机按键、开机自启均通过
 * `startService(Intent(action=...))` 发命令，统一在 [onStartCommand] 分发，
 * UI 发命令出口为 [com.tilixibiesi.util.MusicServiceCommands]。
 *
 * 线程与状态：主线程持有全部播放状态；`AppExecutors.io` 只做网络与磁盘，
 * 结果必须 `mainHandler.post` 回主线程并经 [PlaybackSession.isCurrent] 校验代际号。
 * 静态只读字段供无 Activity 场景的 UI 读取，由服务维护；
 * 唯一外部写入口是 [appVisible]（由 `MyApplication` 维护）。
 */
class MusicPlayerService : Service(),
    MediaPlayerHolder.Listener,
    FocusController.Listener,
    PlayQueue.Host,
    MediaSessionCallback {

    companion object {
        private const val TAG = "MusicPlayerService"

        /** WiFi 锁最长持有时间，到点自动释放（30 分钟）。 */
        private const val WIFI_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        /** 连续放弃多少首就判定整表不可播并停播；与 [giveUpCurrentTrack] 的"全部已试"并列为终止闸门。 */
        private const val STREAK_LIMIT = 12

        const val CHANNEL_ID = "com.tilixibiesi.MUSIC_CHANNEL"
        const val NOTIFICATION_ID = 1001

        const val ACTION_PLAY = "com.tilixibiesi.ACTION_PLAY"
        const val ACTION_PAUSE = "com.tilixibiesi.ACTION_PAUSE"
        const val ACTION_PREV = "com.tilixibiesi.ACTION_PREV"
        const val ACTION_NEXT = "com.tilixibiesi.ACTION_NEXT"
        const val ACTION_STOP = "com.tilixibiesi.ACTION_STOP"
        const val ACTION_SWITCH_MODE = "com.tilixibiesi.ACTION_SWITCH_MODE"
        const val ACTION_SEEK = "com.tilixibiesi.ACTION_SEEK"
        const val ACTION_PLAY_FILE = "com.tilixibiesi.ACTION_PLAY_FILE"
        const val ACTION_REQUEST_PROGRESS = "com.tilixibiesi.ACTION_REQUEST_PROGRESS"
        const val ACTION_UPDATE_FOCUS_MODE = "com.tilixibiesi.ACTION_UPDATE_FOCUS_MODE"
        const val ACTION_PAUSE_FOR_VIDEO = "com.tilixibiesi.ACTION_PAUSE_FOR_VIDEO"
        const val ACTION_UPDATE_AUDIO_QUALITY = "com.tilixibiesi.ACTION_UPDATE_AUDIO_QUALITY"

        /** 展示名变化（重命名/恢复原名）后重发通知、锁屏元数据与播放状态广播的命令，出口见 [republishCurrentTrackInfo]。 */
        const val ACTION_REFRESH_TRACK_INFO = "com.tilixibiesi.ACTION_REFRESH_TRACK_INFO"

        const val EXTRA_POSITION = "EXTRA_POSITION"
        const val EXTRA_TOGGLE_IF_CURRENT = "EXTRA_TOGGLE_IF_CURRENT"
        const val EXTRA_MODE = "EXTRA_MODE"
        const val EXTRA_SEEK_POSITION = "EXTRA_SEEK_POSITION"
        const val EXTRA_FILE_PATH = "EXTRA_FILE_PATH"
        const val EXTRA_DISPLAY_NAME = "EXTRA_DISPLAY_NAME"

        const val BROADCAST_PLAY_STATE = "com.tilixibiesi.PLAY_STATE"
        const val EXTRA_IS_PLAYING = "EXTRA_IS_PLAYING"
        const val EXTRA_MUSIC_NAME = "EXTRA_MUSIC_NAME"
        const val EXTRA_PLAY_MODE = "EXTRA_PLAY_MODE"
        const val EXTRA_CURRENT_POSITION = "CURRENT_POSITION"
        const val EXTRA_DURATION = "DURATION"

        // ---- 对 UI 暴露的只读状态（服务维护，UI 只读）----

        /** 当前是否在播，派生自 [serviceSession] 的 [PlaybackSession.state]；服务销毁后如实为 false。 */
        val isPlaying: Boolean
            get() = serviceSession?.isPlaying == true

        /** 当前曲目展示名（可能已重命名），UI 显示用。 */
        val currentPlayingName: String?
            get() = serviceSession?.displayName

        /** 当前曲目原始名；统计/缓存/去重/磁盘查找必须用它，不能用展示名。 */
        val currentPlayingRawName: String?
            get() = serviceSession?.rawName

        /** 当前曲目在主队列中的下标；-1 表示无播放曲目。 */
        val currentPlayingIndex: Int
            get() = PlayQueue.currentQueueIndex()

        /** 服务进程是否已启动，决定静态辅助方法要不要发 Intent。 */
        @Volatile
        var isServiceRunning: Boolean = false

        /** App 是否有界面在前台；false 时跳过进度广播，由 `MyApplication` 唯一写入。 */
        @Volatile
        var appVisible: Boolean = true

        /** 供 UI 显示"正在播放"的曲目，优先用服务记录，跨列表可靠。 */
        fun currentPlayingBeanForUi(): MusicBean? = serviceSession?.bean

        /** 服务持有的会话；仅用于 [currentPlayingBeanForUi] 等纯读场景，不驱动播放。 */
        @Volatile
        private var serviceSession: PlaybackSession? = null

        /** 整表换队列；静态入口保证 UI 在服务未启动、调用顺序不定时也能推队列。 */
        fun setQueue(list: List<MusicBean>) {
            PlayQueue.setQueue(list, serviceSession?.bean)
        }

        /** 列表原地刷新；新列表不含当前曲目时放弃同步。 */
        fun syncQueue(list: List<MusicBean>) {
            PlayQueue.syncQueue(list, serviceSession?.bean)
        }

        fun pauseForVideoPlayback(context: Context) {
            if (!isServiceRunning) return
            MusicServiceCommands.send(context, ACTION_PAUSE_FOR_VIDEO)
        }

        fun refreshAudioQuality(context: Context) {
            if (!isServiceRunning) return
            MusicServiceCommands.send(context, ACTION_UPDATE_AUDIO_QUALITY)
        }

        /** 重命名/恢复原名后调用，重发通知、锁屏与播放状态广播；服务未启动时无出口，无需补推。 */
        fun refreshCurrentTrackInfo(context: Context) {
            if (!isServiceRunning) return
            MusicServiceCommands.send(context, ACTION_REFRESH_TRACK_INFO)
        }
    }

    // ---- 协作对象 ----

    private lateinit var session: PlaybackSession
    private lateinit var holder: MediaPlayerHolder
    private lateinit var queue: PlayQueue
    private lateinit var biliUrls: BiliUrlResolver
    private lateinit var focus: FocusController
    private lateinit var notifications: NotificationPresenter
    private lateinit var mediaSessionManager: MediaSessionManager
    private lateinit var cacheManager: CacheManager
    private lateinit var resolver: PlaybackResolver
    private lateinit var ticker: ProgressTicker

    private val mainHandler = Handler(Looper.getMainLooper())

    // ---- 与播放器无关的服务级状态 ----

    private lateinit var wifiLock: WifiManager.WifiLock

    /** [restorePlayState] 是否已执行（两处调用点只允许生效一次）。 */
    private var restoreDone = false

    /** 容器探测出的真实时长（毫秒）与对应数据源；只对同一数据源生效，换歌后自然失效。 */
    private var probedDurationMs = 0L
    private var probedDurationPath: String? = null
    private var durationProbePathInFlight: String? = null

    /** 最近一次有效时长与对应数据源，仅在重新 prepare 同一数据源期间兜底显示。 */
    private var bridgeDurationMs = 0L
    private var bridgeDurationPath: String? = null

    /** 单曲循环重播的 prepare 正在进行：未出声时落成焦点暂停态，避免被当成用户暂停。 */
    private var loopReplayPending = false


    private lateinit var lyrics: Lyrics

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true

        session = PlaybackSession().also { serviceSession = it }
        queue = PlayQueue(this, mainHandler, session, this)
        biliUrls = BiliUrlResolver(mainHandler)
        mediaSessionManager = MediaSessionManager()
        cacheManager = CacheManager()

        holder = MediaPlayerHolder(this, ::mediaAudioAttributes, this)
        holder.ensureCreated()

        focus = FocusController(this, mainHandler, this)
        focus.init()

        notifications = NotificationPresenter(
            service = this,
            channelId = CHANNEL_ID,
            notificationId = NOTIFICATION_ID,
            sessionToken = { mediaSessionManager.getSessionToken() },
            contentText = ::notificationContentText,
            positionMs = ::currentPositionMs,
            fallbackTitle = { resId -> LanguageUtils.getString(this, resId) }
        )

        resolver = PlaybackResolver(this, mainHandler, session, biliUrls, cacheManager, resolverSource)
        ticker = ProgressTicker(mainHandler, tickerState)
        lyrics = Lyrics(this, mainHandler) { notifications.update(session.displayName ?: return@Lyrics, holder.playing()) }

        initWifiLock()
        NotificationHelper.createMediaChannel(this, CHANNEL_ID, R.string.channel_music, R.string.channel_music_desc)
        mediaSessionManager.init(this, this)

        session.playMode = SpUtils.PlayMode.entries.getOrNull(SpUtils.getPlayMode(this))
            ?: SpUtils.PlayMode.SINGLE_LOOP

        // 磁盘预热与全量列表构建在 io 线程；列表就绪后才 post 回主线程调 [restorePlayState]。









        val needRebuild = PlayQueue.currentQueue().isNullOrEmpty()
        AppExecutors.io.execute {
            CacheManager.refreshAudioIndex()
            DataFileUtils.initRenameMap()
            val full = if (needRebuild) queue.buildFullListBlocking() else null
            mainHandler.post {
                // 列表构建可能跨过 onDestroy，落地前确认服务仍在。

                if (!isServiceRunning) return@post
                if (full != null) PlayQueue.setQueue(full, session.bean)
                restorePlayState()
            }
        }
    }

    // ---- 命令总线 ----



    /**
     * 命令分发：同一 action 在不同状态下走不同分支（如 [ACTION_PLAY]），不是状态机入口。
     * 统一返回 START_STICKY，由系统重建服务并触发 [restorePlayState] 续播；
     * 不覆写 onTaskRemoved 自拉起，避免 Android 12+ 后台启动前台服务异常。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 无条件同步进前台（系统只给 5 秒）；标题/播放态取当前会话，见 [NotificationPresenter.enterForeground]。







        notifications.enterForeground(session.displayName, session.isPlaying)

        when (intent?.action) {
            ACTION_UPDATE_FOCUS_MODE -> {
                applyFocusModeChange()
                return START_STICKY
            }

            ACTION_REQUEST_PROGRESS -> {
                broadcastProgress(forcePlaying = null)
                return START_STICKY
            }

            null -> {
                // START_STICKY 重建或裸 startService：仅恢复状态。
                if (PlayQueue.currentQueue().isNullOrEmpty()) {
                    queue.buildFullListAsync { full ->
                        PlayQueue.setQueue(full, session.bean)
                        restorePlayState()
                    }
                } else {
                    restorePlayState()
                }
                return START_STICKY
            }

            ACTION_PLAY -> handlePlayCommand(intent)
            ACTION_PAUSE -> {
                session.markUserPauseRequested()
                pausePlay()
            }
            ACTION_PREV -> {
                session.clearUserPaused()
                queue.playPrev()
            }
            ACTION_NEXT -> {
                session.clearUserPaused()
                queue.playNext()
            }
            ACTION_STOP -> stopPlay()
            ACTION_PAUSE_FOR_VIDEO -> pausePlay()
            ACTION_UPDATE_AUDIO_QUALITY -> reloadCurrentWithNewQuality()
            ACTION_REFRESH_TRACK_INFO -> republishCurrentTrackInfo()
            ACTION_SWITCH_MODE -> {
                val mode = intent.getIntExtra(EXTRA_MODE, SpUtils.PlayMode.SINGLE_LOOP.ordinal)
                // 越界下标必须兜住，否则 onStartCommand 抛 AIOOBE 崩服务进程。
                switchPlayMode(
                    SpUtils.PlayMode.entries.getOrNull(mode) ?: SpUtils.PlayMode.SINGLE_LOOP
                )
            }
            ACTION_SEEK -> handleSeekCommand(intent)
            ACTION_PLAY_FILE -> {
                val filePath = intent.getStringExtra(EXTRA_FILE_PATH)
                val displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)
                if (!filePath.isNullOrEmpty()) playFile(filePath, displayName)
            }
        }
        return START_STICKY
    }

    /** 播放命令分支顺序必须保持：当前曲目切换 → 指定下标 → 暂停续播 → 兜底找回上次曲目。 */
    private fun handlePlayCommand(intent: Intent) {
        val position = intent.getIntExtra(EXTRA_POSITION, -1)
        val toggleIfCurrent = intent.getBooleanExtra(EXTRA_TOGGLE_IF_CURRENT, false)
        session.clearUserPaused()

        if (toggleIfCurrent && position != -1 &&
            session.queueMode != PlaybackSession.QueueMode.FILE &&
            queue.indexOfCurrent() == position
        ) {
            toggleCurrentPlayback()
            return
        }
        if (position != -1) {
            playIndex(position)
            return
        }
        if (session.isPaused) {
            resumePlay()
            return
        }
        if (holder.playing()) return
        if (session.queueMode == PlaybackSession.QueueMode.FILE && queue.currentDisplayName != null) {
            val filePath = queue.fileList.getOrNull(queue.fileIndex)
            if (filePath != null) playFile(filePath, queue.currentDisplayName)
            return
        }
        val name = session.displayName
        if (name != null) {
            val index = PlayQueue.currentQueue()
                ?.indexOfFirst { DataFileUtils.matchesName(it.musicName, name) } ?: -1
            // 队列未命中时回退到会话记住的曲目，再退回收藏历史，避免误判失效。


            val remembered = session.bean
            when {
                index != -1 -> playIndex(index)
                remembered != null -> playBean(remembered)
                else -> playSavedBiliMusic()
            }
        }
    }

    private fun handleSeekCommand(intent: Intent) {
        val seekPos = intent.getIntExtra(EXTRA_SEEK_POSITION, -1)
        if (seekPos < 0) return
        // 未 prepare 时先记账 [PlaybackSession.pendingSeekPosition]，由 onPrepared 补做。

        if (!holder.isPrepared) {
            session.pendingSeekPosition = seekPos
            return
        }
        holder.seekTo(seekPos)
        // 等播放器位置落定后再广播新进度。
        mainHandler.postDelayed({ broadcastProgress(forcePlaying = null) }, 80)
    }

    // ---- PlayQueue.Host ----



    override fun playIndex(index: Int) {
        val list = PlayQueue.currentQueue() ?: return
        if (index < 0 || index >= list.size) return
        // 切主列表另一首前必须清空 B 站解析状态，避免上首 bvid/备选地址/熔断计数串到新歌。


        biliUrls.clear()
        session.currentBean = null
        queue.enterMainMode()
        val bean = list[index]
        queue.publishIndex(index)
        startTrack(bean, index, isFileMode = false, autoCache = true)
    }

    override fun playBean(bean: MusicBean) {
        // 先异步加载收藏历史再起播，保证"下一首/上一首"落在正确队列取值域；用同一代际号串联。




        val gen = session.nextGeneration()
        queue.loadHistoryAsync(gen, session::isCurrent, bean) { targetIndex ->
            if (targetIndex != -1) {
                session.queueMode = PlaybackSession.QueueMode.BILI_HISTORY
            }
            startTrack(bean, -1, isFileMode = false, autoCache = false)
        }
    }

    override fun playFile(path: String, displayName: String?) {
        startTrack(
            MusicBean(DataFileUtils.getDisplayName(displayName ?: File(path).name), ""),
            -1,
            isFileMode = true,
            autoCache = false,
            filePath = path
        )
    }
    override fun stopPlayback() {
        stopPlay()
    }

    // ---- 起播 ----



    /**
     * 起播一首曲目的唯一入口（切到新曲目）；同曲重试由 [PlaybackResolver.onFailure] 推进，
     * 两条路径的失败计数清理契约见该处。
     *
     * @param isFileMode true 表示直接播磁盘路径，不走缓存/B 站解析
     */
    private fun startTrack(
        bean: MusicBean,
        index: Int,
        isFileMode: Boolean,
        autoCache: Boolean,
        filePath: String? = null
    ) {
        val gen = session.nextGeneration()
        loopReplayPending = false
        if (isFileMode && filePath != null) {
            // 保留已加载的文件列表，供 PlayQueue 的"下一首/上一首"继续在文件模式内推进。


            queue.markFileMode(filePath, bean.musicName)
            session.resetForNewTrack(null, File(filePath).name)
            session.queueMode = PlaybackSession.QueueMode.FILE
        } else {
            session.resetForNextTrack(bean, bean.musicName)
        }
        ticker.stop()
        holder.reset()
        clearLyricState()
        // 尽早申请焦点但不因非 GRANTED 中止寻址：出声前在 [onPrepared] 用 focus.isHeld 做最终判决。





        val focusResult = focus.requestForPlayback()
        if (focusResult != AudioFocusController.Result.GRANTED) {
            AppLog.d(TAG, "起播时焦点未立即授予($focusResult)，将停在暂停态等待")
        }

        if (isFileMode && filePath != null) {
            resolver.resolveAndPlay(bean, gen, autoCache = false)
            // 文件列表为空时异步补齐，避免主线程列目录。
            if (queue.fileList.size <= 1) {
                queue.loadFileListAsync(gen, session::isCurrent, filePath) { _, _ -> }
            }
            return
        }

        resolver.resolveAndPlay(bean, gen, autoCache)
    }


    // ---- MediaPlayerHolder.Listener ----



    override fun onPrepared() {
        // 播出来即到达清零点，见 [PlaybackResolver.onFailure]。
        session.onTrackPrepared()
        scheduleDurationProbe()

        var resumeTarget = -1
        var startPlaying = true
        if (session.pendingResumePosition >= 0) {
            resumeTarget = session.pendingResumePosition
            startPlaying = session.pendingResumePlaying
            session.pendingResumePosition = -1
            session.pendingResumePlaying = false
        }

        // 出声前的焦点终判：以 focus.isHeld 为准；DELAYED 时由 FocusController.pendingResumeOnGain 触发 [onFocusGainResume]。









        var pendingFocusResume = false
        if (startPlaying && !focus.isHeld) {
            AppLog.d(TAG, "prepare 完成但未持有音频焦点，保持暂停等待续播")
            startPlaying = false


            pendingFocusResume = focus.pendingResumeOnGain
        }

        // 未持焦点不调 holder.start()，避免先出声再暂停漏爆音。
        if (startPlaying) holder.start()
        val durationMs = resolveDurationMs()
        if (resumeTarget > 0 && (durationMs <= 0L || resumeTarget < durationMs)) {
            holder.seekTo(resumeTarget)
        }
        if (session.pendingSeekPosition >= 0) {
            val target = session.pendingSeekPosition
            session.pendingSeekPosition = -1
            // 进度条目标可能略超未获取到的时长，夹到有效区间交给 MediaPlayer。
            if (target > 0) {
                val safe = if (durationMs > 0L) target.coerceAtMost(durationMs.toInt()) else target
                holder.seekTo(safe)
            }
        }




        // pendingFocusResume 不能记成 isUserPaused，否则 [onFocusGainResume] 会拒绝续播。



        session.onPlayerPrepared(startPlaying, pendingFocusResume)
        if (loopReplayPending) {
            loopReplayPending = false
            if (!startPlaying) session.markPausedByFocus()
        }

        val name = session.displayName ?: ""
        if (startPlaying) {
            ticker.start()
            mediaSessionManager.setTrackMetadata(name, resolveDurationMs())
            mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, 0, 1.0f)
            sendPlayStateBroadcast(true, name)
            notifications.update(name, true)
            acquireWifiLock()
        } else {
            val pos = if (resumeTarget > 0) resumeTarget.toLong() else 0L
            mediaSessionManager.setTrackMetadata(name, resolveDurationMs())
            mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, pos, 0f)
            sendPlayStateBroadcast(false, name)
            notifications.update(name, false)
        }
        savePlayState()

        session.currentBean?.let { bean ->
            resolver.refreshCacheQuality(bean)
            val durationSec = (resolveDurationMs() / 1000L).toInt()
            bean.bvid?.takeIf { it.isNotEmpty() }?.let { bvid ->
                lyrics.load(bean, bvid, durationSec)
            }
        }
    }

    override fun onCompletion() {
        flushStatsIfReady()
        ticker.stop()

        if (session.playMode == SpUtils.PlayMode.SINGLE_LOOP) {
            restartFromStart()
            return
        }
        queue.advanceOnCompletion()
    }

    /**
     * 播放器错误：重建 holder 后把失败交 [PlaybackResolver.onFailure]，清零点见该处。
     * 无用户播放意图时只复位，不自动挑歌开播（Idle 态可能先报 -38/UNKNOWN）。
     */
    override fun onError(what: Int, extra: Int): Boolean {
        flushStatsIfReady()
        ticker.stop()
        session.markIdle()
        loopReplayPending = false

        holder.recreate()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_ERROR, 0)
        sendPlayStateBroadcast(false, session.displayName ?: "")




        if (!session.userInitiatedPlayback) {
            AppLog.d(TAG, "onError($what/$extra) 但用户未发起播放，本次忽略")
            return true
        }

        AppLog.d(TAG, "onError(what=$what, extra=$extra)")
        resolver.onFailure("播放器错误 $what/$extra")
        return true
    }

    /**
     * 放弃当前曲目并推进下一首；终止闸门为连续放弃 [STREAK_LIMIT] 首
     * 或当前队列全部已试，命中则停播。
     */
    private fun giveUpCurrentTrack(bvid: String?) {
        val failedKey = session.rawName
        session.markFailed(failedKey)
        if (bvid != null) {
            biliUrls.forget(bvid)
            biliUrls.clear()
        }
        session.currentBean = null
        session.resetErrorCount()

        val streak = session.noteStreakFailure()
        val list = PlayQueue.currentQueue()
        val allTried = !list.isNullOrEmpty() && list.all { session.failedInStreak.contains(it.musicName) }
        if (streak >= STREAK_LIMIT || allTried) {
            AppLog.d(TAG, "连续放弃 $streak 首（全部已试=$allTried），停止播放")
            Toast.makeText(
                this,
                LanguageUtils.getString(this, R.string.video_url_unavailable),
                Toast.LENGTH_SHORT
            ).show()
            stopPlay()
            return
        }
        queue.playNext()
    }

    // ---- FocusController.Listener ----



    override fun onFocusGainResume() {
        if (!session.isPaused || session.isUserPaused) return
        resumePlay()
    }

    override fun onFocusLossPause() {
        if (!holder.playing()) return
        holder.pause()
        // 焦点丢失暂停需保留用户暂停标记，交给 [onFocusGainResume] 判断是否续播。

        session.markPausedKeepingUserPause()
        ticker.stop()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, holder.positionMs(), 0f)
        sendPlayStateBroadcast(false, session.displayName ?: "")
        notifications.update(session.displayName ?: "", false)
    }

    /**
     * 焦点永久丢失：停播；是否 abandon 由 [FocusController.shouldAbandonOnPermanentLoss] 决定
     *（打断模式放弃，完全/独占模式保留请求对象）。
     */
    override fun onFocusLossPermanent() {
        onFocusLossPause()
        if (focus.shouldAbandonOnPermanentLoss()) focus.abandon()
    }

    /**
     * 焦点模式/通话音量设置变更的落地：先 [FocusController.init] 重建请求，
     * 再按 [MediaPlayerHolder.AudioAttributesResult] 分流刷新音频属性：
     * RECREATED 时用 pendingResumePosition/Playing 经 onPrepared 续播，
     * APPLIED 时仅在播补申请焦点，UNAVAILABLE 不处理。
     * 焦点申请结果必须被尊重，契约见 [resumePlay]。
     */
    private fun applyFocusModeChange() {
        focus.init()

        // 换实例会打断播放，位置与播放状态须在切换前取。
        val wasPlaying = holder.playing()
        val resumePosition = holder.positionMs()

        when (holder.refreshAudioAttributes()) {
            MediaPlayerHolder.AudioAttributesResult.RECREATED -> {
                // 新实例数据源已丢，须用原地址重新准备。
                if (session.displayName == null) return
                // 先记账位置与是否出声，由 onPrepared 消费。
                session.pendingResumePosition = resumePosition.toInt()
                session.pendingResumePlaying = wasPlaying
                if (wasPlaying) {
                    // focus.init() 已 abandon 旧请求，必须重新申请，否则 [onPrepared] 焦点判决一律拒绝出声。


                    val result = focus.requestForPlayback()
                    if (result != AudioFocusController.Result.GRANTED) {
                        // 未获焦点则清 pendingResumePlaying 落成暂停；延迟授予由 FocusController.pendingResumeOnGain 续播。


                        AppLog.d(TAG, "改设置后申请焦点未授予($result)，本次不续播")
                        session.pendingResumePlaying = false
                    }
                }
                if (!holder.reprepareLast()) {
                    AppLog.d(TAG, "刷新音频属性后重新准备失败，当前曲目无法续播")
                    session.pendingResumePosition = -1
                    session.pendingResumePlaying = false
                    session.markPausedKeepingUserPause()
                    ticker.stop()
                    notifications.update(session.displayName ?: "", false)
                } else {
                    // 重新 prepare 期间如实发布暂停态，onPrepared 会按 pendingResumePlaying 重新落地。



                    session.markIdle()
                    notifications.update(session.displayName ?: "", false)
                }
            }

            MediaPlayerHolder.AudioAttributesResult.APPLIED -> {
                // focus.init() 已 abandon 旧请求，在播时必须补申请以恢复焦点保护。


                if (wasPlaying && session.displayName != null) {
                    val result = focus.requestForPlayback()
                    if (result != AudioFocusController.Result.GRANTED) {
                        // 未获焦点立刻停声，等 [onFocusGainResume] 续播，避免通话中外放。

                        AppLog.d(TAG, "改设置后申请焦点未授予($result)，先暂停等待")
                        holder.pause()
                        // 记成焦点暂停而非用户主动暂停，否则 [onFocusGainResume] 不会续播。
                        session.markPausedByFocus()
                        ticker.stop()
                        mediaSessionManager.updatePlaybackState(
                            PlaybackState.STATE_PAUSED, holder.positionMs(), 0f
                        )
                        sendPlayStateBroadcast(false, session.displayName ?: "")
                        notifications.update(session.displayName ?: "", false)
                        savePlayState()
                    }
                }
            }

            MediaPlayerHolder.AudioAttributesResult.UNAVAILABLE -> Unit
        }
    }

    // ---- 播放控制 ----



    private fun toggleCurrentPlayback() {
        when {
            holder.playing() -> pausePlay()
            session.isPaused -> resumePlay()
            else -> {
                val index = queue.indexOfCurrent()
                if (index != -1) playIndex(index)
            }
        }
    }

    /**
     * 续播：焦点结果必须被尊重，仅在 GRANTED 时出声。
     * DELAYED/FAILED 时记 [PlaybackSession.markPausedByFocus] 保持暂停；
     * DELAYED 的续播由 FocusController.pendingResumeOnGain → [onFocusGainResume] 触发，
     * 因此不能记成 isUserPaused。
     */
    private fun resumePlay() {
        if (!session.isPaused) return
        val focusResult = focus.requestForPlayback()
        if (focusResult != AudioFocusController.Result.GRANTED) {
            // 只落地暂停态与通知，不释放 WiFi 锁、不启动 ticker。

            AppLog.d(TAG, "续播申请焦点未授予($focusResult)，保持暂停等待系统回调")
            session.markPausedByFocus()
            ticker.stop()
            mediaSessionManager.updatePlaybackState(
                PlaybackState.STATE_PAUSED, holder.positionMs(), 0f
            )
            notifications.update(session.displayName ?: "", false)
            savePlayState()
            return
        }
        if (!holder.start()) return
        session.markPlaying()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, holder.positionMs(), 1.0f)
        val name = session.displayName ?: ""
        sendPlayStateBroadcast(true, name)
        notifications.update(name, true)
        ticker.start()
        acquireWifiLock()
        savePlayState()
    }

    /**
     * 用户主动暂停：释放音频焦点以免阻塞其他播放器；
     * 焦点事件打断导致的暂停走 [onFocusLossPause]，保留焦点待续播。
     */
    private fun pausePlay() {
        if (!holder.playing()) return
        holder.pause()
        session.markPausedByUser()
        ticker.stop()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, holder.positionMs(), 0f)
        val name = session.displayName ?: ""
        sendPlayStateBroadcast(false, name)
        notifications.update(name, false)
        releaseWifiLock()
        savePlayState()
        flushStatsIfReady()
        focus.abandon()
    }

    private fun stopPlay() {
        ticker.stop()
        loopReplayPending = false
        holder.reset()
        biliUrls.clear()
        clearLyricState()
        session.resetForStop()
        queue.clearHistory()
        PlatformCompat.stopForegroundRemove(this)
        stopSelf()
        flushStatsIfReady()
        SpUtils.savePlayState(this, null, false)
        releaseWifiLock()
        focus.abandon()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_STOPPED, 0)
        mediaSessionManager.clearTrackMetadata()
        sendPlayStateBroadcast(false, "")
    }

    /**
     * 单曲循环重播：EOF 后重新 prepare 当前数据源，而不是 seekTo(0)+start。
     * 部分机型（如 API21 电视）在播放完成态 seek 会失败或进入 PLAY_COMPLETE 僵尸态，
     * 重新 prepare 由 onPrepared 从曲首续播；未获焦点时停在曲首等待 [onFocusGainResume]。
     */
    private fun restartFromStart() {
        val granted = focus.requestForPlayback() == AudioFocusController.Result.GRANTED
        if (!granted) {
            AppLog.d(TAG, "单曲循环重播申请焦点未授予，停在曲首等待")
            session.markPausedByFocus()
        } else {
            session.markPlaying()
        }
        session.pendingResumePosition = 0
        session.pendingResumePlaying = granted
        loopReplayPending = true
        holder.recreate()
        if (!holder.reprepareLast()) {
            AppLog.d(TAG, "单曲循环重新准备失败，按播放失败重试当前曲目")
            session.pendingResumePosition = -1
            session.pendingResumePlaying = false
            loopReplayPending = false
            resolver.onFailure("单曲循环重新准备失败")
            return
        }
        ticker.stop()
        if (granted) {
            broadcastProgress(forcePlaying = true)
        } else {
            mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, 0)
            broadcastProgress(forcePlaying = false)
            notifications.update(session.displayName ?: "", false)
            savePlayState()
        }
    }

    private fun switchPlayMode(newMode: SpUtils.PlayMode) {
        session.playMode = newMode
        SpUtils.savePlayMode(this, newMode.ordinal)
        sendPlayModeBroadcast()
        notifications.update(session.displayName ?: "", holder.playing())
    }

    /** 换音质重播当前曲目。 */
    private fun reloadCurrentWithNewQuality() {
        val bean = session.currentBean ?: return
        val downloadedPath = bean.localPath
        if (bean.isDownloaded && downloadedPath != null && File(downloadedPath).exists()) return
        resolver.reloadWithNewQuality(bean, holder.positionMs().toInt(), holder.playing())
    }

    /** 按展示名在收藏历史中查找并起播；查找在 io 线程，结果回主线程并校验代际号。 */
    private fun playSavedBiliMusic() {
        val name = session.displayName ?: return
        val gen = session.generation
        AppExecutors.io.execute {
            val bean = findBiliBeanByDisplayName(name)
            mainHandler.post {
                if (!session.isCurrent(gen)) return@post
                if (bean != null) {
                    playBean(bean)
                } else {
                    Toast.makeText(
                        this,
                        LanguageUtils.getString(this, R.string.song_expired),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun findBiliBeanByDisplayName(displayName: String): MusicBean? = try {
        BiliHistoryHelper.findByDisplayName(displayName)
    } catch (e: Exception) {
        AppLog.d(TAG, "按显示名查找收藏歌曲失败: ${e.message}")
        null
    }

    // ---- 恢复播放状态 ----



    /**
     * 恢复上次曲目：只摆好曲目与进度、绝不自动开播，且幂等
     *（onCreate 列表就绪与无 action 的 onStartCommand 两处都会调用）。
     */
    private fun restorePlayState() {
        if (restoreDone) return
        restoreDone = true

        val savedDisplayName = SpUtils.getCurrentMusicName(this)
        val list = PlayQueue.currentQueue()
        if (savedDisplayName.isNullOrEmpty()) {
            notifications.update(LanguageUtils.getString(this, R.string.no_playing), false)
            return
        }
        val index = list?.indexOfFirst {
            DataFileUtils.matchesName(it.musicName, savedDisplayName)
        } ?: -1

        if (index != -1 && list != null) {
            // 传原始名，展示名由会话现算，重命名过的曲目恢复后自动用新名。

            session.resetForNewTrack(list[index], list[index].musicName)
            // 恢复落成无播放态（未经过 prepare），不自动开播。

            session.markIdle()
            session.userInitiatedPlayback = false
            queue.enterMainMode()
            publishRestoredState()
            return
        }

        // 不在主队列时，在 io 线程查收藏历史。
        AppExecutors.io.execute {
            val history = queue.loadHistoryBlocking()
            val biliBean = history.firstOrNull {
                DataFileUtils.matchesName(it.musicName, savedDisplayName)
            }
            mainHandler.post {
                // 读整份收藏 JSON 可能跨过 onDestroy，落地前确认服务仍在。
                if (!isServiceRunning) return@post
                if (biliBean != null) {
                    queue.enterHistoryMode(history, biliBean)
                    session.resetForNewTrack(biliBean, biliBean.musicName)
                    session.markIdle()
                    session.userInitiatedPlayback = false
                    publishRestoredState()
                } else {
                    SpUtils.savePlayState(this, null, false)
                    notifications.update(LanguageUtils.getString(this, R.string.song_not_exists), false)
                }
            }
        }
    }

    /**
     * 把恢复出的状态一次性发布到通知栏、媒体会话、UI 广播与持久化，
     * 统一出口避免主队列命中/收藏历史命中两条分支各漏一个出口；展示名从会话现算。
     */
    private fun publishRestoredState() {
        val musicName = session.displayName ?: return
        notifications.update(musicName, false)
        mediaSessionManager.setTrackMetadata(musicName, resolveDurationMs(), force = true)
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, 0)
        sendPlayStateBroadcast(false, musicName)
        savePlayState()
    }

    /**
     * 展示名变化后重发通知、锁屏元数据与播放状态广播；
     * 这些出口都是推送式的，重命名不触发换歌或播放态变化，因此必须有本命令。
     * 调用见 [refreshCurrentTrackInfo]。
     */
    private fun republishCurrentTrackInfo() {
        val name = session.displayName ?: return
        // 取会话播放态而非 holder.playing()：缓冲期后者会短暂为 false 导致按钮误翻。

        val playing = session.isPlaying
        notifications.update(name, playing)
        mediaSessionManager.setTrackMetadata(name, resolveDurationMs(), force = true)
        mediaSessionManager.updatePlaybackState(
            if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
            holder.positionMs(),
            if (playing) 1.0f else 0f
        )
        sendPlayStateBroadcast(playing, name)
        savePlayState()
    }

    // ---- 进度、广播、通知 ----



    private fun currentPositionMs(): Long = if (holder.isPrepared) holder.positionMs() else 0L

    private fun resolveDurationMs(): Long {
        val sourcePath = holder.lastSource()?.first
        val bean = session.bean ?: PlayQueue.currentQueue()?.getOrNull(PlayQueue.currentQueueIndex())
        val beanMs = (bean?.duration ?: 0) * 1000L
        val probedMs = probedDurationForCurrentSource()
        val resolved = PlaybackDuration.resolve(
            playerMs = holder.durationMs(),
            beanMs = beanMs,
            probedMs = probedMs,
            positionMs = currentPositionMs()
        )
        if (resolved > 0L) {
            if (sourcePath != null) {
                bridgeDurationPath = sourcePath
                bridgeDurationMs = resolved
            }
            return resolved
        }
        // 重新 prepare 同一数据源期间播放器未就绪，继续沿用上一份有效时长，避免进度条闪成不可用。
        if (!holder.isPrepared && sourcePath != null && sourcePath == bridgeDurationPath) {
            return bridgeDurationMs
        }
        return 0L
    }

    /** 探测结果只在仍指向当前 prepare 的数据源时有效；换歌后旧结果自然作废。 */
    private fun probedDurationForCurrentSource(): Long {
        val path = probedDurationPath ?: return 0L
        return if (path == holder.lastSource()?.first) probedDurationMs else 0L
    }

    /** 在 io 线程读取容器头部解析真实时长；播放器已给出与位置相符的时长时无需探测。 */
    private fun scheduleDurationProbe() {
        // 元数据已有可信时长时无需探测；同一数据源的结果由 probedDurationPath 缓存。
        if ((session.bean?.duration ?: 0) > 0) return
        val source = holder.lastSource() ?: return
        val path = source.first
        if (path == probedDurationPath || path == durationProbePathInFlight) return
        durationProbePathInFlight = path
        val gen = session.generation
        AppExecutors.io.execute {
            val probed = MediaDurationProbe.probe(path, source.second)
            mainHandler.post {
                if (durationProbePathInFlight == path) durationProbePathInFlight = null
                if (!isServiceRunning || !session.isCurrent(gen)) return@post
                probedDurationPath = path
                probedDurationMs = probed
                if (probed > 0L) {
                    session.displayName?.let {
                        mediaSessionManager.setTrackMetadata(it, resolveDurationMs(), force = true)
                    }
                    broadcastProgress(forcePlaying = null)
                }
            }
        }
    }

    /** 广播一帧进度；播放器时长/位置必须走 [MediaPlayerHolder] 守卫访问器，避免异步调度期间切歌抛异常。 */
    private fun broadcastProgress(forcePlaying: Boolean?) {
        val duration = resolveDurationMs().toInt()
        val position = currentPositionMs().toInt()
        val playing = forcePlaying ?: session.isPlaying

        Intent(BROADCAST_PLAY_STATE).apply {
            putExtra(EXTRA_CURRENT_POSITION, position)
            putExtra(EXTRA_DURATION, duration)
            putExtra(EXTRA_IS_PLAYING, playing)
            // 带上曲目名，供刚打开的歌单详情页显示标题与封面。
            session.displayName?.let { putExtra(EXTRA_MUSIC_NAME, it) }
            setPackage(packageName)
            sendBroadcast(this)
        }
        notifications.tick(session.displayName, playing, position.toLong())
    }

    private fun sendPlayStateBroadcast(isPlaying: Boolean, musicName: String) {
        Intent(BROADCAST_PLAY_STATE).apply {
            putExtra(EXTRA_IS_PLAYING, isPlaying)
            putExtra(EXTRA_MUSIC_NAME, musicName)
            setPackage(packageName)
            sendBroadcast(this)
        }
    }

    private fun sendPlayModeBroadcast() {
        Intent(BROADCAST_PLAY_STATE).apply {
            putExtra(EXTRA_PLAY_MODE, session.playMode.ordinal)
            setPackage(packageName)
            sendBroadcast(this)
        }
    }

    // ---- 歌词 ----



    /** 通知副标题：委托 [Lyrics]，无歌词时给"正在播放/已暂停"。 */
    private fun notificationContentText(isPlaying: Boolean, positionMs: Long): String =
        lyrics.lineAt(positionMs, isPlaying)

    private fun clearLyricState() {
        lyrics.clear()
        notifications.reset()
    }

    // ---- 播放器配置与 Wi-Fi 锁 ----



    private fun mediaAudioAttributes(): AudioAttributes {
        val usage = if (SpUtils.getAudioFocusMode(this) == SpUtils.AUDIO_FOCUS_CALL_LEVEL) {
            AudioAttributes.USAGE_VOICE_COMMUNICATION
        } else {
            AudioAttributes.USAGE_MEDIA
        }
        return AudioAttributes.Builder()
            .setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    /**
     * 只持一个带超时的 WiFi 锁；CPU 唤醒由 `MediaPlayer.setWakeMode` 负责。
     * 用 [wifiLockWatchdog] 兜底释放，防止异常路径漏放导致长期持有。
     */
    private fun acquireWifiLock() {
        if (!this::wifiLock.isInitialized || wifiLock.isHeld) return
        wifiLock.acquire()
        // WifiLock 无带超时的 acquire 重载，用看门狗自管。
        mainHandler.removeCallbacks(wifiLockWatchdog)
        mainHandler.postDelayed(wifiLockWatchdog, WIFI_LOCK_TIMEOUT_MS)
    }

    private fun releaseWifiLock() {
        mainHandler.removeCallbacks(wifiLockWatchdog)
        if (this::wifiLock.isInitialized && wifiLock.isHeld) {
            runCatching { wifiLock.release() }
                .onFailure { AppLog.d(TAG, "释放 WiFi 锁失败: ${it.message}") }
        }
    }

    private val wifiLockWatchdog = Runnable {
        if (this::wifiLock.isInitialized && wifiLock.isHeld) {
            AppLog.d(TAG, "WiFi 锁超时自动释放")
            bestEffort { wifiLock.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun initWifiLock() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // API 29+ 用低延迟流媒体锁，低版本退回 WIFI_MODE_FULL_HIGH_PERF。

        val lockMode = if (Build.VERSION.SDK_INT >= 29) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifiManager.createWifiLock(lockMode, "TilixiBiesiMusic:WifiLock")
        wifiLock.setReferenceCounted(false)
    }

    // ---- 统计与持久化 ----



    private fun flushStatsIfReady() {
        PlaybackStatsWriter.flush()
    }

    private fun savePlayState() {
        SpUtils.savePlayState(this, session.displayName, session.isPlaying)
    }

    // ---- MediaSessionCallback ----



    override fun onPlayRequested() {
        if (session.isPaused) {
            resumePlay()
            return
        }
        // 没有已选定曲目时不主动挑歌。
        if (session.displayName == null) return
        val index = queue.indexOfCurrent()
        if (index != -1) playIndex(index) else session.bean?.let { playBean(it) }
    }

    override fun onPauseRequested() {
        if (holder.playing()) pausePlay()
    }

    override fun onSkipToPreviousRequested() {
        queue.playPrev()
    }

    override fun onSkipToNextRequested() {
        queue.playNext()
    }

    override fun onStopRequested() {
        stopPlay()
    }

    /**
     * 媒体按钮 seek：与 [handleSeekCommand] 同一契约——未 prepare 时记账，
     * 已 prepare 时夹到有效区间，避免 Idle 态裸调 seekTo 抛 IllegalStateException。
     */
    override fun onSeekToRequested(pos: Long) {
        if (!holder.isPrepared) {
            session.pendingSeekPosition = pos.toInt()
            return
        }
        val duration = resolveDurationMs()
        val safe = if (duration > 0L) pos.coerceIn(0L, duration).toInt() else pos.coerceAtLeast(0L).toInt()
        holder.seekTo(safe)
        val playing = holder.playing()
        mediaSessionManager.updatePlaybackState(
            if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
            safe.toLong(),
            if (playing) 1.0f else 0f
        )
        notifications.tick(session.displayName, playing, safe.toLong())
    }

    // ---- 生命周期 ----



    // ---- PlaybackResolver.Source / ProgressTicker.State ----



    /** 解析器宿主实现：起播、放弃、播放意图判定与存活判定（见 [PlaybackResolver.Source]）。 */
    private val resolverSource = object : PlaybackResolver.Source {
        override fun prepare(path: String, headers: Map<String, String>): Boolean =
            holder.prepare(path, headers)

        /**
         * 服务存活判定：取 @Volatile 的 [isServiceRunning]（onCreate 首行置 true、onDestroy 首行置 false），
         * 作为 [PlaybackResolver.Source.isAlive] 的异步回调存活闸，不能用更晚置空的 serviceSession 代替。
         */
        override fun isAlive(): Boolean = isServiceRunning

        override fun giveUp(bvid: String?) {
            giveUpCurrentTrack(bvid)
        }

        override fun userWantsPlayback(): Boolean = session.userInitiatedPlayback
    }

    /** 每秒 tick 的状态读取与副作用实现，见 [ProgressTicker.State]。 */
    private val tickerState = object : ProgressTicker.State {
        override fun isPlaying(): Boolean = holder.playing()

        override fun positionMs(): Long = holder.positionMs()

        override fun durationMs(): Long = resolveDurationMs()

        override fun trackKey(): String? = session.rawName ?: session.displayName

        override fun onTick(positionMs: Long, durationMs: Long) {
            notifications.tick(session.displayName, session.isPlaying, positionMs)
        }

        override fun shouldBroadcast(): Boolean = appVisible

        override fun broadcast(positionMs: Long, durationMs: Long) {
            Intent(BROADCAST_PLAY_STATE).apply {
                putExtra(EXTRA_CURRENT_POSITION, positionMs.toInt())
                putExtra(EXTRA_DURATION, durationMs.toInt())
                putExtra(EXTRA_IS_PLAYING, true)
                setPackage(packageName)
                sendBroadcast(this)
            }
        }

        override fun syncSession(positionMs: Long) {
            mediaSessionManager.updatePlaybackState(
                PlaybackState.STATE_PLAYING, positionMs, 1.0f
            )
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * 服务销毁：先断掉一切可能让声音重新响起来的路径，再释放资源。
     *
     * 三道独立闸（任一成立即可阻断在途异步回调重建播放器）：
     * 1. 首行 [session.nextGeneration] 推进代际号，作废旧回调（本路径不靠 stopPlay 递增）；
     * 2. [PlaybackResolver.Source.isAlive] 校验宿主存活；
     * 3. `MediaPlayerHolder.release()` 永久禁用 holder 创建播放器。
     * 顺序：先作废旧回调，再停 ticker，最后拆播放器。
     */
    override fun onDestroy() {
        isServiceRunning = false
        // 1) 首行推进代际号，作废旧回调。
        session.nextGeneration()
        // 2) 停 ticker，之后才拆播放器。
        ticker.stop()
        // 3) 释放并永久禁用 holder（见上）。
        holder.release()
        releaseWifiLock()
        focus.release()
        PlatformCompat.stopForegroundRemove(this)
        mediaSessionManager.release()
        serviceSession = null
        // 统计落盘含 JSON 解析与 fsync，提交 io 线程执行以免主线程 ANR。

        AppExecutors.io.execute { PlaybackStatsWriter.flushBlocking() }
        super.onDestroy()
    }
}
