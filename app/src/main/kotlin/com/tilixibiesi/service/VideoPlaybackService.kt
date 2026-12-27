package com.tilixibiesi.service

import com.tilixibiesi.R
import com.tilixibiesi.bili.BiliLyric
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.MediaNotificationBuilder
import com.tilixibiesi.util.NotificationHelper
import com.tilixibiesi.util.PlatformCompat
import com.tilixibiesi.util.VideoPlaybackController

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper

class VideoPlaybackService : Service() {

    companion object {
        const val CHANNEL_ID = "com.tilixibiesi.VIDEO_CHANNEL"
        const val NOTIFICATION_ID = 1002

        const val ACTION_SHOW = "com.tilixibiesi.VIDEO_SHOW"
        const val ACTION_TOGGLE = "com.tilixibiesi.VIDEO_TOGGLE"
        const val ACTION_PREV = "com.tilixibiesi.VIDEO_PREV"
        const val ACTION_NEXT = "com.tilixibiesi.VIDEO_NEXT"
        const val ACTION_STOP = "com.tilixibiesi.VIDEO_STOP"
        const val ACTION_SEEK = "com.tilixibiesi.VIDEO_SEEK"

        const val EXTRA_TITLE = "EXTRA_VIDEO_TITLE"
        const val EXTRA_SUBTITLE = "EXTRA_VIDEO_SUBTITLE"
        const val EXTRA_IS_PLAYING = "EXTRA_VIDEO_IS_PLAYING"
        const val EXTRA_SEEK_POSITION = "EXTRA_VIDEO_SEEK_POSITION"

        private const val PROGRESS_TICK_MS = 1000L

        @Volatile
        private var active = false

        @Volatile
        private var currentTitle: String = ""
        @Volatile
        private var currentSubtitle: String = ""

        @Volatile
        private var currentLyric: BiliLyric? = null

        fun attachLyric(context: Context, lyric: BiliLyric?) {
            currentLyric = lyric
            if (!active) return
            deliver(context, ACTION_SHOW, null, VideoPlaybackController.isPlaying())
        }

        fun show(context: Context, title: String, subtitle: String = "") {
            active = true
            currentTitle = title
            currentSubtitle = subtitle
            deliver(context, ACTION_SHOW, title, true, subtitle, asForeground = true)
            MusicPlayerService.pauseForVideoPlayback(context)
        }

        fun updateState(context: Context, playing: Boolean) {
            if (!active) return
            deliver(context, ACTION_SHOW, null, playing)
        }

        fun stop(context: Context) {
            if (!active) return
            active = false
            currentTitle = ""
            deliver(context, ACTION_STOP)
        }

        private fun deliver(
            context: Context,
            action: String,
            title: String? = null,
            playing: Boolean? = null,
            subtitle: String? = null,
            asForeground: Boolean = false
        ) {
            val intent = Intent(context, VideoPlaybackService::class.java).apply {
                this.action = action
                if (title != null) putExtra(EXTRA_TITLE, title)
                if (playing != null) putExtra(EXTRA_IS_PLAYING, playing)
                if (subtitle != null) putExtra(EXTRA_SUBTITLE, subtitle)
            }
            runCatching {
                if (asForeground) PlatformCompat.startForegroundService(context, intent)
                else context.startService(intent)
            }.onFailure { AppLog.d("VideoPlaybackService", "启动播放服务失败: ${it.message}") }
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaSession: MediaSession? = null
    @Volatile
    private var currentPlaying = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        initMediaSession()
    }

    private fun ensureMediaSession() {
        if (mediaSession == null) initMediaSession()
    }

    private fun initMediaSession() {
        releaseMediaSession()
        val session = MediaSession(this, "VideoPlaybackService").apply {
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    if (!VideoPlaybackController.isAttached()) {
                        finishSelf()
                        return
                    }
                    VideoPlaybackController.resume()
                    syncStateSoon()
                    restartProgressTicker()
                }

                override fun onPause() {
                    VideoPlaybackController.pause()
                    syncStateSoon()
                }

                override fun onSeekTo(pos: Long) {
                    if (!VideoPlaybackController.isAttached()) {
                        finishSelf()
                        return
                    }
                    VideoPlaybackController.seekTo(pos.toInt())
                    syncStateSoon()
                }

                override fun onSkipToPrevious() {
                    VideoPlaybackController.switchPrevious()
                }

                override fun onSkipToNext() {
                    VideoPlaybackController.switchNext()
                }

                override fun onStop() {
                    finishSelf()
                }
            })

