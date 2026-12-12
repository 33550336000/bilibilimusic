package com.tilixibiesi.service

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliHistoryHelper
import com.tilixibiesi.bili.BiliSearchHelper
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.service.playback.BiliUrlResolver
import com.tilixibiesi.service.playback.FocusController
import com.tilixibiesi.service.playback.MediaPlayerHolder
import com.tilixibiesi.service.playback.NotificationPresenter
import com.tilixibiesi.service.playback.PlayQueue
import com.tilixibiesi.service.playback.Lyrics
import com.tilixibiesi.service.playback.PlaybackResolver
import com.tilixibiesi.service.playback.ProgressTicker
import com.tilixibiesi.service.playback.PlaybackSession
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AudioFocusController
import com.tilixibiesi.util.CacheManager
import com.tilixibiesi.util.MediaSessionCallback
import com.tilixibiesi.util.MediaSessionManager
import com.tilixibiesi.util.NotificationHelper
import com.tilixibiesi.util.PlaybackStatsWriter
import com.tilixibiesi.util.bestEffort

import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.session.PlaybackState
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast

import java.io.File

/**
 * 音乐播放服务：命令总线 + 生命周期编排。
 *
 * ### 分层（重构后）
 * 这个类只做三件事：**接收命令、编排协作对象、把状态广播出去**。真正的职责都在
 * `service/playback` 包里：
 *
 * - [PlaybackSession]  —— 一次播放会话的全部可变状态，以及代际号
 * - [MediaPlayerHolder] —— 唯一的 `MediaPlayer` 持有者，状态守卫访问器
 * - [PlayQueue]        —— 主列表 / 收藏历史 / 文件模式三种队列与推进
 * - [BiliUrlResolver]  —— B 站地址解析，所有异步回调代际校验的唯一入口
 * - [FocusController]  —— 音频焦点策略（按设置项分流）
 * - [NotificationPresenter] —— 通知栏与前台服务
 *
 * ### 通信模型
 * 本服务**没有 bindService**，控件、通知、耳机按键、开机自启全部通过
 * `startService(Intent(action=...))` 发命令进来，统一在 [onStartCommand] 分发。
 * UI 侧发命令的唯一出口是 [com.tilixibiesi.util.MusicServiceCommands]。
 *
 * ### 线程模型
 * 主线程持有全部播放状态；`AppExecutors.io` 只做网络与磁盘，**结果必须
 * `mainHandler.post` 回主线程，并用 [PlaybackSession.isCurrent] 校验代际号**。
 * 违反这条会引起"解析途中切歌 → 点了 B 放了 A"，历史上修过多次。
 *
 * ### 为什么状态字段是静态的
 * 服务经常在没有 Activity 的情况下运行（息屏播放、开机自动播放），UI 每次重建都要
 * 立刻知道"现在播到哪首、是不是在播"。这些字段因此放在 companion 里，由服务维护、
 * UI 只读。唯一的外部写入口是 [appVisible]（由 `MyApplication` 维护）。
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

        /**
         * 连续放弃多少首曲目就判定"整表不可播"并停播。
         *
         * 这是无限重试的最后一道闸。主队列通常只有十几到几十首；收藏历史可能上千条，
         * 所以不能靠"把失败的都标记完"来终止，必须有绝对的次数上限。
         *
         * 注意：进度 tick 间隔、seek 容差、单首重试上限这三个常量分别在
         * [ProgressTicker] 与 [PlaybackResolver] 里，各自的唯一来源在那边，
         * 不要在这里再抄一份。
         */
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
        const val ACTION_REFRESH_PROGRESS_SETTING = "com.tilixibiesi.ACTION_REFRESH_PROGRESS_SETTING"
        const val ACTION_UPDATE_AUDIO_QUALITY = "com.tilixibiesi.ACTION_UPDATE_AUDIO_QUALITY"

        /**
         * 当前曲目的展示信息变了（重命名 / 恢复原名），把所有对外出口重新发布一遍。
         *
         * 为什么要一条显式命令：通知栏标题、锁屏元数据、播放状态广播都是**推送**的，
         * 只在换歌/播放状态变化时才写。重命名不改其中任何一项，于是它们会一直停在
         * 旧曲名上，直到下一次碰巧有别的推送。UI 按展示名反查"正在播放"也会因此落空
         * （封面空白、列表不高亮）。这条命令就是"名字变了，重发一遍"的唯一出口。
         */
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

        /** 当前是否正在播放。UI 用它恢复播放按钮状态。 */
        @Volatile
        var isPlaying: Boolean = false
            private set

        /** 当前歌曲的展示名（UI 显示用，可能带重命名后的名字）。 */
        val currentPlayingName: String?
            get() = serviceSession?.displayName

        /** 当前歌曲的原始文件名（统计、缓存、去重时用原始名，不能用展示名）。 */
        val currentPlayingRawName: String?
            get() = serviceSession?.rawName

        /** 当前歌曲在主队列中的下标；-1 表示没有正在播放的歌曲。 */
        @Volatile
        var currentPlayingIndex: Int = -1
            private set

        /** 服务进程是否已经启动（决定静态辅助方法要不要发 Intent）。 */
        @Volatile
        var isServiceRunning: Boolean = false

        /**
         * App 是否有界面在前台。
         *
         * 为 false 时进度广播会被跳过，避免息屏时白白发广播唤醒 UI。
         * **唯一的外部写入口**，由 `MyApplication` 的生命周期回调维护。
         */
        @Volatile
        var appVisible: Boolean = true

        /** 供 UI 显示"正在播放"用：优先用服务自己的记录，跨列表依然可靠。 */
        fun currentPlayingBeanForUi(): MusicBean? = serviceSession?.bean

        /**
         * 服务持有当前会话；服务没起来时为 null。
         *
         * 仅用于 [currentPlayingBeanForUi] 这类纯读场景——不要用它去驱动播放。
         */
        @Volatile
        private var serviceSession: PlaybackSession? = null

        /**
         * 用户点歌：整表换队列。
         *
         * 静态入口是必须的：UI 在服务还没起来时就要推队列，且顺序不保证。
         */
        fun setQueue(list: List<MusicBean>) {
            PlayQueue.setQueue(list, serviceSession?.bean)
        }

        /** 列表原地刷新：新列表里没有正在播的歌时放弃这次同步。 */
        fun syncQueue(list: List<MusicBean>) {
            PlayQueue.syncQueue(list, serviceSession?.bean)
        }

        fun pauseForVideoPlayback(context: Context) {
            if (!isServiceRunning) return
            bestEffort {
                context.startService(Intent(context, MusicPlayerService::class.java).apply {
                    action = ACTION_PAUSE_FOR_VIDEO
                })
            }
        }

        fun refreshProgressSetting(context: Context) {
            if (!isServiceRunning) return
            bestEffort {
                context.startService(Intent(context, MusicPlayerService::class.java).apply {
                    action = ACTION_REFRESH_PROGRESS_SETTING
                })
            }
        }

        fun refreshAudioQuality(context: Context) {
            if (!isServiceRunning) return
            bestEffort {
                context.startService(Intent(context, MusicPlayerService::class.java).apply {
                    action = ACTION_UPDATE_AUDIO_QUALITY
                })
            }
        }

        /**
         * 重命名 / 恢复原名之后调用：让通知栏、锁屏与播放状态广播跟上新曲名。
         *
         * 服务没起来时**什么都不做**：此时没有任何出口存在（通知栏、媒体会话都没建），
         * 曲名在下一次起播时会按新映射现算，不需要补推。
         */
        fun refreshCurrentTrackInfo(context: Context) {
            if (!isServiceRunning) return
            bestEffort {
                context.startService(Intent(context, MusicPlayerService::class.java).apply {
                    action = ACTION_REFRESH_TRACK_INFO
                })
            }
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

    /** restorePlayState 是否已经跑过（两处调用点只允许生效一次）。 */
    private var restoreDone = false

    private var notifyProgressToSession = true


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
        ticker = ProgressTicker(this, mainHandler, tickerState)
        lyrics = Lyrics(this, mainHandler) { notifications.update(session.displayName ?: return@Lyrics, holder.playing()) }

        initWifiLock()
        NotificationHelper.createMediaChannel(this, CHANNEL_ID, R.string.channel_music, R.string.channel_music_desc)
        mediaSessionManager.init(this, this)

        session.playMode = SpUtils.PlayMode.entries.getOrNull(SpUtils.getPlayMode(this))
            ?: SpUtils.PlayMode.SINGLE_LOOP
        notifyProgressToSession = SpUtils.isVideoNotifyProgressEnabled(this)

        // 重建全量列表并恢复上次播放位置。
        //
        // 但 **restorePlayState() 必须等列表建好之后再跑**：它靠"上次的歌名能不能在
        // 当前队列里找到"来决定恢复到什么状态。列表还是空表时它必然找不到，于是走
        // 异步的"去收藏里查"分支——等收藏查到并回主线程时，队列早已被填满，
        // 两者交错会把 currentPlayingBean / currentPlayingIndex 设成"有效但未播放"
        // 的中间态。界面据此认为有歌可播，一次媒体按键就会真的开播。
        //
        // 这里的所有磁盘动作都在 io 线程：缓存索引预热、改名表重建、全量列表构建。
        // 以前这三件事有两件在 onCreate 主线程上，冷启 + 外部存储慢时直接掉帧。
        val needRebuild = PlayQueue.currentQueue().isNullOrEmpty()
        AppExecutors.io.execute {
            CacheManager.refreshAudioIndex()
            DataFileUtils.initRenameMap()
            val full = if (needRebuild) queue.buildFullListBlocking() else null
            mainHandler.post {
                // 列表构建要读全量 JSON，慢盘上可能跑到 onDestroy 之后。此时再去
                // 写会话状态、刷通知就是对着一个已销毁的服务操作了。
                if (!isServiceRunning) return@post
                if (full != null) PlayQueue.setQueue(full, session.bean)
                holder.setLooping(session.playMode == SpUtils.PlayMode.SINGLE_LOOP)
                restorePlayState()
            }
        }
    }

    // ==================================================================
    // 命令总线
    // ==================================================================

    /**
     * 命令分发。
     *
     * 注意：这个方法是"命令总线"，不是状态机入口——同一个 action 在不同状态下
     * 可能走完全不同分支（例如 [ACTION_PLAY] 在 toggleIfCurrent / 指定位置 /
     * 暂停恢复 / 文件模式 四种情况下行为都不一样）。
     *
     * 末尾统一返回 START_STICKY，让系统在内存回收后重建服务并触发 [restorePlayState]
     * 续播。**不要**再加 `onTaskRemoved` 里自拉起的覆写：Android 12+ 从后台启动
     * 前台服务必然抛 `ForegroundServiceStartNotAllowedException`，那条路径纯耗电零收益。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 进来就先无条件进前台：系统对 startForegroundService() 只给 5 秒，把
        // startForeground 挂在后面的异步恢复流程上必然偶发超时崩溃。
        //
        // 但标题/播放态必须取**服务里现成的会话状态**，不能让 present 层自己造一个
        // "无播放"占位：服务因 stopWithTask=false 在退出应用后仍然存活，重进时这里
        // 会被再调一次，用占位文案会把已经在通知栏里的真实曲名冲掉，而随后
        // restorePlayState() 因 restoreDone 直接返回、暂停态又没有 tick 循环，
        // 再没有任何路径能把它改回来。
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
                // 系统重建（START_STICKY）或裸 startService：恢复状态即可。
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
                session.isUserPaused = true
                pausePlay()
            }
            ACTION_PREV -> {
                session.isUserPaused = false
                queue.playPrev()
            }
            ACTION_NEXT -> {
                session.isUserPaused = false
                queue.playNext()
            }
            ACTION_STOP -> stopPlay()
            ACTION_PAUSE_FOR_VIDEO -> pausePlay()
            ACTION_REFRESH_PROGRESS_SETTING -> {
                notifyProgressToSession = SpUtils.isVideoNotifyProgressEnabled(this)
                refreshProgressDisplay()
            }
            ACTION_UPDATE_AUDIO_QUALITY -> reloadCurrentWithNewQuality()
            ACTION_REFRESH_TRACK_INFO -> republishCurrentTrackInfo()
            ACTION_SWITCH_MODE -> {
                val mode = intent.getIntExtra(EXTRA_MODE, SpUtils.PlayMode.SINGLE_LOOP.ordinal)
                // 越界下标会让 onStartCommand 抛出 AIOOBE 直接崩服务进程，这里必须兜住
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

    /**
     * 播放命令的四种形态（顺序与原实现一致，不可重排）。
     *
     * 1. 点的是当前这首 → 切换播放/暂停
     * 2. 指定了下标 → 播那一首
     * 3. 当前是暂停态 → 续播
     * 4. 其余 → 用各种兜底把"上次那首"找回来重播
     */
    private fun handlePlayCommand(intent: Intent) {
        val position = intent.getIntExtra(EXTRA_POSITION, -1)
        val toggleIfCurrent = intent.getBooleanExtra(EXTRA_TOGGLE_IF_CURRENT, false)
        session.isUserPaused = false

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
            // 队列里找不到（例如刚从歌单播完、首页又把歌曲库推回来过）时，
            // 先用服务自己记下的那首歌重播；这一步能救回"只在歌单里存在"的歌曲，
            // 避免它被误判成已失效。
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
        // 还没 prepare 完时 seekTo 会被吞掉（或抛 IllegalStateException），
        // 于是进度条被拉回 0——用户要拖两次才行。先记账，onPrepared 里补做。
        if (!holder.isPrepared) {
            session.pendingSeekPosition = seekPos
            return
        }
        holder.seekTo(seekPos)
        // 给 MediaPlayer 一点时间把位置落定，再广播新的进度
        mainHandler.postDelayed({ broadcastProgress(forcePlaying = null) }, 80)
    }

    // ==================================================================
    // PlayQueue.Host
    // ==================================================================

    override fun playIndex(index: Int) {
        val list = PlayQueue.currentQueue() ?: return
        if (index < 0 || index >= list.size) return
        // 换到主列表里的另一首：B 站解析状态必须清空。
        // 不清的话上一首的 bvid / 备选地址 / 熔断计数会被带过来，
        // 表现是"新歌第一次失败就直接跳过"，或者旧 URL 混进新歌的备选列表。
        biliUrls.clear()
        session.currentBean = null
        queue.enterMainMode()
        val bean = list[index]
        queue.publishIndex(index)
        startTrack(bean, index, isFileMode = false, autoCache = true)
    }

    override fun playBean(bean: MusicBean) {
        // 收藏历史里的歌：先把历史列表准备好（已经加载过就直接复用），再起播。
        //
        // 顺序很重要：历史列表决定"下一首/上一首"在哪个取值域里走。先起播再加载，
        // 会出现"刚点收藏里的歌，按下一首却跳回主列表"的错位——因为加载回调到达时
        // startTrack 已经把 mode 切回 MAIN 了。这里用同一个代际号串起来。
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

    // ==================================================================
    // 起播
    // ==================================================================

    /**
     * 起播一首曲目的唯一入口。
     *
     * 只用于"切到一首（可能是新的）曲目"。重试同一首由
     * [PlaybackResolver.retry][com.tilixibiesi.service.playback.PlaybackResolver] 负责，
     * 那条路径走 `resetForNewTrack`（不清失败计数），与这里用 `resetForNextTrack`
     * 的区别正是无限重试能不能被终止的关键。
     *
     * @param isFileMode true 表示直接播磁盘上的路径（文件模式），不走缓存/B 站解析
     */
    private fun startTrack(
        bean: MusicBean,
        index: Int,
        isFileMode: Boolean,
        autoCache: Boolean,
        filePath: String? = null
    ) {
        val gen = session.nextGeneration()
        if (isFileMode && filePath != null) {
            // 保留已加载的文件列表：playFile 既用于"用户点了某个文件"，也用于
            // PlayQueue 的"下一首/上一首"。如果这里把列表重置成单元素，
            // 后一种用途就永远只能原地循环。
            queue.markFileMode(filePath, bean.musicName)
            session.resetForNewTrack(null, File(filePath).name)
            session.queueMode = PlaybackSession.QueueMode.FILE
        } else {
            session.resetForNextTrack(bean, bean.musicName)
            session.isPlaying = true
        }
        syncStatics()
        ticker.stop()
        holder.reset()
        clearLyricState()
        // [P0-4] 起播前申请焦点，但**不因结果非 GRANTED 就中止**：这里的 prepare 是异步的，
        // 真正出声发生在 onPrepared，那时会用 focus.isHeld 做最终判决。这里只是尽早发起
        // 申请——DELAYED 时 FocusController 会记下 pendingResumeOnGain，系统回 GAIN 就续播。
        // 继续寻址而不 return 的理由：地址解析/缓存命中本身与音频路由无关，把播放器准备好
        // 之后停在"就绪但暂停"的位置，用户再点播放是瞬时的；这比"什么都没准备、再点一次
        // 又要等一轮解析"体验更好，也不会在无焦点时出声。
        val focusResult = focus.requestForPlayback()
        if (focusResult != AudioFocusController.Result.GRANTED) {
            AppLog.d(TAG, "起播时焦点未立即授予($focusResult)，将停在暂停态等待")
        }

        if (isFileMode && filePath != null) {
            resolver.resolveAndPlay(bean, gen, autoCache = false)
            // 文件列表首次为空时异步补齐（原来这里是主线程 listFiles + sort）
            if (queue.fileList.size <= 1) {
                queue.loadFileListAsync(gen, session::isCurrent, filePath) { _, _ -> }
            }
            return
        }

        resolver.resolveAndPlay(bean, gen, autoCache)
    }


    // ==================================================================
    // MediaPlayerHolder.Listener
    // ==================================================================

    override fun onPrepared() {
        // 真的放出来了：这一带的坏运气到此为止（errorCount / 失败集合都清零）。
        session.onTrackPrepared()

        var resumeTarget = -1
        var startPlaying = true
        if (session.pendingResumePosition >= 0) {
            resumeTarget = session.pendingResumePosition
            startPlaying = session.pendingResumePlaying
            session.pendingResumePosition = -1
            session.pendingResumePlaying = false
        }

        // ---- [P0-4] 出声前的最后一道焦点判决 ----
        // startTrack 里的 focus.requestForPlayback() 只是**发起**申请，而 prepare 是异步的：
        // 结果可能几秒后才回来。这期间焦点可能从未授予（通话/导航占用 → DELAYED 或 FAILED），
        // 或已经被别的应用拿走。旧实现不看结果就 holder.start()，于是"通话中点了播放，
        // 声音直接从听筒/外放挤出来"。这里用 FocusController.isHeld（权威的"此刻是否持有
        // 焦点"）做最终判断，而不是去猜申请时的返回值。
        //
        // 注意 isHeld 与 pendingResumeOnGain 的分工：若当初返回 DELAYED，
        // pendingResumeOnGain 已被 FocusController 置 true，系统回 GAIN 时会走
        // onFocusGainResume → resumePlay 自动续播，所以这里不需要自己排定时器。
        var pendingFocusResume = false
        if (startPlaying && !focus.isHeld) {
            AppLog.d(TAG, "prepare 完成但未持有音频焦点，保持暂停等待续播")
            startPlaying = false
            // 只有"系统稍后会授予"（DELAYED）时才有续播机会：
            // pendingResumeOnGain 为 true 表示 onFocusGainResume 会被调用。
            pendingFocusResume = focus.pendingResumeOnGain
        }

        // 未获焦点就**根本不调 start()**：先 start 再 pause 会漏出一声爆音。
        if (startPlaying) holder.start()
        if (resumeTarget > 0 && resumeTarget < holder.durationMs()) {
            holder.seekTo(resumeTarget)
        }
        if (session.pendingSeekPosition >= 0) {
            val target = session.pendingSeekPosition
            session.pendingSeekPosition = -1
            // 不再用 target < duration 过滤：目标值来自进度条，可能因为"还没拿到真实
            // 时长"而略微超出，MediaPlayer 自己会夹到末尾。以前这里直接丢掉，
            // 用户就必须再拖一次。
            if (target > 0) {
                holder.seekTo(target.coerceAtMost(holder.durationMs().toInt().coerceAtLeast(0)))
            }
        }
        // 旧实现在这里有一个无条件的 `if (!startPlaying) holder.pause()`：那是因为它先
        // 无条件 start() 再按 pendingResumePlaying 回退。现在 start() 本身就有条件，
        // "恢复成暂停态"这条路径从未 start 过，不需要 pause()，也就少一次状态切换。

        session.isPlaying = startPlaying
        session.isPaused = !startPlaying
        // pendingFocusResume 时**不能**记成 isUserPaused：那个标记的含义是"用户主动暂停"，
        // 而这里恰恰是"用户想听、只是暂时没焦点"。记错会让 onFocusGainResume 直接 return，
        // 导致延迟授予后永远不续播。
        session.isUserPaused = !startPlaying && !pendingFocusResume
        syncStatics()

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
            updateBiliCacheForQualityIfNeeded(bean)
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
     * 播放器错误：换备选地址 → 重解析 → 放弃本首 → 换下一首。
     *
     * ### 终止性（本次修复的重点）
     * 重构前这里每一条路径都会把 `errorCount` 或熔断计数清零，单曲队列时
     * `出错 → 重试 → 清零 → 换下一首（还是同一首）→ 出错` 可以无限转，
     * 每轮还发一次 B 站解析请求，UI 一直显示"播放中"。
     *
     * 现在所有失败路径都只通向 [PlaybackResolver.onFailure] 一个方法，清零点只有
     * [PlaybackSession.onTrackPrepared]（真的播出来了）和 [PlaybackSession.resetForNextTrack]
     * （主动跳新曲目）两处，可以被静态审查。
     */
    override fun onError(what: Int, extra: Int): Boolean {
        flushStatsIfReady()
        ticker.stop()
        session.isPaused = false
        session.isUserPaused = false
        session.isPlaying = false
        syncStatics()
        // MediaPlayer 进入 Error 态后不再接受 setDataSource，只能重建
        holder.recreate()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_ERROR, 0)
        sendPlayStateBroadcast(false, session.displayName ?: "")

        // 没有任何"用户想播放"的意图时，这里只做状态复位，绝不自动挑歌开播。
        // 冷启动时 MediaPlayer 处于 Idle 态，系统可能先回一个 -38(UNKNOWN)，
        // 走下面的兜底逻辑就会把"启动"变成"播放"。
        if (!session.userInitiatedPlayback) {
            AppLog.d(TAG, "onError($what/$extra) 但用户未发起播放，本次忽略")
            return true
        }

        AppLog.d(TAG, "onError(what=$what, extra=$extra)")
        resolver.onFailure("播放器错误 $what/$extra")
        return true
    }

    /**
     * 放弃当前曲目，换下一首——或者，如果已经"放弃到不能再看下去"，停播。
     *
     * 这里是无限重试的最终闸门，两个条件是**或**关系：
     * 1. 连续放弃了 [STREAK_LIMIT] 首（收藏历史上千条时靠这条）；
     * 2. 主队列里每一首都已在失败集合里（小队列时靠这条精确判定）。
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

    // ==================================================================
    // FocusController.Listener
    // ==================================================================

    override fun onFocusGainResume() {
        if (!session.isPaused || session.isUserPaused) return
        resumePlay()
    }

    override fun onFocusLossPause() {
        if (!holder.playing()) return
        holder.pause()
        session.isPaused = true
        session.isPlaying = false
        syncStatics()
        ticker.stop()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, holder.positionMs(), 0f)
        sendPlayStateBroadcast(false, session.displayName ?: "")
        notifications.update(session.displayName ?: "", false)
    }

    /**
     * 焦点被永久拿走（别的播放器长期占用）。
     *
     * 要不要放弃焦点**由 [FocusController] 的策略决定**，这里不能无条件 abandon：
     * - 打断模式：放弃焦点，等用户手动恢复（这就是"打断"的语义）；
     * - 完全/独占模式：保持原有行为——焦点被占走是系统行为，abandon 与否都一样，
     *   而保留请求对象是为了让 300ms 重抢那一步还能用。
     *
     * 因此判断交给控制器（[FocusController.shouldAbandonOnPermanentLoss]），
     * 服务只负责停播。
     */
    override fun onFocusLossPermanent() {
        onFocusLossPause()
        if (focus.shouldAbandonOnPermanentLoss()) focus.abandon()
    }

    /**
     * 设置页切换"音频焦点模式 / 通话音量优化"后的落地动作。
     *
     * ### 两件事，顺序不能反
     * 1. [FocusController.init]：重量级，先丢弃旧的 `AudioFocusRequest` 再按新设置重建；
     * 2. 刷新播放器音频属性（[P1]）。`MediaPlayer.setAudioAttributes()` **只在 Idle 态
     *    可调用**，播放中调用会抛 `IllegalStateException`——旧实现用 runCatching 吞掉，
     *    于是"设置保存成功、实际没生效"且没有任何反馈。
     *
     * 这里按 [MediaPlayerHolder.AudioAttributesResult] 分流：
     * - [MediaPlayerHolder.AudioAttributesResult.APPLIED]：播放器本来就在 Idle 态，改完即可；
     * - [MediaPlayerHolder.AudioAttributesResult.RECREATED]：播放器非 Idle 被换掉了，
     *   **必须重新 prepare 才能恢复出声**。用 `pendingResumePosition/Playing` 让
     *   `onPrepared` 回到原位置，用户听感上只是"顿一下"而不是"停了"；
     * - [MediaPlayerHolder.AudioAttributesResult.UNAVAILABLE]：播放器不可用，什么也不做。
     *
     * 焦点也重新申请一次（仅在真的在播时）：`focus.init()` 刚才已经 abandon 掉了旧请求，
     * 不重新申请的话，改个设置就会让当前播放失去焦点保护，下一次通话打断再也收不到通知。
     */
    private fun applyFocusModeChange() {
        focus.init()

        // 换实例会打断播放，所以位置与播放状态必须在切换之前取。
        val wasPlaying = holder.playing()
        val resumePosition = holder.positionMs()

        when (holder.refreshAudioAttributes()) {
            MediaPlayerHolder.AudioAttributesResult.RECREATED -> {
                // 播放器已被换成 Idle 态的新实例，数据源没了：用同一个地址重新挂上。
                if (session.displayName == null) return
                // 位置与"是否要出声"先记账，onPrepared 会消费它们。
                session.pendingResumePosition = resumePosition.toInt()
                session.pendingResumePlaying = wasPlaying
                if (wasPlaying) {
                    // 关键：`focus.init()` 已经 abandon 掉旧请求（isHeld 归 false），
                    // 不在这里重新申请的话，onPrepared 的焦点判决会一律拒绝出声，
                    // 表现为"改一下设置就再也不播了"。
                    val result = focus.requestForPlayback()
                    if (result != AudioFocusController.Result.GRANTED) {
                        // 拿不到焦点就干脆不要出声：把 pendingResumePlaying 清成 false，
                        // 让 onPrepared 直接落成暂停态（pendingResumeOnGain 由
                        // FocusController 维护，系统回 GAIN 时仍会续播）。
                        AppLog.d(TAG, "改设置后申请焦点未授予($result)，本次不续播")
                        session.pendingResumePlaying = false
                    }
                }
                if (!holder.reprepareLast()) {
                    AppLog.d(TAG, "刷新音频属性后重新准备失败，当前曲目无法续播")
                    session.pendingResumePosition = -1
                    session.pendingResumePlaying = false
                    session.isPlaying = false
                    session.isPaused = true
                    syncStatics()
                    ticker.stop()
                    notifications.update(session.displayName ?: "", false)
                } else {
                    // 重新 prepare 期间通知栏/广播要如实反映"没在出声"，否则用户会看到
                    // 一个"显示播放中但没声音"的假状态。
                    session.isPlaying = false
                    session.isPaused = false
                    syncStatics()
                    notifications.update(session.displayName ?: "", false)
                }
            }

            MediaPlayerHolder.AudioAttributesResult.APPLIED -> {
                // 播放器没被换，只是换了属性。`focus.init()` 已 abandon 旧请求，
                // 正在播就必须补一次申请，否则当前播放会在无焦点保护下裸奔：
                // 下一次通话打断收不到回调，声音会一直往通话里灌。
                if (wasPlaying && session.displayName != null) {
                    val result = focus.requestForPlayback()
                    if (result != AudioFocusController.Result.GRANTED) {
                        // 属性已经生效，但此刻拿不到焦点：立刻停声，等 onFocusGain 续播。
                        // 不这么做的话，"通话中改设置"会变成"通话中突然外放"。
                        AppLog.d(TAG, "改设置后申请焦点未授予($result)，先暂停等待")
                        holder.pause()
                        session.isPaused = true
                        // 不能记成用户主动暂停：onFocusGainResume 用它做闸门。
                        session.isUserPaused = false
                        session.isPlaying = false
                        syncStatics()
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

    // ==================================================================
    // 播放控制
    // ==================================================================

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
     * 续播。
     *
     * ### [P0-4] 焦点结果**必须**被尊重
     * 旧实现在这里调完 `requestForPlayback()` 就把返回值丢掉，接着无条件 `holder.start()`。
     * 后果：通话中 / 导航播报中（申请结果是 `DELAYED`）点播放，声音会立刻挤出来；
     * 被别的应用永久占了焦点（`FAILED`）时也一样——**"暂停"这个动作被完全绕过**。
     *
     * 现在按三态分流：
     * - [AudioFocusController.Result.GRANTED]：正常续播；
     * - [AudioFocusController.Result.DELAYED]：**不出声**，保持暂停，只记状态等系统回调。
     *   `FocusController` 内部已经把 `pendingResumeOnGain` 置 true，系统回 `GAIN` 时
     *   会走 [onFocusGainResume] → 回到本方法并拿到 GRANTED 完成续播；
     * - [AudioFocusController.Result.FAILED]：同样不出声，保持暂停，等用户重新点。
     *
     * 关键细节：DELAYED 分支**不能**把 `isUserPaused` 置 true。它的语义是"用户主动暂停"，
     * 而 [onFocusGainResume] 恰恰用 `isUserPaused` 做闸门；置错就永远等不到续播。
     */
    private fun resumePlay() {
        if (!session.isPaused) return
        val focusResult = focus.requestForPlayback()
        if (focusResult != AudioFocusController.Result.GRANTED) {
            // 不出声：只把"想播但没授权"的状态落地，并让通知栏如实显示暂停。
            // 这里不释放 WiFi 锁（本来就是没播的暂停态），也不 ticker.start()。
            AppLog.d(TAG, "续播申请焦点未授予($focusResult)，保持暂停等待系统回调")
            session.isPaused = true
            session.isUserPaused = false
            session.isPlaying = false
            syncStatics()
            ticker.stop()
            mediaSessionManager.updatePlaybackState(
                PlaybackState.STATE_PAUSED, holder.positionMs(), 0f
            )
            notifications.update(session.displayName ?: "", false)
            savePlayState()
            return
        }
        if (!holder.start()) return
        session.isPaused = false
        session.isUserPaused = false
        session.isPlaying = true
        syncStatics()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, holder.positionMs(), 1.0f)
        val name = session.displayName ?: ""
        sendPlayStateBroadcast(true, name)
        notifications.update(name, true)
        ticker.start()
        acquireWifiLock()
        savePlayState()
    }

    /**
     * 暂停。
     *
     * **用户主动暂停时释放音频焦点**：不释放的话，焦点一直挂在本应用上，别的播放器
     * 起播时会因为抢不到焦点而静音，用户体验上就是"暂停了音乐，别的应用还是没声音"。
     * 被焦点事件打断导致的暂停（[onFocusLossPause]）不走这里，那条路径要留着焦点等续播。
     */
    private fun pausePlay() {
        if (!holder.playing()) return
        holder.pause()
        session.isPaused = true
        session.isUserPaused = true
        session.isPlaying = false
        syncStatics()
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
        holder.reset()
        biliUrls.clear()
        clearLyricState()
        session.resetForStop()
        syncStatics()
        queue.clearHistory()
        stopForeground(STOP_FOREGROUND_REMOVE)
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
     * 单曲循环：原地重新开始。
     *
     * ### [P0-4] 必须先拿焦点、再出声（顺序与旧实现相反）
     * 旧实现是先 `seekTo(0)` + `start()` **再**申请焦点，两个问题：
     * 1. 申请结果被丢弃，通话中单曲循环会一直往通话里灌歌；
     * 2. 先 start 后申请，等于"先出声再问许可"，被打断时已经漏出一段声音。
     *
     * 现在先申请、拿到 GRANTED 才 seek + start；否则停在曲首保持暂停，等
     * [onFocusGainResume] 续播（此时 `isPaused` 为 true 正是续播的入口条件）。
     */
    private fun restartFromStart() {
        val focusResult = focus.requestForPlayback()
        if (focusResult != AudioFocusController.Result.GRANTED) {
            AppLog.d(TAG, "单曲循环重播申请焦点未授予($focusResult)，停在曲首等待")
            // 位置回到曲首但仍保持暂停：用户看到的是"从头开始但暂停"，
            // 而不是"循环卡住不动"。
            holder.seekTo(0)
            session.isPaused = true
            session.isUserPaused = false
            session.isPlaying = false
            syncStatics()
            ticker.stop()
            mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, 0)
            sendPlayStateBroadcast(false, session.displayName ?: "")
            notifications.update(session.displayName ?: "", false)
            savePlayState()
            return
        }
        holder.seekTo(0)
        holder.start()
        ticker.start()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, 0)
        acquireWifiLock()
    }

    private fun switchPlayMode(newMode: SpUtils.PlayMode) {
        session.playMode = newMode
        SpUtils.savePlayMode(this, newMode.ordinal)
        sendPlayModeBroadcast()
        holder.setLooping(newMode == SpUtils.PlayMode.SINGLE_LOOP)
        notifications.update(session.displayName ?: "", holder.playing())
    }

    /** 换音质重播当前曲目。 */
    private fun reloadCurrentWithNewQuality() {
        val bean = session.currentBean ?: return
        val downloadedPath = bean.localPath
        if (bean.isDownloaded && downloadedPath != null && File(downloadedPath).exists()) return
        resolver.reloadWithNewQuality(bean, holder.positionMs().toInt(), holder.playing())
    }

    private fun updateBiliCacheForQualityIfNeeded(bean: MusicBean) {
        resolver.refreshCacheQuality(bean)
    }

    /**
     * 直连收藏历史里的某一首（按显示名查找）。
     *
     * 旧实现每次切歌都同步重读整份收藏 JSON；现在查找在 io 线程、播放回主线程。
     */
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

    // ==================================================================
    // 恢复播放状态
    // ==================================================================

    /**
     * 恢复"上次播到哪首"。
     *
     * 只恢复**暂停态**：把曲目与进度摆好，但绝不自动开播。
     *
     * 幂等：本方法会从两处被调用（onCreate 的异步列表就绪回调、以及无 action 的
     * onStartCommand）。两处都会跑一次，如果不去重，第二次会把用户刚点开的歌
     * 覆盖回"上次那首"。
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
            // 传入的是**原始名**：展示名由会话现算，因此"上次退出后用户改过名"这种情况
            // 恢复出来的就是新名字，不必等下一次起播才自愈。
            session.resetForNewTrack(list[index], list[index].musicName)
            session.isPlaying = false
            session.userInitiatedPlayback = false
            queue.enterMainMode()
            syncStatics()
            publishRestoredState()
            return
        }

        // 不在主队列里：去收藏历史里找（异步，避免主线程解析整份 JSON）
        AppExecutors.io.execute {
            val history = queue.loadHistoryBlocking()
            val biliBean = history.firstOrNull {
                DataFileUtils.matchesName(it.musicName, savedDisplayName)
            }
            mainHandler.post {
                // 同上：读整份收藏 JSON 可能跨过 onDestroy，落地前先确认服务还在。
                if (!isServiceRunning) return@post
                if (biliBean != null) {
                    queue.enterHistoryMode(history, biliBean)
                    session.resetForNewTrack(biliBean, biliBean.musicName)
                    session.isPlaying = false
                    session.userInitiatedPlayback = false
                    syncStatics()
                    publishRestoredState()
                } else {
                    SpUtils.savePlayState(this, null, false)
                    notifications.update(LanguageUtils.getString(this, R.string.song_not_exists), false)
                }
            }
        }
    }

    /**
     * 把"恢复出来的暂停态"一次性发布到所有出口：通知栏、UI 广播、媒体会话、持久化。
     *
     * ### 为什么必须收成一个方法
     * 恢复有两处成功分支（主队列命中 / 收藏历史命中），原先各自手写同一串调用，
     * 而且**都漏了媒体会话**：
     *
     * `onCreate` 里 [mediaSessionManager] 刚 `init()` 完是 `STATE_NONE` 且无 metadata，
     * 如果恢复时不补齐，锁屏/快捷设置的媒体面板会一直显示"无曲目"，
     * 而应用内播放栏读的是服务静态字段、显示正常 —— 又是一个"系统与应用内不同步"。
     * 收成一个出口后，新增出口只改一处，不会再出现某条分支漏调的情况。
     *
     * 曲名不再作为参数传入：两条分支都已经把原始名写进会话，展示名现算即可，
     * 少一个"两个调用点各自传对名字"的负担。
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
     * 当前曲目**展示名变了**（用户重命名 / 恢复原名）之后重发一遍对外状态。
     *
     * ### 为什么必须有这个出口
     * 曲名在会话里是现算的（见 [PlaybackSession.displayName]），所以服务内部各处读到的
     * 立刻就是新名字；但**通知栏标题、锁屏元数据、播放状态广播都是推送出去的**，
     * 只在换歌与播放态变化时写。重命名不属于这两者，于是：
     * - 系统通知栏与锁屏停在旧曲名，直到下一次碰巧有别的推送；
     * - 界面按展示名反查"正在播放的那首"全部落空——封面空白、列表不再高亮；
     * - 播放态一经暂停就没有 tick 循环，而恢复播放（[publishRestoredState] 走的也是
     *   持久化的旧值）更不会自愈，表现为"暂停一下名字就退回去了"。
     *
     * 所以这里按当前真实的播放态把三个出口重发一次：这是唯一需要"主动推送"的时机，
     * 也是把它做成一条命令、而不是让 UI 各处各自刷新一遍的原因——后者永远会漏掉
     * 系统侧的两个出口。
     */
    private fun republishCurrentTrackInfo() {
        val name = session.displayName ?: return
        // 用会话里的播放态而不是 holder.playing()：后者在缓冲期间会短暂返回 false，
        // 重发一次通知就会把播放按钮翻成"播放"，看着像自己按了暂停。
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

    // ==================================================================
    // 进度、广播、通知
    // ==================================================================

    private fun currentPositionMs(): Long = if (holder.isPrepared) holder.positionMs() else 0L

    private fun resolveDurationMs(): Long {
        val fromPlayer = holder.durationMs()
        if (fromPlayer > 0) return fromPlayer
        // 回退必须优先用 session.bean 而不是队列下标：队列会被整表替换，
        // 下标随时可能指向别的歌。
        val bean = session.bean ?: PlayQueue.currentQueue()?.getOrNull(PlayQueue.currentQueueIndex()) ?: return 0L
        return if (bean.duration > 0) bean.duration * 1000L else 0L
    }

    /**
     * 同步会话状态到 companion 的静态字段。
     *
     * 现在只剩 [isPlaying] 与 [currentPlayingIndex] 需要同步：曲名两个字段改成从
     * [serviceSession] 派生，重命名后立刻就是新值，不依赖任何一次"记得调它"的推送。
     */
    private fun syncStatics() {
        isPlaying = session.isPlaying
        currentPlayingIndex = PlayQueue.currentQueueIndex()
    }

    /**
     * 立即广播一帧播放进度。
     *
     * **这里曾经是崩溃点**：旧实现直接读 `mp.duration` / `mp.currentPosition`，
     * 而本方法由 `postDelayed(80)` 调度——这 80ms 内用户切歌会 `reset()` 播放器，
     * 读取随即抛 `IllegalStateException`。现在全部走 [MediaPlayerHolder] 的守卫访问器。
     */
    private fun broadcastProgress(forcePlaying: Boolean?) {
        var duration = holder.durationMs().toInt()
        if (duration <= 0) duration = resolveDurationMs().toInt()
        val position = currentPositionMs().toInt()
        val playing = forcePlaying ?: session.isPlaying

        Intent(BROADCAST_PLAY_STATE).apply {
            putExtra(EXTRA_CURRENT_POSITION, position)
            putExtra(EXTRA_DURATION, duration)
            putExtra(EXTRA_IS_PLAYING, playing)
            // 带上曲目名：歌单详情页刚打开时若不吃这一帧，标题/封面会停在上一首。
            session.displayName?.let { putExtra(EXTRA_MUSIC_NAME, it) }
            setPackage(packageName)
            sendBroadcast(this)
        }
        notifications.tick(session.displayName, playing, position.toLong())
    }

    private fun refreshProgressDisplay() {
        val name = session.displayName ?: return
        mediaSessionManager.setTrackMetadata(name, resolveDurationMs(), force = true)
        val playing = holder.playing()
        mediaSessionManager.updatePlaybackState(
            if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
            holder.positionMs(),
            if (playing) 1.0f else 0f
        )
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

    // ==================================================================
    // 歌词
    // ==================================================================

    /** 通知副标题：委托给 [Lyrics]，无歌词时给"正在播放/已暂停"。 */
    private fun notificationContentText(isPlaying: Boolean, positionMs: Long): String =
        lyrics.lineAt(positionMs, isPlaying)

    private fun clearLyricState() {
        lyrics.clear()
        notifications.reset()
    }

    // ==================================================================
    // 播放器配置与 Wi-Fi 锁
    // ==================================================================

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
     * 只持一个带超时的 WiFi 锁。
     *
     * CPU 唤醒交给 `MediaPlayer.setWakeMode`，本类不再自己 `acquire()` 无超时的
     * PARTIAL_WAKE_LOCK——那种锁只要有一条异常路径漏了 release 就会一直持到服务结束，
     * 是典型的耗电来源。
     */
    private fun acquireWifiLock() {
        if (!this::wifiLock.isInitialized || wifiLock.isHeld) return
        wifiLock.acquire()
        // WifiLock 的公开 API 没有 acquire(timeout) 重载，只能自己看门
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

    private fun initWifiLock() {
        val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        // WIFI_MODE_FULL_HIGH_PERF 已废弃；LOW_LATENCY 是官方给流媒体的替代项
        wifiLock = wifiManager.createWifiLock(
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY,
            "TilixiBiesiMusic:WifiLock"
        )
        wifiLock.setReferenceCounted(false)
    }

    // ==================================================================
    // 统计与持久化
    // ==================================================================

    private fun flushStatsIfReady() {
        PlaybackStatsWriter.flush()
    }

    private fun savePlayState() {
        SpUtils.savePlayState(this, session.displayName, session.isPlaying)
    }

    // ==================================================================
    // MediaSessionCallback
    // ==================================================================

    override fun onPlayRequested() {
        if (session.isPaused) {
            resumePlay()
            return
        }
        // 没有任何"已选定"的曲目时，不主动挑一首播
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
     * 锁屏/车机/手表拖进度条走这里。
     *
     * 与 [handleSeekCommand] 保持同一套保护：没 prepare 完就记账让 onPrepared 补做，
     * 已 prepare 才真正 seek，并且夹到有效区间。旧实现直接裸调 `seekTo`，
     * 在 Idle 态（例如刚 onError 重建播放器之后）会抛 `IllegalStateException` 崩掉进程。
     */
    override fun onSeekToRequested(pos: Long) {
        if (!holder.isPrepared) {
            session.pendingSeekPosition = pos.toInt()
            return
        }
        val duration = holder.durationMs()
        val safe = pos.coerceIn(0L, duration).toInt()
        holder.seekTo(safe)
        val playing = holder.playing()
        mediaSessionManager.updatePlaybackState(
            if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
            safe.toLong(),
            if (playing) 1.0f else 0f
        )
        notifications.tick(session.displayName, playing, safe.toLong())
    }

    // ==================================================================
    // 生命周期
    // ==================================================================

    // ==================================================================
    // PlaybackResolver.Source / ProgressTicker.State
    // ==================================================================

    /** 解析器需要宿主做的事：起播、推进、放弃、判断播放意图、判断是否还活着。 */
    private val resolverSource = object : PlaybackResolver.Source {
        override fun prepare(path: String, headers: Map<String, String>): Boolean =
            holder.prepare(path, headers)

        /**
         * [P0-1] 服务是否仍然存活。
         *
         * 用 companion 的 [isServiceRunning] 判断：它在 `onCreate` 首行置 true、
         * `onDestroy` 首行置 false，且是 `@Volatile`，所以被 io 线程投递回主线程的
         * 回调读到的值是最新的。
         *
         * 注意判断依据**不能**用 `serviceSession != null`：那个字段在 onDestroy 末尾
         * 才置 null，而且在 onCreate 里也晚于 isServiceRunning 赋值，两段窗口都不如
         * isServiceRunning 精确。
         */
        override fun isAlive(): Boolean = isServiceRunning

        override fun giveUp(bvid: String?) {
            giveUpCurrentTrack(bvid)
        }

        override fun userWantsPlayback(): Boolean = session.userInitiatedPlayback

        override fun onTrackRestarting() = syncStatics()
    }

    /** 每秒 tick 需要读的状态与要做的副作用。 */
    private val tickerState = object : ProgressTicker.State {
        override fun isPlaying(): Boolean = holder.playing()

        override fun positionMs(): Long = holder.positionMs()

        override fun durationMs(): Long {
            val fromPlayer = holder.durationMs()
            return if (fromPlayer > 0) fromPlayer else resolveDurationMs()
        }

        override fun trackKey(): String? = session.rawName ?: session.displayName

        override fun onTick(positionMs: Long, durationMs: Long) {
            notifications.tick(session.displayName, session.isPlaying, positionMs)
        }

        override fun shouldBroadcast(): Boolean = appVisible

        override fun shouldSyncSession(): Boolean = notifyProgressToSession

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
     * 服务销毁：**先断掉一切可能让声音重新响起来的路径**，再释放资源。
     *
     * ### 首行 `session.nextGeneration()` 为什么必须是首行
     * `stopPlay() → stopSelf() → onDestroy` 这条路径上其他代码都不会推进代际号。
     * 于是在途的异步任务（B 站地址解析、换音质的重解析、收藏历史加载）回到主线程时，
     * `session.isCurrent(gen)` 仍然返回 **true**，校验通过后一路走到
     * `MediaPlayerHolder.prepare()`，重建出一个新的 `MediaPlayer` 并播放用户已经停掉的歌。
     * 此时通知栏被 `STOP_FOREGROUND_REMOVE` 撤掉、媒体会话已 release、UI 也不在，
     * **没有任何入口能把这声音停下来**——这就是"幽灵播放"。
     *
     * 现在有三道闸，且彼此独立（任何一道单独成立都能阻断）：
     * 1. 本方法首行推进代际号 → 所有在途回调的 `isCurrent` 立即失效；
     * 2. `PlaybackResolver` 的每个回调额外校验 [PlaybackResolver.Source.isAlive]；
     * 3. `MediaPlayerHolder.release()` 置 `destroyed`，`ensureCreated()`/`prepare()`
     *    此后一律拒绝创建播放器。
     *
     * 顺序也有讲究：先推进代际号（一行，最快）把在途回调全部作废，再停定时器、
     * 最后才拆播放器，避免此刻正在跑的 tick 或回调读到半释放的播放器。
     */
    override fun onDestroy() {
        isServiceRunning = false
        // 1) 立刻让所有在途异步回调失效（见上面的 KDoc，必须在最前面）
        session.nextGeneration()
        // 2) 停掉每秒一次的 tick，之后才开始拆播放器
        ticker.stop()
        // 3) 释放播放器并永久禁用 holder：这是"幽灵播放"的最后一道闸
        holder.release()
        releaseWifiLock()
        focus.release()
        stopForeground(STOP_FOREGROUND_REMOVE)
        mediaSessionManager.release()
        serviceSession = null
        // 落盘不能在主线程做：onDestroy 跑在主线程，readText + JSON 解析 + fsync
        // 在慢盘上足以触发 ANR。这里只提交任务，进程存活窗口内会完成。
        AppExecutors.io.execute { PlaybackStatsWriter.flushBlocking() }
        super.onDestroy()
    }
}
