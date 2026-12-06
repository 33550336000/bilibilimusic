package com.tilixibiesi.service

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliApiHelper
import com.tilixibiesi.bili.BiliAudioQuality
import com.tilixibiesi.bili.BiliHistoryHelper
import com.tilixibiesi.bili.BiliLyric
import com.tilixibiesi.bili.BiliLyricHelper
import com.tilixibiesi.bili.BiliLyricStore
import com.tilixibiesi.bili.BiliMusicZone
import com.tilixibiesi.bili.BiliSearchHelper
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AudioFocusController
import com.tilixibiesi.util.CacheManager
import com.tilixibiesi.util.MediaSessionCallback
import com.tilixibiesi.util.MediaSessionManager
import com.tilixibiesi.util.NotificationHelper
import com.tilixibiesi.util.PlaybackStatsWriter

import android.annotation.SuppressLint
import android.app.*
import android.content.*
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.session.PlaybackState
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.*
import android.widget.Toast

import java.io.File
import java.io.IOException
import java.util.Random

class MusicPlayerService : Service(), MediaPlayer.OnPreparedListener,
    MediaPlayer.OnCompletionListener, MediaPlayer.OnErrorListener, AudioManager.OnAudioFocusChangeListener,
    MediaSessionCallback {

    companion object {
        private const val TAG = "MusicPlayerService"

        private const val TICK_INTERVAL_MS = 1000L

        /** WiFi 锁最长持有时间，到点自动释放（30 分钟）。 */
        private const val WIFI_LOCK_TIMEOUT_MS = 30 * 60 * 1000L

        private const val SEEK_BACK_TOLERANCE_MS = 2_000L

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
        /**
         * 播放器当前使用的歌曲列表，由 UI 层通过 [setQueue] / [syncQueue] 推送过来。
         *
         * 字段本身是 `@Volatile` 共享状态——服务与 UI 在同一进程，服务重启后要靠它
         * 恢复"上次播放到第几首"。**不要直接给它赋值**：直接赋值会跳过
         * [currentPlayingIndex] 的越界校正，历史上 5 处散落赋值就是这么来的。
         * 唯一合法写入口是 [setQueue] 与 [syncQueue]，两者的区别见各自注释。
         */
        @Volatile
        private var musicList: MutableList<MusicBean>? = null

        /**
         * 正在播放的那首歌本身，独立于任何列表而存在。
         *
         * 为什么需要它：同一个静态 [musicList] 既是"歌曲库"又是"播放队列"。用户在
         * 歌单里点歌时队列被换成歌单，回到主界面时主页又会把歌曲库推回来，正在播的
         * 那首歌就从队列里消失了——封面包不出来、按播放键还会被当成"歌曲已失效"。
         * 有了这个字段，只要是服务自己播的，就永远知道"正在播哪首"。
         */
        @Volatile
        var currentPlayingBean: MusicBean? = null
            private set

        /** 判断两个条目是不是同一首歌（歌单里存原始名，主列表可能显示重命名后的名字）。 */
        private fun isSameTrack(a: MusicBean, b: MusicBean): Boolean =
            a.musicName == b.musicName ||
                DataFileUtils.getDisplayName(a.musicName) == DataFileUtils.getDisplayName(b.musicName)

        /**
         * **用户点歌**时整表换队列：无论新旧列表是否包含正在播放的歌，都直接替换。
         *
         * @param list 新队列；服务持有一份可变副本，避免 UI 层后续修改影响播放进度。
         */
        fun setQueue(list: List<MusicBean>) = applyQueue(list, force = true)

        /**
         * **列表原地刷新**（加载更多、重载观看历史、切数据源）时同步队列。
         *
         * 如果新列表里没有正在播放的那首歌，就放弃这次同步：这次刷新只是"主页数据变了"，
         * 不该打断用户从歌单里发起的播放，更不该让队列退化成只有歌曲库。
         */
        fun syncQueue(list: List<MusicBean>) = applyQueue(list, force = false)

        @Synchronized
        private fun applyQueue(list: List<MusicBean>, force: Boolean) {
            val playing = currentPlayingBean
            val playingName = playing?.let { DataFileUtils.getDisplayName(it.musicName) }
            if (!force && playing != null && list.none { isSameTrack(it, playing) }) return
            val copy = list.toMutableList()
            musicList = copy
            if (playing != null) {
                val index = copy.indexOfFirst { isSameTrack(it, playing) }
                if (index != -1) currentPlayingIndex = index
            }
            // 列表变短后，原来的下标可能已经越界，复位成"没有正在播放的歌曲"
            if (currentPlayingIndex >= copy.size) currentPlayingIndex = -1
        }

        /** 供 UI 层显示"正在播放"用：优先用服务自己的记录，跨列表依然可靠。 */
        fun currentPlayingBeanForUi(): MusicBean? = currentPlayingBean
        const val ACTION_UPDATE_FOCUS_MODE = "com.tilixibiesi.ACTION_UPDATE_FOCUS_MODE"
        const val ACTION_PAUSE_FOR_VIDEO = "com.tilixibiesi.ACTION_PAUSE_FOR_VIDEO"
        const val ACTION_REFRESH_PROGRESS_SETTING = "com.tilixibiesi.ACTION_REFRESH_PROGRESS_SETTING"

        const val ACTION_KEEP_ALIVE = "com.tilixibiesi.ACTION_KEEP_ALIVE"

        private const val ACTION_BOOT_START = "com.tilixibiesi.ACTION_BOOT_START"

        @Volatile
        private var foregroundDeferred = false

        fun startSilentlyFromBoot(context: Context) {
            foregroundDeferred = true
            runCatching {
                context.startService(Intent(context, MusicPlayerService::class.java).apply {
                    action = ACTION_BOOT_START
                })
            }.onFailure { AppLog.d(TAG, "开机启动服务失败: ${it.message}") }
        }

        const val ACTION_UPDATE_AUDIO_QUALITY = "com.tilixibiesi.ACTION_UPDATE_AUDIO_QUALITY"

        /*
         * 下面的静态字段是 UI 与服务的共享状态。
         *
         * 为什么放在 companion 而不是走 bindService：服务经常在没有 Activity 的
         * 情况下运行（息屏播放、开机自动播放），UI 每次重建都要立刻知道"现在播到
         * 哪首、是不是在播"，用普通静态字段读取最直接。代价是这些字段有多个写入点，
         * 改动前请先搜索所有引用：
         * - isPlaying / currentPlayingName / currentPlayingIndex / currentPlayingBean 由服务自己维护
         * - appVisible 由 MyApplication 的生命周期回调维护
         * - musicList 只允许通过 setQueue() / syncQueue() 修改（见其注释）
         */

        /** 当前是否正在播放。UI 用它恢复播放按钮状态。 */
        @Volatile
        var isPlaying = false

        /** 当前歌曲的展示名（UI 显示用，可能带重命名后的名字）。 */
        @Volatile
        var currentPlayingName: String? = null

        /** 当前歌曲的原始文件名（统计、缓存、去重时用原始名，不能用展示名）。 */
        @Volatile
        var currentPlayingRawName: String? = null

        /** 当前歌曲在 [musicList] 中的下标；-1 表示没有正在播放的歌曲。 */
        @Volatile
        var currentPlayingIndex = -1

        /** 同一首 B 站曲连续失败多少次后放弃（含重解析后仍失败）。 */
        private const val BILI_FAIL_LIMIT = 2

        private var errorCount = 0

        /** 服务进程是否已经启动（决定静态辅助方法要不要发 Intent）。 */
        @Volatile
        var isServiceRunning = false

        /**
         * App 是否有界面在前台。
         * 为 false 时进度广播会被跳过，避免息屏时白白发广播唤醒 UI。
         */
        @Volatile
        var appVisible = true

        fun pauseForVideoPlayback(context: Context) {
            if (!isServiceRunning) return
            bestEffort {
                val intent = Intent(context, MusicPlayerService::class.java).apply {
                    action = ACTION_PAUSE_FOR_VIDEO
                }
                context.startService(intent)
            }
        }

        fun refreshProgressSetting(context: Context) {
            if (!isServiceRunning) return
            bestEffort {
                val intent = Intent(context, MusicPlayerService::class.java).apply {
                    action = ACTION_REFRESH_PROGRESS_SETTING
                }
                context.startService(intent)
            }
        }

        fun refreshAudioQuality(context: Context) {
            if (!isServiceRunning) return
            bestEffort {
                val intent = Intent(context, MusicPlayerService::class.java).apply {
                    action = ACTION_UPDATE_AUDIO_QUALITY
                }
                context.startService(intent)
            }
        }
    }

    private var mediaPlayer: MediaPlayer? = null
    private lateinit var wifiLock: WifiManager.WifiLock
    private val mainHandler = Handler(Looper.getMainLooper())

    private val audioFocus by lazy { AudioFocusController(this, this, mainHandler) }
    private var currentPosition = -1

    private var pendingResumePosition = -1
    private var pendingResumePlaying = false

    /** prepare 完成前用户拖动的目标位置，[onPrepared] 里补做一次。 */
    private var pendingSeekPosition = -1
    private var playGeneration = 0
    private var isPrepared = false
    private var isPaused = false
    private var isUserPaused = false

    /** 焦点被"延迟授予"时置位：收到 AUDIOFOCUS_GAIN 后续播。 */
    private var pendingResumeOnFocusGain = false

    /** restorePlayState 是否已经跑过（两处调用点只允许生效一次）。 */
    private var restoreDone = false

    /**
     * 用户是否真的发起过播放。
     *
     * 启动时 [restorePlayState] 只会把"上次那首"摆成**暂停**态，
     * 此时 [currentPlayingName] 已经有值、[resolveCurrentIndex] 也能返回有效下标，
     * 但用户并没有要求播放。没有这道门，[onError] 的兜底分支
     * （"重试当前曲目 / 换下一首"）会把"启动时播放器状态异常"误判成
     * "播放失败"，进而 `playMusic()` 直接开播——这就是"打开应用自己响"。
     */
    private var userInitiatedPlayback = false
    private var currentPlayMode: SpUtils.PlayMode = SpUtils.PlayMode.SINGLE_LOOP
    private val random = Random()
    private var progressUpdateRunnable: Runnable? = null

    private var isFileMode = false
    private var filePlayList: List<String> = emptyList()
    private var filePlayIndex = -1
    private var currentDisplayName: String? = null

    private lateinit var cacheManager: CacheManager
    private lateinit var mediaSessionManager: MediaSessionManager

    private var biliHistoryList: List<MusicBean> = emptyList()
    private var biliHistoryIndex: Int = -1

    /**
     * B 站音频地址解析的全部状态。
     *
     * 以前是五份散落的 `mutableMapOf` + `var`，被主线程、[AppExecutors.io] 和
     * [onError] 三条路径交叉读写，`HashMap` 没有内存屏障，并发 put 期间读到半旧值
     * 会表现为"重试到空 URL 就立刻报错"的偶发行为。
     *
     * 现在只允许主线程写（io 线程把结果 `mainHandler.post` 回来再调 [applyResolved]），
     * 结构上就不可能再竞态。唯一给 io 线程的读取入口是 [snapshotUrls]。
     */
    private inner class BiliUrlState {
        private val urlsByBvid = mutableMapOf<String, List<String>>()
        private val retryIndexByBvid = mutableMapOf<String, Int>()
        private val qualityByBvid = mutableMapOf<String, Int>()

        var currentBvid: String? = null
            private set

        /** 同一个 bvid 已经失败过的次数（含"重新解析后又失败"），用于熔断。 */
        var failCount = 0
            private set

        fun bind(bvid: String) {
            currentBvid = bvid
            failCount = 0
        }

        /** 解析结果落地。**只能从主线程调用。** */
        fun applyResolved(bvid: String, urls: List<String>, qualityId: Int, resetRetry: Boolean) {
            if (urls.isEmpty()) return
            urlsByBvid[bvid] = urls
            qualityByBvid[bvid] = qualityId
            if (resetRetry) retryIndexByBvid[bvid] = 0
            if (currentBvid == bvid) failCount = 0
        }

        /** 首次解析时把"当前正在播的地址"并入备选列表，并保持它在最前面。 */
        fun applyResolvedWithPrimary(
            bvid: String,
            primaryUrl: String?,
            urls: List<String>,
            qualityId: Int
        ) {
            val merged = if (primaryUrl != null && !urls.contains(primaryUrl)) {
                listOf(primaryUrl) + urls
            } else urls
            applyResolved(bvid, merged, qualityId, resetRetry = true)
        }

        fun hasUrls(bvid: String): Boolean = urlsByBvid.containsKey(bvid)

        fun containsUrl(bvid: String, url: String): Boolean =
            urlsByBvid[bvid]?.contains(url) == true

        fun qualityOf(bvid: String): Int? = qualityByBvid[bvid]

        /** 取下一个待尝试的地址；越界返回 null。**只能从主线程调用。** */
        fun nextUrl(bvid: String): String? {
            val urls = urlsByBvid[bvid] ?: return null
            val idx = retryIndexByBvid[bvid] ?: 0
            return if (idx < urls.size) urls[idx] else null
        }

        fun advanceRetry(bvid: String) {
            retryIndexByBvid[bvid] = (retryIndexByBvid[bvid] ?: 0) + 1
        }

        /** 记一次失败；返回是否已达熔断阈值（调用方应换下一首）。 */
        fun noteFailure(threshold: Int): Boolean {
            failCount++
            return failCount >= threshold
        }

        fun forget(bvid: String) {
            urlsByBvid.remove(bvid)
            retryIndexByBvid.remove(bvid)
            qualityByBvid.remove(bvid)
        }

        fun clear() {
            urlsByBvid.clear()
            retryIndexByBvid.clear()
            qualityByBvid.clear()
            currentBvid = null
            failCount = 0
        }

        /**
         * 给 io 线程用的只读快照。
         *
         * io 线程要判断"地址是不是本次进程里解析过的"，不能直接读 [urlsByBvid]；
         * 这里在主线程拷一份出去，代价是几份引用拷贝，可忽略。
         */
        fun snapshotUrls(bvid: String): List<String>? = urlsByBvid[bvid]
    }

    private val biliUrls = BiliUrlState()
    private var currentMusicBean: MusicBean? = null

    /**
     * 进度是否同步到媒体会话。
     *
     * 设置项本身在 JSON 文件里，每秒读一次等于每秒读盘 + 查表；设成本地字段，
     * 只在启动与 [ACTION_REFRESH_PROGRESS_SETTING] 时刷新。
     */
    private var notifyProgressToSession = true

    private var currentLyric: BiliLyric? = null

    private var lyricLoadingBvid: String? = null

    private var lastContentText: String? = null

    override fun onCreate() {
        super.onCreate()
        isServiceRunning = true
        DataFileUtils.initRenameMap()

        cacheManager = CacheManager()
        mediaSessionManager = MediaSessionManager()

        initMediaPlayer()
        audioFocus.init()
        initWifiLock()
        createNotificationChannel()
        mediaSessionManager.init(this, this)

        currentPlayMode = SpUtils.PlayMode.entries.getOrNull(SpUtils.getPlayMode(this))
            ?: SpUtils.PlayMode.SINGLE_LOOP
        notifyProgressToSession = SpUtils.isVideoNotifyProgressEnabled(this)

        // buildFullList 会读 /sdcard 上的收藏与本地列表并解析 JSON；onCreate 在主线程，
        // 冷启 + 外部存储慢时足以掉帧，所以放后台建。
        //
        // 但 **restorePlayState() 必须等列表建好之后再跑**：它靠"上次的歌名能不能
        // 在当前队列里找到"来决定恢复到什么状态。列表还是空表时它必然找不到，
        // 于是走异步的"去收藏里查"分支——等收藏查到并回主线程时，队列早已被
        // syncQueue(full) 填满，两者交错会把 currentPlayingBean / currentPlayingIndex
        // 设成"有效但未播放"的中间态。界面据此认为有歌可播，一次媒体按键或
        // 一次刷新就会真的开播。
        val needRebuild = musicList.isNullOrEmpty()
        if (needRebuild) syncQueue(emptyList())
        AppExecutors.io.execute {
            val full = if (needRebuild) buildFullList() else emptyList()
            mainHandler.post {
                if (needRebuild) syncQueue(full)
                restorePlayState()
            }
        }
    }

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

    private fun initMediaPlayer() {
        mediaPlayer?.release()
        mediaPlayer = MediaPlayer().apply {
            setAudioAttributes(mediaAudioAttributes())
            setOnPreparedListener(this@MusicPlayerService)
            setOnCompletionListener(this@MusicPlayerService)
            setOnErrorListener(this@MusicPlayerService)
            setWakeMode(this@MusicPlayerService, PowerManager.PARTIAL_WAKE_LOCK)
            isLooping = false
        }
    }
    /**
     * 只持一个带超时的 WiFi 锁。
     *
     * CPU 唤醒交给 [MediaPlayer.setWakeMode]（见 [initMediaPlayer]），本类不再自己
     * `acquire()` 无超时的 PARTIAL_WAKE_LOCK——那种锁只要有一条异常路径漏了 release
     * 就会一直持到服务结束，是典型的耗电来源。
     */
    private fun acquireWifiLock() {
        if (!this::wifiLock.isInitialized || wifiLock.isHeld) return
        wifiLock.acquire()
        // WifiLock 的公开 API 没有 acquire(timeout) 重载，只能自己看门：
        // 真漏了 release 时由这个定时任务兜底，不会一直持有到服务结束。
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
        wifiLock = wifiManager.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "TilixiBiesiMusic:WifiLock")
        wifiLock.setReferenceCounted(false)
    }

    private fun createNotificationChannel() {
        NotificationHelper.createMediaChannel(this, CHANNEL_ID, R.string.channel_music, R.string.channel_music_desc)
    }

    /**
     * 本服务没有 bindService，控件、通知、耳机按键、开机自启全部通过
     * `startService(Intent(action=...))` 发命令进来，统一在这里分发。
     *
     * 注意：这个方法是"命令总线"，不是状态机入口——同一个 action 在不同状态下
     * 可能走完全不同分支（例如 [ACTION_PLAY] 在 toggleIfCurrent / 指定位置 /
     * 暂停恢复 / 文件模式 四种情况下行为都不一样）。修改时请对着
     * [ui.page.SongsPage.sendServiceAction] 的调用方一起看。
     *
     * 除 [ACTION_KEEP_ALIVE] 等少数立即返回的分支外，末尾统一返回 START_STICKY，
     * 让系统在内存回收后重建服务并触发 [restorePlayState] 续播。
     */
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {

        if (intent != null && intent.action != ACTION_BOOT_START) foregroundDeferred = false

        // 只要不是开机静默启动，进来就先无条件进前台：系统对 startForegroundService()
        // 只给 5 秒，把 startForeground 挂在后面的异步恢复流程上必然偶发超时崩溃。
        // 开机路径不在这里进前台（系统会拒绝），等用户打开界面时有真实 Intent 再进。
        if (!foregroundDeferred) enterForegroundImmediately()

        if (intent?.action == ACTION_KEEP_ALIVE) {
            val name = currentPlayingName ?: LanguageUtils.getString(this, R.string.no_playing)
            startForegroundWithType(NOTIFICATION_ID, buildNotification(name, isPlaying()))
            return START_STICKY
        }

        if (intent?.action == ACTION_UPDATE_FOCUS_MODE) {
            audioFocus.abandon()
            audioFocus.init()
            updateMediaPlayerUsage()
            if (currentPosition != -1 && mediaPlayer?.isPlaying == true) {
                audioFocus.request()
            }
            return START_STICKY
        }

        if (intent?.action == ACTION_REQUEST_PROGRESS) {
            val mp = mediaPlayer
            val prepared = isPrepared && mp != null
            var dur = if (prepared) try {
                mp.duration
            } catch (e: IllegalStateException) {
                AppLog.d(TAG, "读取时长失败: ${e.message}")
                0
            } else 0
            if (dur <= 0) dur = resolveDurationMs().toInt()
            val cur = if (prepared) try {
                mp.currentPosition
            } catch (e: IllegalStateException) {
                AppLog.d(TAG, "读取播放状态失败")
                0
            } else 0
            val playing = isPlaying
            Intent(BROADCAST_PLAY_STATE).apply {
                putExtra(EXTRA_CURRENT_POSITION, cur)
                putExtra(EXTRA_DURATION, dur)
                putExtra(EXTRA_IS_PLAYING, playing)
                // 带上曲目名：歌单详情页刚打开时若不吃这一帧，标题/封面会停在上一首。
                currentPlayingName?.let { putExtra(EXTRA_MUSIC_NAME, it) }
                setPackage(packageName)
                sendBroadcast(this)
            }
            return START_STICKY
        }

        if (intent == null || intent.action == null) {
            if (musicList.isNullOrEmpty()) {
                syncQueue(buildFullList())
            }
            restorePlayState()
            return START_STICKY
        }

        when (intent.action) {
            ACTION_PLAY -> {
                val position = intent.getIntExtra(EXTRA_POSITION, -1)
                val toggleIfCurrent = intent.getBooleanExtra(EXTRA_TOGGLE_IF_CURRENT, false)
                isUserPaused = false
                when {
                    toggleIfCurrent && position != -1 && !isFileMode &&
                        resolveCurrentIndex() == position -> toggleCurrentPlayback()
                    position != -1 -> playMusic(position)
                    isPaused -> resumePlay()
                    mediaPlayer?.isPlaying == true -> {  }
                    isFileMode && currentDisplayName != null -> {
                        val filePath = filePlayList.getOrNull(filePlayIndex)
                        if (filePath != null) playFile(filePath, currentDisplayName)
                    }
                    currentPlayingName != null -> {
                        val index = musicList?.indexOfFirst {
                            DataFileUtils.getDisplayName(it.musicName) == currentPlayingName
                        } ?: -1
                        // 队列里找不到（例如刚从歌单播完、首页又把歌曲库推回来过）时，
                        // 先用服务自己记下的那首歌重播；这一步能救回"只在歌单里存在"的歌曲，
                        // 避免它被误判成已失效。
                        val remembered = currentPlayingBean
                        when {
                            index != -1 -> playMusic(index)
                            remembered != null -> playMusicByBean(remembered)
                            else -> playSavedBiliMusic()
                        }
                    }
                    else -> {  }
                }
            }
            ACTION_PAUSE -> {
                isUserPaused = true
                pausePlay()
            }
            ACTION_PREV -> {
                isUserPaused = false
                playPrev()
            }
            ACTION_NEXT -> {
                isUserPaused = false
                playNext()
            }
            ACTION_STOP -> stopPlay()
            ACTION_PAUSE_FOR_VIDEO -> pausePlay()
            ACTION_REFRESH_PROGRESS_SETTING -> {
                notifyProgressToSession = SpUtils.isVideoNotifyProgressEnabled(this)
                refreshProgressDisplay()
            }
            ACTION_UPDATE_AUDIO_QUALITY -> reloadCurrentWithNewQuality()
            ACTION_SWITCH_MODE -> {
                val mode = intent.getIntExtra(EXTRA_MODE, SpUtils.PlayMode.SINGLE_LOOP.ordinal)
                // 越界下标会让 onStartCommand 抛出 AIOOBE 直接崩服务进程，这里必须兜住
                switchPlayMode(
                    SpUtils.PlayMode.entries.getOrNull(mode) ?: SpUtils.PlayMode.SINGLE_LOOP
                )
            }
            ACTION_SEEK -> {
                val seekPos = intent.getIntExtra(EXTRA_SEEK_POSITION, -1)
                if (seekPos >= 0) {
                    // 还没 prepare 完时 seekTo 会被吞掉（或抛 IllegalStateException），
                    // 于是进度条被拉回 0——用户要拖两次才行。先记账，[onPrepared] 里补做。
                    if (isPrepared) {
                        runCatching { mediaPlayer?.seekTo(seekPos) }
                            .onFailure { AppLog.d(TAG, "seekTo($seekPos) 失败: ${it.message}") }
                        mainHandler.postDelayed({ broadcastProgressOnce() }, 80)
                    } else {
                        pendingSeekPosition = seekPos
                    }
                }
            }
            ACTION_PLAY_FILE -> {
                val filePath = intent.getStringExtra(EXTRA_FILE_PATH)
                val displayName = intent.getStringExtra(EXTRA_DISPLAY_NAME)
                if (!filePath.isNullOrEmpty()) {
                    playFile(filePath, displayName)
                }
            }
        }
        return START_STICKY
    }

    private fun playSavedBiliMusic() {
        AppExecutors.io.execute {
            val bean = findBiliBeanByDisplayName(currentPlayingName ?: "")
            mainHandler.post {
                if (bean != null) {
                    playMusicByBean(bean)
                } else {
                    Toast.makeText(this@MusicPlayerService, LanguageUtils.getString(this@MusicPlayerService, R.string.song_expired), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun buildFullList(): MutableList<MusicBean> {

        if (SpUtils.isMainSourceBiliZone(this)) {
            val zone = BiliMusicZone.loadCached()
            if (zone.isNotEmpty()) {
                return DataFileUtils.filterBlocked(
                    zone,
                    DataFileUtils.loadBlockedWords()
                ).toMutableList()
            }
        }
        val local = DataFileUtils.loadMusicList()
        val bili = loadBiliHistoryList()
        val full = ArrayList<MusicBean>(bili.size + local.size)
        full.addAll(bili)
        full.addAll(local)
        val visible = DataFileUtils.filterBlocked(full, DataFileUtils.loadBlockedWords())
        return visible.toMutableList()
    }

    private fun loadBiliHistoryList(): List<MusicBean> = try {
        DataFileUtils.filterBlocked(
            BiliHistoryHelper.loadAllNormalized(),
            DataFileUtils.loadBlockedWords()
        )
    } catch (e: Exception) {
        AppLog.d(TAG, "加载屏蔽词失败，按空处理")
        emptyList()
    }

    private fun loadAndSetBiliHistory() {
        biliHistoryList = loadBiliHistoryList()
        biliHistoryIndex = -1
    }

    /**
     * 直接播"收藏历史里的某一首"。
     *
     * 旧实现在这里无条件重读整份收藏 JSON —— 每次切歌一次同步文件解析，收藏上千条时
     * 切歌会明显掉帧。现在只在列表为空时才重读（[loadAndSetBiliHistory] 会在需要时填）。
     */
    private fun playMusicByBean(bean: MusicBean) {
        if (biliHistoryList.isEmpty()) loadAndSetBiliHistory()
        biliHistoryIndex = biliHistoryList.indexOfFirst {
            it.bvid == bean.bvid && it.musicName == bean.musicName
        }
        val gen = preparePlay(bean, position = -1)
        playResolved(bean, gen, autoCache = false)
    }

    private fun playMusic(position: Int) {
        resetBiliState()
        biliHistoryList = emptyList()
        biliHistoryIndex = -1

        val list = musicList ?: return
        if (position < 0 || position >= list.size) return
        val musicBean = list[position]

        val gen = preparePlay(musicBean, position = position)
        playResolved(musicBean, gen, autoCache = true)
    }

    private fun preparePlay(bean: MusicBean, position: Int): Int {
        userInitiatedPlayback = true
        val gen = ++playGeneration
        isFileMode = false
        filePlayList = emptyList()
        filePlayIndex = -1
        currentDisplayName = null
        currentPosition = position
        currentPlayingIndex = position
        currentPlayingRawName = bean.musicName
        currentPlayingName = DataFileUtils.getDisplayName(bean.musicName)
        // 记下"正在播的是哪首歌"本身：之后首页刷新队列时，即使新列表里没有它，
        // 封面解析与续播也能靠这个字段恢复，不必再去列表里找。
        currentPlayingBean = bean
        isPlaying = true
        pendingResumePosition = -1
        pendingResumePlaying = false
        pendingSeekPosition = -1
        stopProgressUpdates()
        resetPlayState()
        clearLyricState()
        requestAudioFocusForPlayback()
        return gen
    }

    private fun playResolved(bean: MusicBean, gen: Int, autoCache: Boolean) {
        fun doPlay(path: String) {
            if (autoCache && path.startsWith("http") && SpUtils.isAutoCacheEnabled(this@MusicPlayerService)) {
                startAutoCacheForBili(bean, path, gen)
            }
            setupDataSourceAndPlay(path, bean)
        }

        val localPath = bean.localPath
        if (localPath != null && File(localPath).exists()) {
            bean.isDownloaded = true
            currentMusicBean = bean
            doPlay(localPath)
            return
        }

        val cachedPath = cacheManager.getCachedFilePath(bean)
        if (cachedPath != null) {
            currentMusicBean = bean
            doPlay(cachedPath)
            return
        }

        val biliKey = bean.biliKey
        if (bean.isBilibili && !biliKey.isNullOrEmpty()) {
            val bvid = biliKey
            biliUrls.bind(bvid)
            currentMusicBean = bean

            // B 站音频地址带签名与时效，落盘后很快就会失效。歌单详情页的条目是从
            // Playlist.txt 读出来的，里面的 musicUrl 往往是几天前存的；直接拿它播会
            // 先失败一次（Error setting data source），再靠 onError 重试才拿到新地址——
            // 这段时间进度条只能停在 0 秒，还会配上"歌名先变、封面后到"的观感。
            // 所以这里只信任"本次进程里已经解析过"的地址。
            val cachedProbe = bean.musicUrl.takeIf {
                it.isNotEmpty() && biliUrls.containsUrl(bvid, it)
            }
            if (cachedProbe != null) {
                doPlay(cachedProbe)
                if (!biliUrls.hasUrls(bvid)) resolveBackupUrls(bean, bvid, firstUrl = null)
                return
            }
            bean.musicUrl = ""

            resolveAndPlay(bean, bvid, gen)
            return
        }

        if (bean.musicUrl.isNotEmpty()) {
            doPlay(bean.musicUrl)
        } else {
            playNext()
        }
    }

    private fun updateBiliCacheForQualityIfNeeded(bean: MusicBean) {
        if (!bean.isBilibili) return
        if (!SpUtils.isAutoCacheEnabled(this@MusicPlayerService)) return
        val quality = audioQuality()
        if (!cacheManager.biliCacheQualityMismatch(bean, quality.id)) return
        val bvid = bean.biliKey ?: return
        AppExecutors.io.execute {
            val urls = biliAudioUrls(bean, quality.id)
            mainHandler.post {
                biliUrls.applyResolved(bvid, urls, quality.id, resetRetry = false)
                val url = urls.firstOrNull() ?: return@post
                cacheManager.startBackgroundCache(bean, this@MusicPlayerService, url)
            }
        }
    }

    private fun biliCookie(): String = SpUtils.getBiliCookie(this)

    private fun biliAudioUrls(bean: MusicBean?, preferredId: Int): List<String> {
        if (bean == null || !bean.isBilibili) return emptyList()
        val bvid = bean.bvid?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return BiliSearchHelper.getAudioUrlsByQuality(bvid, biliCookie(), preferredId)
    }

    private fun startAutoCacheForBili(bean: MusicBean, playingPath: String, gen: Int) {
        val bvid = bean.biliKey
        if (!bean.isBilibili || bvid == null) {
            cacheManager.startBackgroundCache(bean, this@MusicPlayerService, playingPath)
            return
        }
        val qualityId = audioQuality().id
        if (biliUrls.qualityOf(bvid) == qualityId) {
            cacheManager.startBackgroundCache(bean, this@MusicPlayerService, playingPath)
            return
        }
        AppExecutors.io.execute {
            val urls = biliAudioUrls(bean, qualityId)
            mainHandler.post {
                if (gen != playGeneration) return@post
                biliUrls.applyResolved(bvid, urls, qualityId, resetRetry = false)
                val qualityUrl = urls.firstOrNull() ?: playingPath
                cacheManager.startBackgroundCache(bean, this@MusicPlayerService, qualityUrl)
            }
        }
    }

    private fun audioQuality(): BiliAudioQuality =
        BiliAudioQuality.fromSetting(SpUtils.getBiliAudioQuality(this))

    private fun reloadCurrentWithNewQuality() {
        val bean = currentMusicBean ?: return
        val bvid = bean.biliKey ?: return
        val downloadedPath = bean.localPath
        if (bean.isDownloaded && downloadedPath != null && File(downloadedPath).exists()) return

        val quality = audioQuality()
        val removedOutdated = cacheManager.removeOutdatedBiliCache(bean, quality.id)
        if (removedOutdated || cacheManager.getCachedFilePath(bean) == null) {
            bean.localPath = null
        } else {
            return
        }

        val resumePosition = if (isPrepared) {
            try {
                mediaPlayer?.currentPosition ?: 0
            } catch (_: IllegalStateException) {
                AppLog.d(TAG, "读取当前进度失败")
                0
            }
        } else 0
        val wasPlaying = mediaPlayer?.isPlaying == true
        val gen = playGeneration

        AppExecutors.io.execute {
            val urls = biliAudioUrls(bean, quality.id)
            mainHandler.post {
                if (gen != playGeneration) return@post
                val firstUrl = urls.firstOrNull() ?: return@post
                biliUrls.applyResolved(bvid, urls, quality.id, resetRetry = true)
                bean.musicUrl = firstUrl
                if (SpUtils.isAutoCacheEnabled(this@MusicPlayerService)) {
                    cacheManager.startBackgroundCache(bean, this@MusicPlayerService, firstUrl)
                }
                pendingResumePosition = resumePosition
                pendingResumePlaying = wasPlaying
                setupDataSourceAndPlay(firstUrl, bean)
            }
        }
    }

    private fun resolveCurrentIndex(): Int {
        val name = currentPlayingName ?: return -1
        val list = musicList ?: return -1
        return list.indexOfFirst {
            DataFileUtils.getDisplayName(it.musicName) == DataFileUtils.getDisplayName(name)
        }
    }

    private fun resetBiliState() {
        biliUrls.clear()
        currentMusicBean = null
    }

    /** 解析地址并在主线程起播；解析失败就换下一首，不会停在原地。 */
    private fun resolveAndPlay(bean: MusicBean, bvid: String, gen: Int) {
        AppExecutors.io.execute {
            val preferred = audioQuality().id
            val urls = biliAudioUrls(bean, preferred)
            mainHandler.post {
                if (gen != playGeneration) return@post
                val firstUrl = urls.firstOrNull()
                if (firstUrl != null) {
                    bean.musicUrl = firstUrl
                    biliUrls.applyResolved(bvid, urls, preferred, resetRetry = true)
                    playResolvedUrl(bean, firstUrl)
                } else {
                    Toast.makeText(
                        this@MusicPlayerService,
                        LanguageUtils.getString(this@MusicPlayerService, R.string.video_url_unavailable),
                        Toast.LENGTH_SHORT
                    ).show()
                    playNext()
                }
            }
        }
    }

    /** 已经在播的情况下补充备选地址（不改变首播地址）。 */
    private fun resolveBackupUrls(bean: MusicBean, bvid: String, firstUrl: String?) {
        AppExecutors.io.execute {
            val preferred = audioQuality().id
            val urls = biliAudioUrls(bean, preferred)
            mainHandler.post {
                biliUrls.applyResolvedWithPrimary(bvid, firstUrl, urls, preferred)
            }
        }
    }

    /**
     * 真正起播一个已解析好的地址。
     *
     * 单独抽出来是为了让 [playResolved] 里的局部 `doPlay`（带自动缓存副作用）
     * 和"重试/换地址"路径共用同一套调用形态。
     */
    private fun playResolvedUrl(bean: MusicBean, path: String) {
        if (path.startsWith("http") && SpUtils.isAutoCacheEnabled(this@MusicPlayerService)) {
            startAutoCacheForBili(bean, path, playGeneration)
        }
        setupDataSourceAndPlay(path, bean)
    }

    private fun buildFilePlayList(): List<String> =
        CacheManager.listAudioFiles().map { it.absolutePath }

    private fun setupDataSourceAndPlay(playPath: String, musicBean: MusicBean) {
        val gen = playGeneration
        try {
            if (mediaPlayer == null) return
            mediaPlayer?.reset()
            val isNetwork = playPath.startsWith("http")
            val headers = HashMap<String, String>()
            if (isNetwork && BiliApiHelper.needsBiliHeaders(playPath)) {
                headers["Referer"] = "https://www.bilibili.com/"
                headers["User-Agent"] = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            }
            if (isNetwork && headers.isNotEmpty()) {
                mediaPlayer?.setDataSource(this, Uri.parse(playPath), headers)
            } else if (isNetwork) {
                mediaPlayer?.setDataSource(playPath)
            } else {
                mediaPlayer?.setDataSource(playPath)
            }
            mediaPlayer?.isLooping = currentPlayMode == SpUtils.PlayMode.SINGLE_LOOP
            mediaPlayer?.prepareAsync()
        } catch (e: Exception) {
            AppLog.d(TAG, "准备播放器失败，尝试下一首: ${e.message}")
            if (gen != playGeneration) return
            if (e is IOException || e is IllegalStateException) {
                playNext()
            }
        }
    }

    /**
     * 缓存文件的原始名（不含目录）。
     *
     * 名字里带 Cache 是因为它接受的确实都是缓存路径，但它做的只是取末段文件名；
     * 之前叫 `getDisplayNameFromCache` 会让人误以为做了"展示名"转换，四处调用点
     * 又各自再补一次 `File(path).name` 兜底，属于重复。
     */
    private fun rawNameOf(filePath: String): String = File(filePath).name

    private fun playFile(filePath: String, displayName: String?) {
        userInitiatedPlayback = true
        resetBiliState()
        stopProgressUpdates()
        resetPlayState()
        audioFocus.request()
        filePlayList = buildFilePlayList()
        filePlayIndex = filePlayList.indexOf(filePath)
        if (filePlayIndex == -1) {
            filePlayList = listOf(filePath)
            filePlayIndex = 0
        }
        isFileMode = true
        val cachedRawName = rawNameOf(filePath)
        val rawName = displayName ?: cachedRawName
        currentDisplayName = DataFileUtils.getDisplayName(rawName)
        currentPosition = -1
        currentPlayingIndex = -1
        currentPlayingName = currentDisplayName
        currentPlayingRawName = cachedRawName
        // 文件模式播的是缓存文件，不对应任何列表条目
        currentPlayingBean = null
        isPlaying = true
        try {
            mediaPlayer?.setDataSource(filePath)
            mediaPlayer?.isLooping = currentPlayMode == SpUtils.PlayMode.SINGLE_LOOP
            mediaPlayer?.prepareAsync()
            val display = currentDisplayName.orEmpty()
            startForegroundWithType(NOTIFICATION_ID, buildNotification(display, true))
            sendPlayStateBroadcast(true, display)
            // CPU 唤醒由 MediaPlayer.setWakeMode() 负责；WiFi 锁单独带超时，
            // 避免任何一条异常退出路径漏掉 release 导致长时间持锁耗电
            acquireWifiLock()
        } catch (e: IOException) {
            AppLog.d(TAG, "获取 WakeLock 失败，尝试下一首: ${e.message}")
            playNextFile()
        }
    }

    private fun playNextFile() {
        if (filePlayList.isEmpty()) {
            stopPlay()
            return
        }
        filePlayIndex = (filePlayIndex + 1) % filePlayList.size
        val nextPath = filePlayList[filePlayIndex]
        playFile(nextPath, rawNameOf(nextPath))
    }

    private fun playPrevFile() {
        if (filePlayList.isEmpty()) {
            stopPlay()
            return
        }
        filePlayIndex = if (filePlayIndex - 1 < 0) filePlayList.size - 1 else filePlayIndex - 1
        val prevPath = filePlayList[filePlayIndex]
        playFile(prevPath, rawNameOf(prevPath))
    }

    private fun playNext() = step(+1)

    private fun playPrev() = step(-1)

    /**
     * 前进/后退一首。
     *
     * 之前 `playNext` 与 `playPrev` 是两份镜像实现，连"历史耗尽 → 回主列表 →
     * 再回历史"的兜底都各自写了一遍，改一处很容易漏另一处。现在按 [delta] 统一。
     *
     * 三条队列的优先级：文件模式 > B 站收藏历史 > 主列表。
     */
    private fun step(delta: Int) {
        if (isFileMode) {
            if (delta > 0) playNextFile() else playPrevFile()
            return
        }

        if (biliHistoryList.isNotEmpty() && biliHistoryIndex != -1) {
            val size = biliHistoryList.size
            val target = if (currentPlayMode == SpUtils.PlayMode.RANDOM) {
                random.nextInt(size)
            } else {
                biliHistoryIndex + delta
            }
            if (target in 0 until size) {
                playMusicByBean(biliHistoryList[target])
            } else {
                // 历史用完：先回主列表，主列表也空才重新拉一次历史
                biliHistoryList = emptyList()
                biliHistoryIndex = -1
                val list = musicList
                if (!list.isNullOrEmpty()) {
                    playMusic(if (delta > 0) 0 else list.size - 1)
                } else {
                    loadAndSetBiliHistory()
                    if (biliHistoryList.isNotEmpty()) {
                        playMusicByBean(
                            if (delta > 0) biliHistoryList.first() else biliHistoryList.last()
                        )
                    }
                }
            }
            return
        }

        val list = musicList ?: return
        if (list.isEmpty()) return
        val baseIndex = resolveCurrentIndex()
        val target = when (currentPlayMode) {
            SpUtils.PlayMode.RANDOM -> random.nextInt(list.size)
            else -> if (baseIndex >= 0) baseIndex + delta else (if (delta > 0) 0 else list.size - 1)
        }
        if (target in list.indices) {
            playMusic(target)
        } else {
            loadAndSetBiliHistory()
            if (biliHistoryList.isNotEmpty()) {
                playMusicByBean(
                    if (delta > 0) biliHistoryList.first() else biliHistoryList.last()
                )
            } else {
                playMusic(if (delta > 0) 0 else list.size - 1)
            }
        }
    }

    /**
     * 申请音频焦点，并按三态结果决定要不要真的出声。
     *
     * - GRANTED：正常播放
     * - DELAYED：系统会在通话/导航结束后授予，这里先记下"待续播"，
     *   收到 [AudioManager.AUDIOFOCUS_GAIN] 时由 [onAudioFocusChange] 续上
     * - FAILED：保持暂停态，不再静默地"看起来在播"
     */
    private fun requestAudioFocusForPlayback(): Boolean {
        when (audioFocus.request()) {
            AudioFocusController.Result.GRANTED -> {
                pendingResumeOnFocusGain = false
                return true
            }
            AudioFocusController.Result.DELAYED -> {
                pendingResumeOnFocusGain = true
                isPlaying = false
                isPaused = true
                sendPlayStateBroadcast(false, currentPlayingName ?: "")
                AppLog.d(TAG, "音频焦点被延迟授予，等待系统回调后续播")
                return false
            }
            AudioFocusController.Result.FAILED -> {
                pendingResumeOnFocusGain = false
                isPlaying = false
                isPaused = true
                sendPlayStateBroadcast(false, currentPlayingName ?: "")
                return false
            }
        }
    }

    /** 单曲循环：原地重新开始。四处 `onCompletion` 分支共用一套动作。 */
    private fun restartFromStart(mp: MediaPlayer) {
        runCatching { mp.seekTo(0) }
            .onFailure { AppLog.d(TAG, "单曲循环 seek 失败: ${it.message}") }
        mp.start()
        requestAudioFocusForPlayback()
        startProgressUpdates()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, 0)
        acquireWifiLock()
    }

    override fun onCompletion(mp: MediaPlayer) {
        flushStatsIfReady()
        stopProgressUpdates()

        if (isFileMode) {
            when (currentPlayMode) {
                SpUtils.PlayMode.SINGLE_LOOP -> {
                    restartFromStart(mp)
                }
                SpUtils.PlayMode.RANDOM -> {
                    if (filePlayList.size > 1) {
                        var nextIndex: Int
                        do { nextIndex = random.nextInt(filePlayList.size) } while (nextIndex == filePlayIndex)
                        filePlayIndex = nextIndex
                    }
                    playFile(filePlayList[filePlayIndex], rawNameOf(filePlayList[filePlayIndex]))
                }
                else -> playNextFile()
            }
            return
        }

        if (biliHistoryList.isNotEmpty() && biliHistoryIndex != -1) {
            when (currentPlayMode) {
                SpUtils.PlayMode.SINGLE_LOOP -> {
                    restartFromStart(mp)
                }
                else -> playNext()
            }
            return
        }

        when (currentPlayMode) {
            SpUtils.PlayMode.SEQUENCE -> playNext()
            SpUtils.PlayMode.RANDOM -> playNext()
            SpUtils.PlayMode.SINGLE_LOOP -> restartFromStart(mp)
        }
    }

    override fun onPrepared(mp: MediaPlayer) {
        isPrepared = true

        var resumeTarget = -1
        var startPlaying = true
        if (pendingResumePosition >= 0) {
            resumeTarget = pendingResumePosition
            startPlaying = pendingResumePlaying
            pendingResumePosition = -1
            pendingResumePlaying = false
        }

        mp.start()
        if (resumeTarget > 0 && resumeTarget < mp.duration) {
            runCatching { mp.seekTo(resumeTarget) }
                .onFailure { AppLog.d(TAG, "恢复播放位置 ${resumeTarget}ms 失败: ${it.message}") }
        }
        if (pendingSeekPosition >= 0) {
            val target = pendingSeekPosition
            pendingSeekPosition = -1
            // 不再用 target < mp.duration 过滤：目标值来自进度条，可能因为
            // "还没拿到真实时长"而略微超出，MediaPlayer 自己会夹到末尾。
            // 以前这里直接丢掉，用户就必须再拖一次。
            if (target > 0) {
                val safe = target.coerceAtMost(mp.duration.coerceAtLeast(0))
                runCatching { mp.seekTo(safe) }
                    .onFailure { AppLog.d(TAG, "补做 seek($safe) 失败: ${it.message}") }
            }
        }
        if (!startPlaying) {
            runCatching { mp.pause() }
                .onFailure { AppLog.d(TAG, "恢复后暂停失败: ${it.message}") }
        }

        isPlaying = startPlaying
        isPaused = !startPlaying
        isUserPaused = !startPlaying

        val name = currentPlayingName ?: ""
        if (startPlaying) {
            startProgressUpdates()
            mediaSessionManager.setTrackMetadata(name, resolveDurationMs())
            mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, 0, 1.0f)
            sendPlayStateBroadcast(true, name)
            startForegroundWithType(NOTIFICATION_ID, buildNotification(name, true))
            // CPU 唤醒由 MediaPlayer.setWakeMode() 负责；WiFi 锁单独带超时，
            // 避免任何一条异常退出路径漏掉 release 导致长时间持锁耗电
            acquireWifiLock()
        } else {
            val pos = if (resumeTarget > 0) resumeTarget.toLong() else 0L
            mediaSessionManager.setTrackMetadata(name, resolveDurationMs())
            mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, pos, 0f)
            sendPlayStateBroadcast(false, name)
            startForegroundWithType(NOTIFICATION_ID, buildNotification(name, false))
        }
        savePlayState()
        currentMusicBean?.let { bean ->
            updateBiliCacheForQualityIfNeeded(bean)
            val durationSec = (resolveDurationMs() / 1000L).toInt()
            bean.bvid?.takeIf { it.isNotEmpty() }?.let { bvid ->
                startLyricLoad(bvid, durationSec)
            }
        }
    }

    /**
     * 播放器错误。
     *
     * ### 为什么需要熔断阈值
     * 旧实现在"重新解析拿到新地址"这条路径里无条件 `errorCount = 0`，于是
     * 一首彻底失效的 B 站曲（下架/地区限制/cid 变了）会进入
     * `出错 → 重解析 → 拿到新地址 → 再出错` 的无限循环，每 1~2 秒打一次解析请求，
     * 既不换下一首也不报错，UI 还显示"播放中"。
     *
     * 现在失败次数记在 [BiliUrlState.failCount] 上，**任何一次失败都累加**，
     * 达到 [BILI_FAIL_LIMIT] 就丢掉该 bvid 的缓存并换下一首。
     */
    override fun onError(mp: MediaPlayer, what: Int, extra: Int): Boolean {
        flushStatsIfReady()
        stopProgressUpdates()
        mediaPlayer?.release()
        mediaPlayer = null
        initMediaPlayer()
        isPrepared = false
        isPaused = false
        isUserPaused = false
        isPlaying = false
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_ERROR, 0)
        sendPlayStateBroadcast(false, currentPlayingName ?: "")

        // 没有任何"用户想播放"的意图时，这里只做状态复位，绝不自动挑歌开播。
        // 冷启动时 MediaPlayer 处于 Idle 态，系统可能先回一个 -38(UNKNOWN)，
        // 走下面的兜底逻辑就会把"启动"变成"播放"。
        if (!userInitiatedPlayback) {
            errorCount = 0
            AppLog.d(TAG, "onError($what/$extra) 但用户未发起播放，本次忽略")
            return true
        }

        val bvid = biliUrls.currentBvid
        if (bvid != null) {
            val bean = currentMusicBean
            // 先试同一 bvid 的备选地址
            biliUrls.advanceRetry(bvid)
            val nextUrl = biliUrls.nextUrl(bvid)
            if (nextUrl != null && bean != null) {
                bean.musicUrl = nextUrl
                setupDataSourceAndPlay(nextUrl, bean)
                return true
            }

            // 备选耗尽：如果还没到熔断阈值，重新解析一次
            if (!biliUrls.noteFailure(BILI_FAIL_LIMIT)) {
                AppExecutors.io.execute {
                    val urls = biliAudioUrls(bean, audioQuality().id)
                    mainHandler.post {
                        val freshUrl = urls.firstOrNull()
                        if (freshUrl != null && bean != null) {
                            bean.musicUrl = freshUrl
                            biliUrls.applyResolved(bvid, urls, audioQuality().id, resetRetry = true)
                            setupDataSourceAndPlay(freshUrl, bean)
                        } else {
                            giveUpOnCurrentBili(bvid)
                        }
                    }
                }
                return true
            }
            giveUpOnCurrentBili(bvid)
            return true
        }

        // 非 B 站源（本地文件/直链）的兜底：最多重试 2 次，之后换下一首
        if (errorCount < 2) {
            errorCount++
            val retryIndex = resolveCurrentIndex()
            if (retryIndex != -1) playMusic(retryIndex) else playNext()
        } else {
            errorCount = 0
            playNext()
        }
        return true
    }

    /** 放弃当前 bvid：清缓存与播放态，换下一首。 */
    private fun giveUpOnCurrentBili(bvid: String) {
        biliUrls.forget(bvid)
        biliUrls.clear()
        currentMusicBean = null
        errorCount = 0
        playNext()
    }

    override fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                if (pendingResumeOnFocusGain) {
                    pendingResumeOnFocusGain = false
                    mediaPlayer?.let { mp ->
                        runCatching { mp.start() }
                            .onFailure { AppLog.d(TAG, "焦点恢复后起播失败: ${it.message}") }
                        isPaused = false
                        isPlaying = true
                        startProgressUpdates()
                        mediaSessionManager.updatePlaybackState(
                            PlaybackState.STATE_PLAYING, mp.currentPosition.toLong(), 1.0f
                        )
                        sendPlayStateBroadcast(true, currentPlayingName ?: "")
                        acquireWifiLock()
                    }
                }
                if (mediaPlayer?.isPlaying == false && !isUserPaused) {
                    mediaPlayer?.start()
                    mediaPlayer?.let {
                        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, it.currentPosition.toLong())
                    }
                }
            }
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                if (mediaPlayer?.isPlaying == true) {
                    mediaPlayer?.pause()
                    isPaused = true
                    mediaPlayer?.let {
                        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, it.currentPosition.toLong(), 0f)
                    }
                }
                mainHandler.postDelayed({
                    audioFocus.request()
                    if (isPaused && !isUserPaused) {
                        mediaPlayer?.start()
                        isPaused = false
                        mediaPlayer?.let {
                            mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, it.currentPosition.toLong())
                        }
                    }
                }, 300)
            }
        }
    }

    private fun toggleCurrentPlayback() {
        when {
            mediaPlayer?.isPlaying == true -> pausePlay()
            isPaused && mediaPlayer != null -> resumePlay()
            else -> {
                val index = resolveCurrentIndex()
                if (index != -1) playMusic(index)
            }
        }
    }

    private fun resumePlay() {
        if (isPaused && mediaPlayer != null) {
            audioFocus.request()
            mediaPlayer?.start()
            isPaused = false
            isUserPaused = false
            isPlaying = true
            mediaPlayer?.let {
                mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PLAYING, it.currentPosition.toLong(), 1.0f)
            }
            val name = currentPlayingName ?: ""
            sendPlayStateBroadcast(true, name)
            updateNotification(name, true)
            startProgressUpdates()
            // CPU 唤醒由 MediaPlayer.setWakeMode() 负责；WiFi 锁单独带超时，
            // 避免任何一条异常退出路径漏掉 release 导致长时间持锁耗电
            acquireWifiLock()
            savePlayState()
        }
    }

    private fun pausePlay() {
        if (mediaPlayer?.isPlaying == true) {
            mediaPlayer?.pause()
            isPaused = true
            isUserPaused = true
            isPlaying = false
            stopProgressUpdates()
            mediaPlayer?.let {
                mediaSessionManager.updatePlaybackState(PlaybackState.STATE_PAUSED, it.currentPosition.toLong(), 0f)
            }
            val name = currentPlayingName ?: ""
            sendPlayStateBroadcast(false, name)
            updateNotification(name, false)
            releaseWifiLock()
            savePlayState()
            flushStatsIfReady()
        }
    }

    private fun stopPlay() {
        userInitiatedPlayback = false
        stopProgressUpdates()
        resetPlayState()
        resetBiliState()
        clearLyricState()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        flushStatsIfReady()
        isPlaying = false
        currentPlayingName = null
        currentPlayingRawName = null
        currentPlayingBean = null
        currentPlayingIndex = -1
        currentPosition = -1
        biliHistoryList = emptyList()
        biliHistoryIndex = -1
        SpUtils.savePlayState(this, null, false)
        releaseWifiLock()
        audioFocus.abandon()
        mediaSessionManager.updatePlaybackState(PlaybackState.STATE_STOPPED, 0)
        mediaSessionManager.clearTrackMetadata()
        sendPlayStateBroadcast(false, "")
    }

    private fun resetPlayState() {
        mediaPlayer?.reset()
        isPrepared = false
        isPaused = false
    }

    private fun notificationContentText(isPlaying: Boolean, positionMs: Long): String {
        val lyric = currentLyric
        if (lyric != null) {
            val text = lyric.textAt(positionMs)
            if (!text.isNullOrEmpty()) return text
        }
        return LanguageUtils.getString(
            this,
            if (isPlaying) R.string.text_playing else R.string.text_paused
        )
    }

    private fun startLyricLoad(bvid: String, durationSec: Int) {
        if (lyricFinishedBvid == bvid) return

        lyricLoadingBvid = bvid
        currentLyric = null
        lastContentText = null

        val currentBean = currentMusicBean ?: return
        val baseName = CacheManager.baseNameOf(currentBean)

        AppExecutors.io.execute {
            val local = BiliLyricStore.load(baseName)
            if (local != null) {
                mainHandler.post {
                    if (lyricLoadingBvid != bvid) return@post
                    lyricFinishedBvid = bvid
                    currentLyric = local
                    val name = currentPlayingName ?: return@post
                    updateNotification(name, isPlaying())
                }
                return@execute
            }

            val cookie = biliCookie()
            val cid = BiliSearchHelper.resolveCid(bvid, cookie) ?: 0L
            if (cid <= 0L) {
                mainHandler.post { if (lyricLoadingBvid == bvid) lyricFinishedBvid = bvid }
                return@execute
            }
            val lyric = BiliLyricHelper.fetch(
                bvid = bvid,
                cid = cid,
                durationSec = durationSec,
                cookie = cookie
            )
            if (lyric != null) BiliLyricStore.save(baseName, lyric)
            mainHandler.post {
                if (lyricLoadingBvid != bvid) return@post
                lyricFinishedBvid = bvid
                currentLyric = lyric
                val name = currentPlayingName ?: return@post
                updateNotification(name, isPlaying())
            }
        }
    }

    private var lyricFinishedBvid: String? = null

    private fun tickNotificationLyric(positionMs: Long) {
        val name = currentPlayingName ?: return
        val next = notificationContentText(isPlaying(), positionMs)
        if (next == lastContentText) return
        updateNotification(name, isPlaying())
    }

    private fun clearLyricState() {
        currentLyric = null
        lyricLoadingBvid = null
        lyricFinishedBvid = null
        lastContentText = null
    }

    private fun buildNotification(musicName: String, isPlaying: Boolean): Notification {
        val contentIntent = Intent(this, MainPagerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainPagerActivity.EXTRA_TARGET_PAGE, MainPagerActivity.PAGE_SONGS)
        }
        val baseFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingContentIntent = PendingIntent.getActivity(this, 0, contentIntent, baseFlags)
        val playIntent = Intent(this, MusicPlayerService::class.java).apply {
            action = if (isPlaying) ACTION_PAUSE else ACTION_PLAY
        }
        val piPlay = PendingIntent.getService(this, 1, playIntent, baseFlags)
        val prevIntent = Intent(this, MusicPlayerService::class.java).apply { action = ACTION_PREV }
        val piPrev = PendingIntent.getService(this, 2, prevIntent, baseFlags)
        val nextIntent = Intent(this, MusicPlayerService::class.java).apply { action = ACTION_NEXT }
        val piNext = PendingIntent.getService(this, 3, nextIntent, baseFlags)
        val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        mediaSessionManager.getSessionToken()?.let { token -> style.setMediaSession(token) }

        val builder: Notification.Builder = Notification.Builder(this, CHANNEL_ID)
        val contentText = notificationContentText(isPlaying, currentLyricPosition())
        lastContentText = contentText
        builder
            .setContentTitle(musicName)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentIntent(pendingContentIntent)
            .setStyle(style)

        NotificationHelper.addAction(this, builder, R.drawable.ic_media_previous, LanguageUtils.getString(this, R.string.previous), piPrev)
        val playPauseIcon = if (isPlaying) R.drawable.ic_media_pause else R.drawable.ic_media_play
        val playPauseTitle = if (isPlaying) LanguageUtils.getString(this, R.string.btn_pause) else LanguageUtils.getString(this, R.string.btn_play)
        NotificationHelper.addAction(this, builder, playPauseIcon, playPauseTitle, piPlay)
        NotificationHelper.addAction(this, builder, R.drawable.ic_media_next, LanguageUtils.getString(this, R.string.next), piNext)
        return builder.build()
    }

    private fun currentLyricPosition(): Long {
        val mp = mediaPlayer ?: return 0L
        if (!isPrepared) return 0L
        return try {
            mp.currentPosition.toLong()
        } catch (_: IllegalStateException) {
            AppLog.d(TAG, "读取播放位置失败")
            0L
        }
    }

    private fun updateNotification(musicName: String, isPlaying: Boolean) {
        val notification = buildNotification(musicName, isPlaying)
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, notification)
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
            putExtra(EXTRA_PLAY_MODE, currentPlayMode.ordinal)
            setPackage(packageName)
            sendBroadcast(this)
        }
    }
    /**
     * 进入前台。
     *
     * `startForegroundService()` 之后系统只给 5 秒（Android 12+），而恢复播放要查
     * 本地列表、甚至要跑一次 B 站接口——**不能把 `startForeground` 挂在异步结果上**。
     * 所以这里只要被调用就一定真的进入前台，通知内容落后于真实曲名是可以接受的，
     * 查到了再 `notify` 更新即可。
     *
     * [foregroundDeferred] 现在只影响"要不要展示真实曲名"（开机静默启动时先显示
     * 占位文案），不再拦下 `startForeground` 本身——否则开机路径上任何一次
     * `startForegroundService` 都会漏调并直接崩。
     */
    private fun startForegroundWithType(id: Int, notification: Notification) {
        runCatching {
            NotificationHelper.startForegroundWithMediaPlayback(this, id, notification)
        }.onFailure { AppLog.d(TAG, "进入前台失败: ${it.message}") }
    }

    /** 用占位通知立即进入前台，避免 5 秒超时；真实曲名稍后由 [updateNotification] 补上。 */
    private fun enterForegroundImmediately() {
        val name = currentPlayingName
            ?: LanguageUtils.getString(this, R.string.no_playing)
        val notification = runCatching { buildNotification(name, isPlaying()) }
            .onFailure { AppLog.d(TAG, "构建前台通知失败: ${it.message}") }
            .getOrNull()
            ?: buildFallbackNotification(name)
        startForegroundWithType(NOTIFICATION_ID, notification)
    }

    /** 通知构建失败时的保底通知，保证 [startForeground] 一定能被调用。 */
    private fun buildFallbackNotification(name: String): Notification =
        Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(name)
            .setSmallIcon(R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

    private fun refreshProgressDisplay() {
        val mp = mediaPlayer ?: return
        val name = currentPlayingName ?: return
        mediaSessionManager.setTrackMetadata(name, resolveDurationMs(), force = true)
        val playing = try {
            mp.isPlaying
        } catch (_: IllegalStateException) {
            AppLog.d(TAG, "读取播放状态失败")
            false
        }
        val pos = try {
            mp.currentPosition.toLong()
        } catch (_: IllegalStateException) {
            AppLog.d(TAG, "读取播放位置失败")
            0L
        }
        mediaSessionManager.updatePlaybackState(
            if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
            pos,
            if (playing) 1.0f else 0f
        )
    }

    /**
     * 当前曲目时长（毫秒）。播放器拿不到时回退到条目自带的时长。
     *
     * 回退必须优先用 [currentPlayingBean] 而不是 `musicList[currentPlayingIndex]`：
     * 队列会被 `setQueue` 整表替换，下标随时可能指向别的歌。
     */
    private fun resolveDurationMs(): Long {
        val fromPlayer = runCatching { mediaPlayer?.duration ?: 0 }.getOrDefault(0)
        if (fromPlayer > 0) return fromPlayer.toLong()
        val bean = currentPlayingBean
            ?: musicList?.getOrNull(currentPlayingIndex)
            ?: return 0L
        return if (bean.duration > 0) bean.duration * 1000L else 0L
    }

    private fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true

    /**
     * 每秒一次的自计时循环：向 UI 广播进度、更新媒体通知歌词、累计播放时长统计。
     *
     * ### 为什么不用固定 `postDelayed(1000)`
     * 固定延迟会随着每轮的执行耗时累积漂移（跑一小时能偏出好几秒，进度条会跳）。
     * 这里用 `tickPhase` 保存"下一次应该触发的绝对时刻"，每轮加 [TICK_INTERVAL_MS]
     * 后用 `postAtTime` 按绝对时间调度；如果上一轮已经超时（后台被冻结、系统卡顿），
     * 就重新以当前时间为基准，避免连发一串补帧。
     *
     * ### 统计里的 `statsTrack` / `lastStatsPositionMs`
     * 只把"两轮之间正向推进的秒数"计入播放时长：
     * - 换歌（track 变了）时重新建基准，不计入
     * - 用户往回拖超过 [SEEK_BACK_TOLERANCE_MS] 时重新建基准，不计入
     * 这样拖动进度条不会被算成播放时长。
     *
     * ### 与 [appVisible] 的关系
     * 只有 App 在前台时才广播进度；后台仍然走统计和通知歌词，只是不发 UI 广播，
     * 避免息屏期间反复唤醒 UI 线程。
     */
    private fun startProgressUpdates() {
        stopProgressUpdates()

        var statsTrack: String? = null

        var lastStatsPositionMs = 0L

        var tickPhase = SystemClock.uptimeMillis()

        progressUpdateRunnable = object : Runnable {
            override fun run() {
                try {

                    val mp = mediaPlayer
                    if (mp != null && mp.isPlaying) {
                        val current = mp.currentPosition
                        var duration = mp.duration
                        if (duration <= 0) duration = resolveDurationMs().toInt()
                        if (appVisible) {
                            Intent(BROADCAST_PLAY_STATE).apply {
                                putExtra(EXTRA_CURRENT_POSITION, current)
                                putExtra(EXTRA_DURATION, duration)
                                putExtra(EXTRA_IS_PLAYING, true)
                                setPackage(packageName)
                                sendBroadcast(this)
                            }
                        }
                        if (notifyProgressToSession) {
                            mediaSessionManager.updatePlaybackState(
                                PlaybackState.STATE_PLAYING, current.toLong(), 1.0f
                            )
                        }

                        val track = currentPlayingRawName ?: currentPlayingName
                        if (track != null) {
                            if (track != statsTrack) {

                                statsTrack = track
                                lastStatsPositionMs = current.toLong()
                            } else {

                                val advance = current.toLong() - lastStatsPositionMs
                                if (advance > 0L) {
                                    val seconds = advance / 1000L
                                    if (seconds > 0L) {
                                        PlaybackStatsWriter.addSeconds(track, seconds)
                                        lastStatsPositionMs += seconds * 1000L
                                    }
                                } else if (advance < -SEEK_BACK_TOLERANCE_MS) {

                                    lastStatsPositionMs = current.toLong()
                                }
                            }
                        }
                        tickNotificationLyric(current.toLong())
                    } else {

                        statsTrack = null
                    }
                } catch (e: IllegalStateException) {
                    AppLog.d(TAG, "进度轮询时 MediaPlayer 状态异常: ${e.message}")
                } finally {

                    tickPhase += TICK_INTERVAL_MS
                    val delayMs = tickPhase - SystemClock.uptimeMillis()
                    if (delayMs > 0L) {
                        mainHandler.postAtTime(this, tickPhase)
                    } else {

                        tickPhase = SystemClock.uptimeMillis() + TICK_INTERVAL_MS
                        mainHandler.postAtTime(this, tickPhase)
                    }
                }
            }
        }
        mainHandler.post(progressUpdateRunnable!!)
    }

    private fun broadcastProgressOnce() {
        mediaPlayer?.let { mp ->
            var dur = mp.duration
            if (dur <= 0) dur = resolveDurationMs().toInt()
            Intent(BROADCAST_PLAY_STATE).apply {
                putExtra(EXTRA_CURRENT_POSITION, mp.currentPosition)
                putExtra(EXTRA_DURATION, dur)
                putExtra(EXTRA_IS_PLAYING, isPlaying)
                setPackage(packageName)
                sendBroadcast(this)
            }
            tickNotificationLyric(mp.currentPosition.toLong())
        }
    }

    private fun stopProgressUpdates() {
        progressUpdateRunnable?.let { mainHandler.removeCallbacks(it) }
        progressUpdateRunnable = null
    }

    private fun switchPlayMode(newMode: SpUtils.PlayMode) {
        currentPlayMode = newMode
        SpUtils.savePlayMode(this, newMode.ordinal)
        sendPlayModeBroadcast()
        mediaPlayer?.isLooping = newMode == SpUtils.PlayMode.SINGLE_LOOP
        val name = currentPlayingName ?: ""
        updateNotification(name, isPlaying())
    }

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
        val list = musicList ?: return
        if (savedDisplayName.isNullOrEmpty()) {
            startForegroundWithType(NOTIFICATION_ID, buildNotification(LanguageUtils.getString(this, R.string.no_playing), false))
            return
        }
        val index = list.indexOfFirst {
            DataFileUtils.getDisplayName(it.musicName) == savedDisplayName
        }
        if (index != -1) {
            currentPosition = index
            currentPlayingName = savedDisplayName
            currentPlayingRawName = list[index].musicName
            currentPlayingBean = list[index]
            isPlaying = false
            biliHistoryList = emptyList()
            biliHistoryIndex = -1
            startForegroundWithType(NOTIFICATION_ID, buildNotification(savedDisplayName, false))
            sendPlayStateBroadcast(false, savedDisplayName)
            savePlayState()
            return
        }
        AppExecutors.io.execute {
            val biliBean = findBiliBeanByDisplayName(savedDisplayName)
            mainHandler.post {
                if (biliBean != null) {
                    biliHistoryList = loadBiliHistoryList()
                    biliHistoryIndex = biliHistoryList.indexOfFirst {
                        DataFileUtils.getDisplayName(it.musicName) == savedDisplayName
                    }
                    currentPlayingName = savedDisplayName
                    currentPlayingRawName = biliBean.musicName
                    currentPlayingBean = biliBean
                    isPlaying = false
                    currentPosition = -1
                    currentPlayingIndex = -1
                    startForegroundWithType(NOTIFICATION_ID, buildNotification(savedDisplayName, false))
                    sendPlayStateBroadcast(false, savedDisplayName)
                    savePlayState()
                } else {
                    SpUtils.savePlayState(this, null, false)
                    startForegroundWithType(NOTIFICATION_ID, buildNotification(LanguageUtils.getString(this, R.string.song_not_exists), false))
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

    private fun flushStatsIfReady() {
        PlaybackStatsWriter.flush()
    }

    private fun flushStatsBlocking() {
        PlaybackStatsWriter.flushBlocking()
    }

    private fun savePlayState() {
        SpUtils.savePlayState(this, currentPlayingName, isPlaying())
    }

    private fun updateMediaPlayerUsage() {
        mediaPlayer?.setAudioAttributes(mediaAudioAttributes())
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        isServiceRunning = false
        stopProgressUpdates()
        mediaPlayer?.release()
        mediaPlayer = null
        if (this::wifiLock.isInitialized && wifiLock.isHeld) wifiLock.release()
        audioFocus.abandon()
        stopForeground(STOP_FOREGROUND_REMOVE)
        mediaSessionManager.release()
        // 落盘不能在主线程做：onDestroy 跑在主线程，readText + JSON 解析 + fsync
        // 在慢盘上足以触发 ANR。这里只提交任务，进程存活窗口内会完成。
        AppExecutors.io.execute { flushStatsBlocking() }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        savePlayState()

        runCatching {
            val keepAlive = Intent(this, MusicPlayerService::class.java).apply {
                action = ACTION_KEEP_ALIVE
            }
            startForegroundService(keepAlive)
        }.onFailure { AppLog.d(TAG, "任务移除后自拉起失败: ${it.message}") }
    }

    /**
     * 媒体按键/锁屏的"播放"。
     *
     * 只允许两种行为：**续播已暂停的那首**，或**重播已经选定的那首**。
     * 原来的 `else -> playMusic(0)` 会在"队列刚被填好、但用户还没选歌"时
     * 直接播第一首——这正是"打开应用就自己响"的来源之一：应用启动后队列由
     * 后台线程填充，此时任何一个媒体事件（蓝牙回连、车机、耳机按键、系统的
     * 媒体恢复）都会把"队列非空"误判成"用户要播放"。
     */
    override fun onPlayRequested() {
        if (isPaused) {
            resumePlay()
            return
        }
        // 没有任何"已选定"的曲目时，不主动挑一首播
        if (currentPlayingName == null) return
        val index = resolveCurrentIndex()
        if (index != -1) playMusic(index) else currentPlayingBean?.let { playMusicByBean(it) }
    }

    override fun onPauseRequested() {
        if (mediaPlayer?.isPlaying == true) {
            pausePlay()
        }
    }

    override fun onSkipToPreviousRequested() {
        playPrev()
    }

    override fun onSkipToNextRequested() {
        playNext()
    }

    override fun onStopRequested() {
        stopPlay()
    }

    /**
     * 锁屏/车机/手表拖进度条走这里。
     *
     * 与 [onStartCommand] 的 `ACTION_SEEK` 分支保持同一套保护：没 prepare 完就记账
     * 让 [onPrepared] 补做，已 prepare 才真正 seek，并且夹到有效区间。
     * 旧实现直接裸调 `seekTo`，在 Idle 态（例如刚 [onError] 重建播放器之后）
     * 会抛 `IllegalStateException` 直接把服务进程崩掉。
     */
    override fun onSeekToRequested(pos: Long) {
        val mp = mediaPlayer ?: return
        if (!isPrepared) {
            pendingSeekPosition = pos.toInt()
            return
        }
        val duration = runCatching { mp.duration }.getOrDefault(0).coerceAtLeast(0)
        val safe = pos.coerceIn(0L, duration.toLong()).toInt()
        runCatching { mp.seekTo(safe) }
            .onFailure { AppLog.d(TAG, "seekTo($safe) 失败: ${it.message}") }
        val playing = isPlaying()
        mediaSessionManager.updatePlaybackState(
            if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
            safe.toLong(),
            if (playing) 1.0f else 0f
        )
        tickNotificationLyric(safe.toLong())
    }
}