            setPlaybackState(buildPlaybackState(currentPlaying))
            isActive = true
        }
        mediaSession = session
    }

    private fun buildPlaybackState(
        playing: Boolean,
        positionMs: Long = 0,
        durationMs: Long = 0
    ): PlaybackState {
        val known = durationMs > 0
        val builder = PlaybackState.Builder()
            .setState(
                if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED,
                if (known) positionMs.coerceAtLeast(0) else PlaybackState.PLAYBACK_POSITION_UNKNOWN,
                if (playing) 1.0f else 0f
            )
            .setActions(
                PlaybackState.ACTION_PLAY or
                    PlaybackState.ACTION_PAUSE or
                    PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                    PlaybackState.ACTION_SKIP_TO_NEXT or
                    PlaybackState.ACTION_STOP or
                    PlaybackState.ACTION_SEEK_TO
            )
        return builder.build()
    }

    private fun updateSession(
        title: String,
        subtitle: String,
        playing: Boolean,
        positionMs: Long = 0,
        durationMs: Long = 0
    ) {
        val session = mediaSession ?: return
        bestEffort {
            val effectiveDuration = durationMs

            // 标题/副标题/时长任一变化才重写 metadata；duration 只有已知(>0)时才写入。
            // 原先拆成「时长变化」与「标题/副标题变化」两条分支，但两条分支写出的
            // metadata 完全一致（时长已知时都带 DURATION），合并后快照与
            // setMetadata 仍同进同出，避免拆分写入漏更新。
            if (sessionLastTitle != title || sessionLastSubtitle != subtitle ||
                sessionLastDuration != effectiveDuration
            ) {
                sessionLastTitle = title
                sessionLastSubtitle = subtitle
                sessionLastDuration = effectiveDuration
                session.setMetadata(
                    MediaMetadata.Builder()
                        .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                        .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
                        .apply { if (effectiveDuration > 0) putLong(MediaMetadata.METADATA_KEY_DURATION, effectiveDuration) }
                        .build()
                )
            }
            session.setPlaybackState(buildPlaybackState(playing, positionMs, durationMs))
        }
    }

    private fun notificationContentText(positionMs: Long, subtitle: String, playing: Boolean): String {
        val lyric = currentLyric
        if (lyric != null) {
            val text = lyric.textAt(positionMs)
            if (!text.isNullOrEmpty()) return text
        }
        return subtitle.takeIf { it.isNotEmpty() }
            ?: if (playing) LanguageUtils.getString(this, R.string.text_playing)
            else LanguageUtils.getString(this, R.string.text_paused)
    }

    private fun videoPositionMs(): Long = VideoPlaybackController.getPosition().toLong()

    /**
     * 上一次真正写进通知的渲染结果（标题 + 播放态 + 副标题）。
     *
     * 与音乐侧的 `NotificationPresenter.Rendered` 同语义：三者整体比较，任一变化
     * 才重发通知；[buildNotification] 是唯一写入点，[releaseMediaSession] 清空。
     */
    private data class Rendered(
        val title: String,
        val playing: Boolean,
        val content: String
    )

    private var rendered: Rendered? = null

    /**
     * 按当前状态计算通知外观是否变化；变化时返回本次应展示的副标题，否则返回 null。
     *
     * 与音乐侧 `NotificationPresenter.tick` 同一判据：副标题、标题、播放态三者
     * 任一变化都算变化（早先只比副标题，切歌后副标题恰好相同时通知会停在上一首）。
     * 快照 `rendered` 的读取与 `Rendered` 的构造都收在本成员方法里，进度 ticker
     * 只调用本方法，不直接触碰快照字段，避免在匿名 Runnable 里新增 private 访问
     * 触发 SyntheticAccessor 告警。
     *
     * @return 通知外观变化时返回本次应展示的副标题；无变化返回 null。
     */
    private fun contentTextChanged(
        title: String,
        positionMs: Long,
        subtitle: String,
        playing: Boolean
    ): String? {
        val next = Rendered(title, playing, notificationContentText(positionMs, subtitle, playing))
        return if (next == rendered) null else next.content
    }

    private fun releaseMediaSession() {
        stopProgressTicker()
        rendered = null
        mediaSession?.let { session ->
            runCatching {
                session.isActive = false
                session.release()
            }.onFailure { AppLog.d("VideoPlaybackService", "释放媒体会话失败: ${it.message}") }
        }
        mediaSession = null
        sessionLastTitle = null
        sessionLastSubtitle = null
        sessionLastDuration = 0L
    }

    private var sessionLastTitle: String? = null
    private var sessionLastSubtitle: String? = null
    private var sessionLastDuration: Long = 0L

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW -> {
                val title = intent.getStringExtra(EXTRA_TITLE) ?: currentTitle
                val subtitle = intent.getStringExtra(EXTRA_SUBTITLE) ?: currentSubtitle
                currentTitle = title
                currentSubtitle = subtitle
                val playing = intent.getBooleanExtra(EXTRA_IS_PLAYING, VideoPlaybackController.isPlaying())
                currentPlaying = playing
                ensureMediaSession()
                updateSession(
                    title,
                    subtitle,
                    playing,
                    VideoPlaybackController.getPosition().toLong(),
                    VideoPlaybackController.getDuration().toLong()
                )
                NotificationHelper.startForegroundWithMediaPlayback(
                    this,
                    NOTIFICATION_ID,
                    buildNotification(title, subtitle, playing)
                )
                if (!active || !VideoPlaybackController.isAttached()) {
                    finishSelf()
                } else {
                    restartProgressTicker()
                }
            }
            ACTION_TOGGLE -> {
                if (!active || !VideoPlaybackController.isAttached()) {
                    finishSelf()
                    return START_STICKY
                }
                val wasPlaying = VideoPlaybackController.isPlaying()
                if (wasPlaying) {
                    VideoPlaybackController.pause()
                } else {
                    VideoPlaybackController.resume()
                    restartProgressTicker()
                }
                syncStateSoon()
            }
            ACTION_PREV -> {
                if (!active || !VideoPlaybackController.isAttached()) {
                    finishSelf()
                    return START_STICKY
                }
                VideoPlaybackController.switchPrevious()
            }
            ACTION_NEXT -> {
                if (!active || !VideoPlaybackController.isAttached()) {
                    finishSelf()
                    return START_STICKY
                }
                VideoPlaybackController.switchNext()
            }
            ACTION_SEEK -> {
                if (!active || !VideoPlaybackController.isAttached()) {
                    finishSelf()
                    return START_STICKY
                }
                val pos = intent.getIntExtra(EXTRA_SEEK_POSITION, -1)
                if (pos >= 0) {
                    VideoPlaybackController.seekTo(pos)
                    syncStateSoon()
                }
            }
            ACTION_STOP -> finishSelf()
            else -> finishSelf()
        }
        return START_STICKY
    }

    override fun onDestroy() {
        active = false
        currentTitle = ""
        currentSubtitle = ""
        currentLyric = null
        releaseMediaSession()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?) = null

    private fun syncStateSoon() {
        mainHandler.postDelayed({
            if (!active || !VideoPlaybackController.isAttached()) {
                finishSelf()
                return@postDelayed
            }
            currentPlaying = VideoPlaybackController.isPlaying()
            updateSession(
                currentTitle,
                currentSubtitle,
                currentPlaying,
                VideoPlaybackController.getPosition().toLong(),
                VideoPlaybackController.getDuration().toLong()
            )
            pushNotification(currentTitle, currentSubtitle, currentPlaying)
        }, 200)
    }

    private fun restartProgressTicker() {
        stopProgressTicker()
        progressTicker = object : Runnable {
            override fun run() {
                if (!active || !VideoPlaybackController.isAttached()) {
                    finishSelf()
                    return
                }
                val playing = VideoPlaybackController.isPlaying()
                currentPlaying = playing
                val pos = videoPositionMs()
                val dur = VideoPlaybackController.getDuration().toLong()
                updateSession(currentTitle, currentSubtitle, playing, pos, dur)
                if (playing) {
                    // 只在通知外观真变化时重发：副标题与快照一致就跳过本轮。
                    // 标题/播放态与副标题一并在 contentTextChanged 里参与比较。
                    val nextContent = contentTextChanged(currentTitle, pos, currentSubtitle, playing)
                    if (nextContent != null) {
                        pushNotification(currentTitle, currentSubtitle, playing, nextContent)
                    }
                    mainHandler.postDelayed(this, PROGRESS_TICK_MS)
                } else {
                    if (progressTicker === this) progressTicker = null
                    pushNotification(currentTitle, currentSubtitle, playing)
                }
            }
        }
        mainHandler.postDelayed(progressTicker!!, PROGRESS_TICK_MS)
    }

    private fun stopProgressTicker() {
        progressTicker?.let { mainHandler.removeCallbacks(it) }
        progressTicker = null
    }

    private var progressTicker: Runnable? = null

    private fun pushNotification(
        title: String,
        subtitle: String,
        playing: Boolean,
        content: String = notificationContentText(videoPositionMs(), subtitle, playing)
    ) {
        ensureMediaSession()
        bestEffort {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .notify(NOTIFICATION_ID, buildNotification(title, subtitle, playing, content))
        }
    }

    private fun finishSelf() {
        active = false
        currentTitle = ""
        currentSubtitle = ""
        currentLyric = null
        releaseMediaSession()
        bestEffort { PlatformCompat.stopForegroundRemove(this) }
        stopSelf()
    }

    private fun createNotificationChannel() {
        NotificationHelper.createMediaChannel(this, CHANNEL_ID, R.string.channel_video, R.string.channel_video_desc)
    }

    /**
     * 组装视频播放通知。
     *
     * 通知本体交给 [MediaNotificationBuilder]：按钮顺序（prev → toggle → next）、
     * requestCode、MediaStyle 紧凑视图与 action 目标服务（[VideoPlaybackService]）
     * 与音乐通知共用同一套实现。这里只算视频专属的副标题、内容 Intent 与资源，
     * 并把本次渲染写入 [rendered] 快照。
     */
    private fun buildNotification(
        title: String,
        subtitle: String,
        playing: Boolean,
        content: String = notificationContentText(videoPositionMs(), subtitle, playing)
    ): Notification {
        val contentIntent = Intent(this, MainPagerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainPagerActivity.EXTRA_TARGET_PAGE, MainPagerActivity.PAGE_SEARCH)
        }
        // 副标题只算一次：通知里 setContentText 的值与快照里的值必须一致。
        rendered = Rendered(title, playing, content)
        val playPauseIcon = if (playing) R.drawable.ic_media_pause else R.drawable.ic_media_play
        val playPauseLabelRes = if (playing) R.string.btn_pause else R.string.btn_play
        return MediaNotificationBuilder.buildMediaNotification(
            context = this,
            channelId = CHANNEL_ID,
            title = title,
            contentText = content,
            contentIntent = contentIntent,
            targetServiceClass = VideoPlaybackService::class.java,
            toggleAction = ACTION_TOGGLE,
            toggleIconRes = playPauseIcon,
            toggleLabelRes = playPauseLabelRes,
            prevAction = ACTION_PREV,
            prevIconRes = R.drawable.ic_media_previous,
            prevLabelRes = R.string.btn_prev_video_short,
            nextAction = ACTION_NEXT,
            nextIconRes = R.drawable.ic_media_next,
            nextLabelRes = R.string.btn_next_video_short,
            sessionToken = mediaSession?.sessionToken
        )
    }
}
