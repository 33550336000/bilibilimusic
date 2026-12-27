package com.tilixibiesi.bili
import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.data.VideoProgressStore
import com.tilixibiesi.model.BiliVideo
import com.tilixibiesi.service.VideoPlaybackService
import com.tilixibiesi.ui.BaseActivity
import com.tilixibiesi.ui.widget.DanmakuView
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.DialogHelper
import com.tilixibiesi.util.VideoPlaybackController

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.*
import android.widget.*

import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
/**
 * 全屏 B 站视频播放器：SurfaceTexture 渲染 + 手势控制 + 弹幕 + 字幕 + 记忆播放进度。
 *
 * ## 为什么实现 [VideoPlaybackController.Target]
 * 通知栏、耳机按键、桌面前台服务（[VideoPlaybackService]）都在别的进程上下文里，
 * 拿不到这个对象。它们通过 [VideoPlaybackController] 这个静态中转调用过来，
 * 本类在 [initialize] 时 attach、[close] 时 detach。这也是项目里唯一允许
 * service 层反向调用 ui 层的地方。
 *
 * ## 职责划分
 * - 播放/进度：本类自己持有 [MediaPlayer]
 * - 弹幕：委托给 [BiliDanmakuController]
 * - 进度落盘：委托给 [BiliProgressSaver]（内部走 [VideoProgressStore]）
 * - 歌词：委托给 [BiliLyricHelper] + [BiliLyricStore]
 * - 上下滑动切视频：委托给 [BiliSwitchController]
 * 本类只做编排，不重复实现这些子模块的逻辑。
 */
class BiliVideoPlayer(private val activity: BaseActivity) : VideoPlaybackController.Target {

    interface Callback {
        fun onFullscreenOpened()
        fun onFullscreenClosed()
        fun setSystemUIForFullscreen()
        fun restoreSystemUI()
        fun setFullScreen()
        fun onRequestSwitchNext()
        fun onRequestSwitchPrevious()

        fun onRequestNeighbor(direction: Int): BiliVideo? = null

        fun onDanmakuToggled(enabled: Boolean) {}
    }

    var callback: Callback? = null

    val isFullscreenActive: Boolean
        get() = ::layoutFullscreen.isInitialized && layoutFullscreen.visibility == View.VISIBLE
    private val context: Context = activity
    private lateinit var layoutFullscreen: FrameLayout
    private lateinit var textureView: TextureView
    private lateinit var tvTitle: TextView
    private lateinit var btnPlayPause: ImageButton
    private lateinit var seekBar: SeekBar
    private lateinit var tvTime: TextView
    private var btnAddToHistory: ImageButton? = null
    private var btnDanmakuToggle: ImageButton? = null
    private val handler = Handler(Looper.getMainLooper())
    private var progressUpdater: Runnable? = null
    private var isControlsVisible = true
    private var lastTapTime = 0L
    private val doubleTapInterval = 250L
    private var touchStartX = 0f
    private var touchStartY = 0f
    private var touchDownRawY = 0f
    private var gestureActive = false

    private var seekGestureMode = GESTURE_NONE
    private var seekAnchorX = 0f
    private var seekAnchorPos = 0
    private var lastSeekTarget = Int.MIN_VALUE
    private var isSeekingByGesture = false
    private var controlsVisibleBeforeSeek = true
    private val hideControlsAfterSeekRunnable = Runnable {
        if (mediaPlayer?.isPlaying == true) hideAllControls()
    }
    private var currentBvid: String? = null
    private var isExpectedPrepare = false
    private val playRequestId = AtomicInteger(0)
    private var longPressTriggered = false
    private var mediaPlayer: MediaPlayer? = null

    private val danmaku = BiliDanmakuController(
        context = activity,
        handler = handler,
        positionProvider = { mediaPlayer?.let { runCatching { it.currentPosition }.getOrNull() } },
        syncAllowedProvider = {
            val mp = mediaPlayer
            mp != null && runCatching { mp.isPlaying }.getOrDefault(false) &&
                !isUserSeeking && seekCompleted && !isSeekingByGesture
        },
        requestIdProvider = { playRequestId.get() },
        onToggle = { enabled -> callback?.onDanmakuToggled(enabled) }
    )

    private val switcher = BiliSwitchController(
        handler = handler,
        container = { layoutFullscreen },
        videoView = { textureView },
        danmakuView = { danmaku.view },
        neighborProvider = { direction -> callback?.onRequestNeighbor(direction) },
        onSwitch = { direction ->
            if (direction > 0) callback?.onRequestSwitchNext()
            else callback?.onRequestSwitchPrevious()
        }
    )

    private val progress = BiliProgressSaver(
        context = activity,
        handler = handler,
        positionProvider = { mediaPlayer?.let { runCatching { it.currentPosition }.getOrNull() } },
        bvidProvider = { currentBvid },
        playingProvider = { mediaPlayer?.let { runCatching { it.isPlaying }.getOrDefault(false) } == true }
    )

    private val danmakuView: DanmakuView?
        get() = danmaku.view
    private var surface: Surface? = null
    private var videoWidth: Int = 0
    private var videoHeight: Int = 0
    private var isUserSeeking = false
    private var seekCompleted = true
    private val longPressRunnable = Runnable {
        if (runCatching { mediaPlayer?.isPlaying }.getOrDefault(false) != true) return@Runnable
        // Context.VIBRATOR_SERVICE 在 API 31 起废弃，改用 VibratorManager
        val vibrator = if (Build.VERSION.SDK_INT >= 31) {
            (activity.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)
                ?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            activity.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        if (vibrator != null) {
            // VibrationEffect 是 API 26+；更早的系统走旧的 vibrate(long) 重载
            if (Build.VERSION.SDK_INT >= 26) {
                vibrator.vibrate(VibrationEffect.createOneShot(50, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(50)
            }
        }
        setPlaybackSpeed(2.0f)
        longPressTriggered = true
    }

    var currentVideoUrl: String = ""
        private set
    var currentVideoTitle: String = ""
        private set

    private var videoNotificationActive = false
    private var currentVideoAuthor: String = ""

    companion object {
        private const val TAG = "BiliVideoPlayer"
        private const val GESTURE_NONE = 0
        private const val GESTURE_SEEK = 1
        private const val GESTURE_VERTICAL = 2
        private const val GESTURE_SLOP_PX = 30f
        private const val HIDE_CONTROLS_DELAY_MS = 1500L

        /** 长按进入倍速播放的触发时长。 */
        private const val LONG_PRESS_DELAY_MS = 800L

        @Volatile
        private var currentPlayingInstance: WeakReference<BiliVideoPlayer>? = null
        private fun getCurrentPlayingInstance(): BiliVideoPlayer? {
            return currentPlayingInstance?.get()
        }
        fun stopCurrentVideo() {
            val instance = getCurrentPlayingInstance()
            if (instance != null) {
                instance.close()
            }
            currentPlayingInstance = null
        }
    }
    fun initialize(
        layoutFullscreenVideo: FrameLayout,
        textureViewVideo: TextureView,
        titleTv: TextView,
        playPauseBtn: ImageButton,
        progressBar: SeekBar,
        timeTv: TextView,
        addToHistoryBtn: ImageButton? = null,
        danmaku: DanmakuView? = null,
        danmakuToggleBtn: ImageButton? = null,
        switchPreview: FrameLayout? = null,
        switchCover: ImageView? = null,
        switchTitle: TextView? = null,
        switchAuthor: TextView? = null,
        switchInfo: View? = null
    ) {
        layoutFullscreen = layoutFullscreenVideo
        textureView = textureViewVideo
        tvTitle = titleTv
        btnPlayPause = playPauseBtn
        seekBar = progressBar
        tvTime = timeTv
        btnAddToHistory = addToHistoryBtn
        btnDanmakuToggle = danmakuToggleBtn
        switcher.attach(switchPreview, switchCover, switchTitle, switchAuthor, switchInfo)
        this.danmaku.attach(danmaku, danmakuToggleBtn)

        textureView.surfaceTextureListener = surfaceTextureListener
        releaseMediaPlayer()

        layoutFullscreen.setBackgroundColor(Color.BLACK)
        btnPlayPause.background = null
        btnPlayPause.setBackgroundColor(Color.TRANSPARENT)

        layoutFullscreen.isClickable = true
        layoutFullscreen.isFocusable = true
        textureView.isClickable = false
        textureView.isFocusable = false

        btnPlayPause.setOnClickListener {
            togglePlayPause()
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    tvTime.text = context.getString(
                        R.string.player_time_format,
                        formatTime(progress),
                        formatTime(mediaPlayer?.duration ?: 0)
                    )
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                isUserSeeking = true
                seekCompleted = false
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekBar?.let {
                    val pos = it.progress
                    mediaPlayer?.seekTo(pos)
                    currentBvid?.let { bvid -> saveProgress(bvid, pos) }
                    flushProgress(sync = true)
                }
            }
        })

        @SuppressLint("ClickableViewAccessibility")
        layoutFullscreen.setOnTouchListener { _, ev ->
            if (layoutFullscreen.visibility != View.VISIBLE) {
                false
            } else {
                try {
                    handleTouchEvent(ev)
                } catch (_: Exception) {
                    AppLog.d(TAG, "处理触摸事件失败")
                    false
                }
            }
        }
    }

    private val surfaceTextureListener = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
            surface = Surface(st)
            mediaPlayer?.setSurface(surface)
            textureView.post { updateLayoutForOrientation() }
        }

        override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
            updateLayoutForOrientation()
        }

        override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
            mediaPlayer?.setSurface(null)
            surface = null
            return true
        }

        override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
            switcher.onFirstFrame()
        }
    }

    private fun updateLayoutForOrientation() {
        val params = textureView.layoutParams as? FrameLayout.LayoutParams ?: return

        if (videoWidth <= 0 || videoHeight <= 0) {
            params.width = FrameLayout.LayoutParams.MATCH_PARENT
            params.height = FrameLayout.LayoutParams.MATCH_PARENT
            params.gravity = Gravity.CENTER
            textureView.layoutParams = params
            return
        }

        val parentWidth = layoutFullscreen.width
        val parentHeight = layoutFullscreen.height
        if (parentWidth <= 0 || parentHeight <= 0) {
            textureView.post { updateLayoutForOrientation() }
            return
        }

        val scaleX = parentWidth.toFloat() / videoWidth
        val scaleY = parentHeight.toFloat() / videoHeight
        val scale = Math.min(scaleX, scaleY)

        params.width = (videoWidth * scale).toInt()
        params.height = (videoHeight * scale).toInt()
        params.gravity = Gravity.CENTER

        textureView.layoutParams = params
    }
    fun close() {
        isExpectedPrepare = false
        saveCurrentProgress()
        flushProgress(sync = true)
        stopProgressUpdater()
        stopProgressSaver()
        resetDanmakuState()
        switcher.release()
        releaseMediaPlayer()

        detachVideoNotification()
        layoutFullscreen.visibility = View.GONE
        callback?.restoreSystemUI()
        callback?.setFullScreen()
        callback?.onFullscreenClosed()
        currentVideoUrl = ""
        currentVideoTitle = ""
        currentVideoAuthor = ""
        currentBvid = null
        // close() 也会从 onDestroy 走一遍。对已经销毁的 Activity 设置方向虽然不会崩，
        // 但属于无意义的状态写入，直接用 runCatching 兜住。
        runCatching { activity.requestedOrientation = SpUtils.getScreenOrientation(activity) }
            .onFailure { AppLog.d(TAG, "恢复屏幕方向失败: ${it.message}") }
        synchronized(BiliVideoPlayer::class.java) {
            val current = currentPlayingInstance?.get()
            if (current === this) {
                currentPlayingInstance = null
            }
        }
    }

    private val singleClickRunnable = Runnable {
        toggleControlsVisibility()
    }

    /**
     * 全屏播放器的手势总入口。返回 true 表示事件已被本控件消费。
     *
     * 只有全屏层可见时才接管手势，落在控件（进度条、按钮）上的事件直接放行。
     * 本方法只做两件前置判断，然后把四种 action 分派给 [handleGestureDown] /
     * [handleGestureMove] / [handleGestureCancel] / [handleGestureUp]。
     *
     * ## 手势状态机
     * 一次完整的触摸会经历 `DOWN →（MOVE*）→ UP | CANCEL`，状态由几个字段共同描述：
     *
     * - [gestureActive]：本次触摸序列是否仍被本控件接管。置 false 后后续 MOVE/UP 直接吞掉。
     * - [longPressTriggered]：长按（倍速）是否已触发。触发后模式被**锁定**，
     *   不再切换到横滑/竖滑，直到 UP/CANCEL 复位 playbackSpeed。
     * - [seekGestureMode]：`NONE` 尚未判定方向 → `SEEK`（横滑）/ `VERTICAL`（竖滑）。
     *   方向在第一次 MOVE 超过 [GESTURE_SLOP_PX] 且主轴达到次轴的 1.2 倍时才确定，
     *   一旦确定就不再改变，避免斜着划时来回抖。
     * - [lastSeekTarget]：横滑 seek 的预览位置，用 `Int.MIN_VALUE` 表示「本次还没开始 seek」，
     *   首次出现有效值时才记录锚点 [seekAnchorX] / [seekAnchorPos] 并接管进度条。
     *
     * 各模式的行为：
     *
     * | 模式 | 触发方式 | 行为 |
     * |------|----------|------|
     * | [GESTURE_NONE] | 刚按下 | 位移超过 [GESTURE_SLOP_PX] 后按主方向判定 |
     * | [GESTURE_SEEK] | 横向滑动 | 以按下点为锚点按屏幕宽度比例换算目标进度，抬起才真正 seek |
     * | [GESTURE_VERTICAL] | 纵向滑动 | 交给 [switcher] 上下切换上一个/下一个视频 |
     * | 长按 | 按住 [LONG_PRESS_DELAY_MS] 且正在播放 | 倍速播放，松手恢复 1.0x |
     * | 单击/双击 | 位移 < 10px | [doubleTapInterval] 内点两次算双击（暂停/播放），否则算单击（切换控制栏） |
     *
     * ## 优先级
     * 长按 > 竖滑（[switcher]）> 横滑 seek > 单击/双击。
     * 手指落在顶部阈值区（状态栏下方 100dp 内）时不启动长按。
     *
     * @return 本控件是否消费了这次事件。
     */
    fun handleTouchEvent(ev: MotionEvent): Boolean {
        if (layoutFullscreen.visibility != View.VISIBLE) return false
        if (isTouchOnControl(ev)) return false

        when (ev.action) {
            MotionEvent.ACTION_DOWN -> handleGestureDown(ev)
            MotionEvent.ACTION_MOVE -> return handleGestureMove(ev)
            MotionEvent.ACTION_CANCEL -> return handleGestureCancel()
            MotionEvent.ACTION_UP -> return handleGestureUp(ev)
        }
        return true
    }

    /** 触摸开始：清空上一次遗留的手势状态，并按落点决定是否排入长按。 */
    private fun handleGestureDown(ev: MotionEvent) {
        val topThreshold = getStatusBarHeight() + dpToPx(100)
        touchDownRawY = ev.rawY
        touchStartX = ev.x
        touchStartY = ev.y
        longPressTriggered = false
        seekGestureMode = GESTURE_NONE
        lastSeekTarget = Int.MIN_VALUE
        isSeekingByGesture = false
        gestureActive = true
        switcher.reset()
        handler.removeCallbacks(hideControlsAfterSeekRunnable)
        // 顶部阈值区内不触发长按，避免和下拉通知栏/状态栏手势冲突。
        if (touchDownRawY >= topThreshold && mediaPlayer?.isPlaying == true) {
            handler.postDelayed(longPressRunnable, LONG_PRESS_DELAY_MS)
        }
    }

    /** 移动：先消长按，再判定方向，最后按已锁定的模式分派。 */
    private fun handleGestureMove(ev: MotionEvent): Boolean {
        if (!gestureActive) return true
        val dx = ev.x - touchStartX
        val dy = ev.y - touchStartY
        if (Math.abs(dx) > GESTURE_SLOP_PX || Math.abs(dy) > GESTURE_SLOP_PX) {
            handler.removeCallbacks(longPressRunnable)
        }
        if (longPressTriggered) return true
        if (seekGestureMode == GESTURE_NONE) {
            when {
                Math.abs(dx) > GESTURE_SLOP_PX && Math.abs(dx) > Math.abs(dy) * 1.2f ->
                    seekGestureMode = GESTURE_SEEK
                Math.abs(dy) > GESTURE_SLOP_PX && Math.abs(dy) > Math.abs(dx) * 1.2f ->
                    seekGestureMode = GESTURE_VERTICAL
            }
        }
        if (seekGestureMode == GESTURE_VERTICAL) {
            switcher.onDrag(dy)
            return true
        }
        if (seekGestureMode == GESTURE_SEEK) {
            updateSeekByGesture(ev.x)
        }
        return true
    }

    /**
     * 横滑 seek 的实时预览。首次调用时记录锚点（起点位置与起始播放进度），
     * 之后的位移都相对锚点换算，避免累加误差。
     */
    private fun updateSeekByGesture(currentX: Float) {
        val duration = mediaPlayer?.duration ?: 0
        if (duration <= 0) return
        if (lastSeekTarget == Int.MIN_VALUE) {
            isSeekingByGesture = true
            seekAnchorX = touchStartX
            seekAnchorPos = mediaPlayer?.currentPosition ?: 0
            controlsVisibleBeforeSeek = isControlsVisible
            if (!isControlsVisible) showAllControls()
        }
        val viewWidth = textureView.width.takeIf { it > 0 } ?: return
        val travel = currentX - seekAnchorX
        val newPos = (seekAnchorPos + travel / viewWidth * duration).toInt()
            .coerceIn(0, duration)
        lastSeekTarget = newPos
        updateSeekPreview(newPos, duration)
    }

    /** 取消：回滚预览、复位长按倍速与手势状态，不落盘。 */
    private fun handleGestureCancel(): Boolean {
        handler.removeCallbacks(longPressRunnable)
        if (longPressTriggered) {
            setPlaybackSpeed(1.0f)
            longPressTriggered = false
        }
        switcher.onCancel()
        cancelGestureState()
        gestureActive = false
        return true
    }

    /** 抬起：按优先级依次处理 竖滑 > 长按 > 横滑 seek > 单击/双击。 */
    private fun handleGestureUp(ev: MotionEvent): Boolean {
        handler.removeCallbacks(longPressRunnable)
        if (!gestureActive) return true
        gestureActive = false
        val wasLongPress = longPressTriggered
        if (wasLongPress) {
            setPlaybackSpeed(1.0f)
            longPressTriggered = false
        }

        val dx = ev.x - touchStartX
        val dy = ev.y - touchStartY

        if (seekGestureMode == GESTURE_VERTICAL) {
            switcher.onRelease(dy)
            return true
        }

        if (wasLongPress) {
            resetSeekGesture()
            return true
        }

        if (seekGestureMode == GESTURE_SEEK && lastSeekTarget != Int.MIN_VALUE) {
            commitSeekGesture()
            return true
        }

        if (Math.abs(dx) < 10 && Math.abs(dy) < 10) {
            handleTap()
        }
        return true
    }

    /** 确认横滑 seek：真正跳转、同步弹幕/进度并落下进度条。 */
    private fun commitSeekGesture() {
        val duration = mediaPlayer?.duration ?: 0
        if (duration > 0) {
            val finalPos = lastSeekTarget.coerceIn(0, duration)
            if (finalPos != (mediaPlayer?.currentPosition ?: -1)) {
                mediaPlayer?.seekTo(finalPos)
            }
            updateSeekPreview(finalPos, duration)
            danmakuView?.seek(finalPos.toLong())
            currentBvid?.let { bvid -> saveProgress(bvid, finalPos) }
            flushProgress(sync = true)
        }
        resetSeekGesture()
        seekCompleted = false
        handler.removeCallbacks(hideControlsAfterSeekRunnable)
        if (!controlsVisibleBeforeSeek) {
            handler.postDelayed(hideControlsAfterSeekRunnable, HIDE_CONTROLS_DELAY_MS)
        }
    }

    /** 单击/双击判定：与上次点击间隔小于 [doubleTapInterval] 视为双击（暂停/播放）。 */
    private fun handleTap() {
        val now = System.currentTimeMillis()
        if (now - lastTapTime < doubleTapInterval) {
            handler.removeCallbacks(singleClickRunnable)
            togglePlayPause()
            lastTapTime = 0
        } else {
            handler.removeCallbacks(singleClickRunnable)
            lastTapTime = now
            handler.postDelayed(singleClickRunnable, 0)
        }
    }

    /** 只复位 seek 相关的三个字段，不动 [gestureActive]。 */
    private fun resetSeekGesture() {
        lastSeekTarget = Int.MIN_VALUE
        seekGestureMode = GESTURE_NONE
        isSeekingByGesture = false
    }
    private fun cancelGestureState() {
        if (isSeekingByGesture) {
            val mp = mediaPlayer
            if (mp != null) {
                runCatching { updateSeekPreview(mp.currentPosition, mp.duration) }
                    .onFailure { AppLog.d(TAG, "刷新进度预览失败: ${it.message}") }
            }
            handler.removeCallbacks(hideControlsAfterSeekRunnable)
            if (!controlsVisibleBeforeSeek) {
                handler.postDelayed(hideControlsAfterSeekRunnable, HIDE_CONTROLS_DELAY_MS)
            }
        }
        lastSeekTarget = Int.MIN_VALUE
        seekGestureMode = GESTURE_NONE
        isSeekingByGesture = false
    }

    private fun updateSeekPreview(pos: Int, duration: Int) {
        if (seekBar.max != duration) seekBar.max = duration
        seekBar.progress = pos.coerceIn(0, duration)
        tvTime.text = context.getString(
            R.string.player_time_format,
            formatTime(pos),
            formatTime(duration)
        )
    }

    fun onVideoSwitched(firstFrameReady: Boolean = false) = switcher.onSwitched(firstFrameReady)

    private fun loadDanmaku(cid: Long, cookie: String, requestId: Int) = danmaku.load(cid, cookie, requestId)

    private fun startDanmakuSync() = danmaku.startSync()

    private fun stopDanmakuSync() = danmaku.stopSync()

    private fun syncDanmakuToPosition(posMs: Int) = danmaku.syncTo(posMs)

    private fun resetDanmakuState() = danmaku.reset()

    fun onHostPause() = danmaku.onHostPause()

    fun onHostResume() = danmaku.onHostResume()

    private fun resumeDanmakuIfPlaying() = danmaku.resumeIfPlaying()

    fun onConfigurationChanged(newConfig: Configuration) {
        if (layoutFullscreen.visibility == View.VISIBLE) {
            handler.post {
                callback?.setSystemUIForFullscreen()
                updateControlsPositionForOrientation(newConfig.orientation)
                textureView.post { updateLayoutForOrientation() }
            }
        }
    }

    private fun togglePlayPause() {
        val mp = mediaPlayer ?: return
        if (mp.isPlaying) {
            mp.pause()
            btnPlayPause.setImageResource(R.drawable.ic_media_play)
            stopProgressUpdater()
            danmaku.onPlaybackPaused()
            saveCurrentProgress()
            flushProgress(sync = true)
        } else {
            mp.start()
            btnPlayPause.setImageResource(R.drawable.ic_media_pause)
            startProgressUpdater()
            danmaku.onPlaybackResumed(mp.currentPosition)
        }
        syncVideoNotificationState()
    }

    private fun attachVideoNotification() {
        if (videoNotificationActive) return
        videoNotificationActive = true
        VideoPlaybackController.attach(this)
        VideoPlaybackService.show(activity, currentVideoTitle, currentVideoAuthor)
        flushPendingLyric()
    }

    private fun detachVideoNotification() {
        VideoPlaybackController.detach(this)
        cancelLyricLoad()
        pendingLyric = null
        pendingLyricBvid = null
        if (!videoNotificationActive) return
        videoNotificationActive = false
        VideoPlaybackService.stop(activity)
    }

    private fun syncVideoNotificationState() {
        if (!videoNotificationActive) return
        VideoPlaybackService.updateState(activity, mediaPlayer?.isPlaying == true)
    }

    private fun loadLyric(bvid: String, cid: Long, durationSec: Int, requestId: Int) {
        if (lyricInFlight) return
        lyricInFlight = true
        AppExecutors.io.execute {
            val lyric = BiliLyricHelper.fetch(
                bvid = bvid,
                cid = cid,
                durationSec = durationSec,
                cookie = SpUtils.getBiliCookie(activity)
            )
            handler.post {
                if (requestId != playRequestId.get()) return@post
                pendingLyric = lyric
                pendingLyricBvid = bvid
                if (videoNotificationActive) {
                    VideoPlaybackService.attachLyric(activity, lyric)
                }
            }
        }
    }

    private fun flushPendingLyric() {
        val bvid = pendingLyricBvid ?: return
        if (bvid != currentBvid) {
            pendingLyric = null
            pendingLyricBvid = null
            return
        }
        val lyric = pendingLyric
        pendingLyric = null
        pendingLyricBvid = null
        VideoPlaybackService.attachLyric(activity, lyric)
    }

    private var pendingLyric: BiliLyric? = null
    private var pendingLyricBvid: String? = null

    private fun cancelLyricLoad() {
        lyricInFlight = false
    }

    private var lyricInFlight = false

    override fun pause() {
        runOnUiThread { if (mediaPlayer?.isPlaying == true) togglePlayPause() }
    }

    override fun resume() {
        runOnUiThread {
            val mp = mediaPlayer ?: return@runOnUiThread
            if (!mp.isPlaying) togglePlayPause()
        }
    }

    override fun switchPrevious() {
        runOnUiThread { callback?.onRequestSwitchPrevious() }
    }

    override fun switchNext() {
        runOnUiThread { callback?.onRequestSwitchNext() }
    }

    override fun getPosition(): Int = try {
        mediaPlayer?.currentPosition ?: 0
    } catch (_: IllegalStateException) {
        AppLog.d(TAG, "读取播放进度失败")
        0
    }

    override fun getDuration(): Int = try {
        mediaPlayer?.duration ?: 0
    } catch (_: IllegalStateException) {
        AppLog.d(TAG, "读取时长失败")
        0
    }

    override fun seekTo(positionMs: Int) {
        runOnUiThread {
            val mp = mediaPlayer ?: return@runOnUiThread
            val dur = getDuration()
            val target = if (dur > 0) positionMs.coerceIn(0, dur) else positionMs
            runCatching { mp.seekTo(target) }
                .onFailure { AppLog.d(TAG, "跳转到 ${target}ms 失败: ${it.message}") }
        }
    }

    private fun runOnUiThread(action: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) action() else handler.post(action)
    }

    private fun saveProgress(bvid: String, position: Int) = progress.put(bvid, position)

    private fun flushProgress(sync: Boolean) = progress.flush(sync)

    private fun startProgressSaver() = progress.start()

    private fun loadProgress(bvid: String): Int = progress.load(bvid)

    fun saveCurrentProgress() = progress.saveCurrent()

    fun saveCurrentProgressNow() {
        progress.saveCurrent()
        progress.flush(sync = true)
    }

    private fun toggleControlsVisibility() {
        if (isControlsVisible) hideAllControls() else showAllControls()
    }

    private fun showAllControls() {
        btnPlayPause.visibility = View.VISIBLE
        seekBar.visibility = View.VISIBLE
        tvTitle.visibility = View.VISIBLE
        tvTime.visibility = View.VISIBLE
        btnAddToHistory?.visibility = View.VISIBLE
        btnDanmakuToggle?.visibility = View.VISIBLE
        isControlsVisible = true
    }

    private fun hideAllControls() {
        btnPlayPause.visibility = View.GONE
        seekBar.visibility = View.GONE
        tvTitle.visibility = View.GONE
        tvTime.visibility = View.GONE
        btnAddToHistory?.visibility = View.GONE
        btnDanmakuToggle?.visibility = View.GONE
        isControlsVisible = false
    }

    private fun setPlaybackSpeed(speed: Float) {
        val mp = mediaPlayer
        if (mp != null) {
            val wasPlaying = runCatching { mp.isPlaying }.getOrDefault(false)
            // playbackParams / PlaybackParams 是 API 23+；更早的系统没有倍速能力，直接跳过
            if (Build.VERSION.SDK_INT >= 23) {
                runCatching { mp.playbackParams = PlaybackParams().setSpeed(speed) }
                    .onFailure { AppLog.d(TAG, "设置播放速度 ${speed}x 失败: ${it.message}") }
                if (!wasPlaying && runCatching { mp.isPlaying }.getOrDefault(false)) {
                    runCatching { mp.pause() }
                        .onFailure { AppLog.d(TAG, "倍速后恢复原暂停状态失败: ${it.message}") }
                }
            }
        }
        danmaku.setPlaybackSpeed(speed)
    }

    private fun stopProgressSaver() = progress.stop()

    private fun startProgressUpdater() {
        stopProgressUpdater()
        startDanmakuSync()
        progressUpdater = object : Runnable {
            override fun run() {
                val mp = mediaPlayer
                if (mp == null) {

                    handler.postDelayed(this, 500)
                    return
                }
                if (mp.isPlaying && !isUserSeeking && seekCompleted && !isSeekingByGesture) {
                    // duration 在播放器切到 error/released 时会抛 IllegalStateException，
                    // 而这个 Runnable 每 500ms 跑一次，一旦抛出就再也不会重新排期，
                    // 进度条会从此卡死。这里整段兜住，失败按"本轮跳过"处理。
                    bestEffort {
                        val position = mp.currentPosition
                        val duration = mp.duration
                        syncDanmakuToPosition(position)
                        seekBar.progress = position
                        tvTime.text = context.getString(
                            R.string.player_time_format,
                            formatTime(position),
                            formatTime(duration)
                        )
                    }
                }
                handler.postDelayed(this, 500)
            }
        }
        handler.post(progressUpdater!!)
        startProgressSaver()
    }

    private fun stopProgressUpdater() {
        progressUpdater?.let { handler.removeCallbacks(it) }
        progressUpdater = null
        stopDanmakuSync()
        stopProgressSaver()
    }

    private fun releaseMediaPlayer() {

        val mp = mediaPlayer
        mediaPlayer = null
        if (mp != null) {
            runCatching {
                if (mp.isPlaying) mp.stop()
            }.onFailure { AppLog.d(TAG, "释放前 stop 失败: ${it.message}") }
            runCatching { mp.setSurface(null) }
                .onFailure { AppLog.d(TAG, "释放前 setSurface 失败: ${it.message}") }
            runCatching { mp.reset() }
                .onFailure { AppLog.d(TAG, "释放前 reset 失败: ${it.message}") }
            runCatching { mp.release() }
                .onFailure { AppLog.d(TAG, "release 失败: ${it.message}") }
        }
    }

    private fun stopPlaybackAndClear() {
        isExpectedPrepare = false
        saveCurrentProgress()
        flushProgress(sync = true)
        stopProgressUpdater()
        stopProgressSaver()
        resetDanmakuState()
        releaseMediaPlayer()
        detachVideoNotification()
        currentVideoUrl = ""
        currentVideoTitle = ""
        currentVideoAuthor = ""
        currentBvid = null
    }

    private fun isTouchOnControl(ev: MotionEvent): Boolean {
        val rawX = ev.rawX.toInt()
        val rawY = ev.rawY.toInt()
        val controls = mutableListOf<View>(btnPlayPause, seekBar)
        btnAddToHistory?.let { controls.add(it) }
        btnDanmakuToggle?.let { controls.add(it) }
        for (c in controls) {
            if (c.visibility != View.VISIBLE) continue
            val loc = IntArray(2)
            c.getLocationOnScreen(loc)
            val rect = android.graphics.Rect(loc[0], loc[1], loc[0] + c.width, loc[1] + c.height)
            if (rect.contains(rawX, rawY)) return true
        }
        return false
    }

    private fun updateControlsPositionForOrientation(orientation: Int) {
        val params = seekBar.layoutParams as? FrameLayout.LayoutParams
        if (orientation == Configuration.ORIENTATION_LANDSCAPE) {
            params?.bottomMargin = dpToPx(40)
        } else {
            params?.bottomMargin = dpToPx(8)
        }
        seekBar.requestLayout()
    }

    private data class PlayInfo(val url: String, val cid: Long)

    /**
     * 取单文件 mp4 直链（`fnval=1` ⇒ `durl` 分支）。
     *
     * 之前这里是全项目唯一一处没有 `finally { disconnect() }` 的 `openConnection`，
     * 视频反复重试/切集时会持续泄漏连接，最终表现为 `Too many open files`。
     * 现在统一走 [BiliJsonApi]（底层 [com.tilixibiesi.network.HttpUtils]），连接回收与 412 记账都由它负责。
     */
    private fun fetchPlayInfo(bvid: String, cookie: String): PlayInfo? {
        val detail = BiliSearchHelper.getVideoDetail(bvid, cookie) ?: return null
        val cid = detail.cid
        val apiUrl = "https://api.bilibili.com/x/player/playurl" +
            "?bvid=$bvid&cid=$cid&qn=80&fnval=1&fnver=0&fourk=1"
        val outcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.VIDEO_PLAY_INFO,
            url = apiUrl,
            headers = BiliRequestHeaders.cookieOnly(cookie),
            cookie = cookie,
            parse = { json ->
                val data = json.optJSONObject("data") ?: return@request null
                val durl = data.optJSONArray("durl") ?: return@request null
                if (durl.length() <= 0) return@request null
                val url = durl.optJSONObject(0)?.optString("url", "").orEmpty()
                if (url.isEmpty()) return@request null
                PlayInfo(BiliUrls.normalize(url), cid)
            }
        )
        return when (outcome) {
            is BiliJsonApi.Outcome.Ok -> outcome.valueAs<PlayInfo?>()
            is BiliJsonApi.Outcome.BusinessError -> null
            is BiliJsonApi.Outcome.HttpError -> {
                AppLog.d(TAG, "解析播放信息失败: HTTP ${outcome.statusCode}")
                null
            }
            is BiliJsonApi.Outcome.RateLimited -> {
                AppLog.d(TAG, "解析播放信息已跳过（限流中）")
                null
            }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "解析播放信息失败: ${outcome.cause?.message}")
                null
            }
        }
    }
    private fun prepareMediaPlayer(url: String, actualStartPos: Int, thisRequestId: Int) {
        mediaPlayer = MediaPlayer().apply {
            setScreenOnWhilePlaying(true)

            setOnSeekCompleteListener { mp ->
                isUserSeeking = false
                seekCompleted = true
                syncDanmakuToPosition(mp.currentPosition)
                seekBar.progress = mp.currentPosition
                tvTime.text = context.getString(
                    R.string.player_time_format,
                    formatTime(mp.currentPosition),
                    formatTime(mp.duration)
                )
            }

            setOnPreparedListener { mp ->
                if (thisRequestId != playRequestId.get()) {
                    mp.pause()
                    return@setOnPreparedListener
                }
                if (!isExpectedPrepare) return@setOnPreparedListener

                this@BiliVideoPlayer.videoWidth = mp.videoWidth
                this@BiliVideoPlayer.videoHeight = mp.videoHeight

                textureView.post { updateLayoutForOrientation() }

                if (actualStartPos in 1 until mp.duration) {
                    mp.seekTo(actualStartPos)
                }
                mp.start()
                btnPlayPause.setImageResource(R.drawable.ic_media_pause)
                onVideoSwitched(firstFrameReady = false)
                attachVideoNotification()
                seekBar.max = mp.duration
                tvTime.text = context.getString(
                    R.string.player_time_format,
                    formatTime(mp.currentPosition),
                    formatTime(mp.duration)
                )
                startProgressUpdater()
                hideAllControls()
                setPlaybackSpeed(1.0f)
                isExpectedPrepare = false
                resumeDanmakuIfPlaying()
            }

            setOnCompletionListener {
                mediaPlayer?.seekTo(0)
                mediaPlayer?.start()
                attachVideoNotification()
                danmaku.seekTo(0L)
                currentBvid?.let { bvid ->
                    VideoProgressStore.remove(activity, bvid)
                    flushProgress(sync = false)
                }
                btnPlayPause.setImageResource(R.drawable.ic_media_pause)
                seekBar.progress = 0
                tvTime.text = context.getString(
                    R.string.player_time_placeholder,
                    formatTime(mediaPlayer?.duration ?: 0)
                )
                startProgressUpdater()
                resumeDanmakuIfPlaying()
            }

            setOnErrorListener { _, what, extra ->
                switcher.reset(force = true, animate = false)
                true
            }

            if (surface != null) setSurface(surface)

            try {
                val headers = mapOf(
                    "Referer" to "https://www.bilibili.com/",
                    "User-Agent" to "Mozilla/5.0"
                )
                setDataSource(activity, Uri.parse(url), headers)
                prepareAsync()
            } catch (e: Exception) {
                AppLog.d(TAG, "设置播放数据源失败: ${e.message}")
                releaseMediaPlayer()
            }
        }
    }

    fun play(video: BiliVideo, startPosition: Int = 0) {
        synchronized(BiliVideoPlayer::class.java) {
            val oldPlayer = currentPlayingInstance?.get()
            if (oldPlayer != null && oldPlayer != this) {
                oldPlayer.close()
            }
            currentPlayingInstance = WeakReference(this)
        }

        stopPlaybackAndClear()
        isUserSeeking = false
        seekCompleted = true

        val bvid = video.bvid
        currentBvid = bvid
        val filePosition = loadProgress(bvid)
        val actualStartPos = if (startPosition > 0) startPosition else filePosition
        isExpectedPrepare = true

        val loadingDialog = DialogHelper.createLoadingDialog(activity, LanguageUtils.getString(activity, R.string.loading_video))
        loadingDialog.show()

        val thisRequestId = playRequestId.incrementAndGet()

        AppExecutors.io.execute {
            val cookie = SpUtils.getBiliCookie(activity)
            val info = fetchPlayInfo(bvid, cookie)

            handler.post {
                if (thisRequestId != playRequestId.get()) {
                    loadingDialog.dismiss()
                    detachVideoNotification()
                    return@post
                }
                loadingDialog.dismiss()
                if (info == null) {
                    switcher.reset(force = true, animate = false)
                    Toast.makeText(activity, LanguageUtils.getString(activity, R.string.get_link_failed), Toast.LENGTH_SHORT).show()
                    detachVideoNotification()
                    return@post
                }
                val url = info.url

                currentVideoTitle = video.title
                currentVideoAuthor = video.author
                currentVideoUrl = url
                loadDanmaku(info.cid, cookie, thisRequestId)
                loadLyric(bvid, info.cid, parseDurationSeconds(video.duration), thisRequestId)
                prepareMediaPlayer(url, actualStartPos, thisRequestId)

                tvTitle.text = video.title
                layoutFullscreen.visibility = View.VISIBLE
                callback?.setSystemUIForFullscreen()
                // View.setForeground 是 API 23+；低版本本来也没有前景层
                if (Build.VERSION.SDK_INT >= 23) {
                    activity.window.decorView.foreground = null
                }
                callback?.onFullscreenOpened()
            }
        }
    }

    override fun isPlaying(): Boolean = mediaPlayer?.isPlaying == true

    private fun parseDurationSeconds(raw: String): Int {
        val parts = raw.split(":")
        return when (parts.size) {
            2 -> (parts[0].toIntOrNull() ?: 0) * 60 + (parts[1].toIntOrNull() ?: 0)
            3 -> (parts[0].toIntOrNull() ?: 0) * 3600 +
                (parts[1].toIntOrNull() ?: 0) * 60 + (parts[2].toIntOrNull() ?: 0)
            else -> parts.getOrNull(0)?.toIntOrNull() ?: 0
        }
    }

    /**
     * 状态栏高度，用于顶部手势阈值区判定。
     *
     * 分三段取：
     * - API 30+：`WindowInsets.Type.statusBars()`
     * - API 23-29：`rootWindowInsets.systemWindowInsetTop`
     * - API 21-22：还没有 `rootWindowInsets`，退回系统资源 `status_bar_height`
     *
     * 低版本的 `getIdentifier` 是内部资源读取，lint 的 `InternalInsetResource` /
     * `DiscouragedApi` 会提示，这里明确豁免（仅作为最后兜底，30+ 不会走这条路径）。
     */
    @SuppressLint("InternalInsetResource", "DiscouragedApi")
    private fun getStatusBarHeight(): Int {
        if (Build.VERSION.SDK_INT >= 30) {
            val insets = activity.window.decorView.rootWindowInsets
            return insets?.getInsets(WindowInsets.Type.statusBars())?.top ?: 0
        }
        if (Build.VERSION.SDK_INT >= 23) {
            @Suppress("DEPRECATION")
            val top = activity.window.decorView.rootWindowInsets?.systemWindowInsetTop ?: 0
            return top
        }
        val resId = activity.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) activity.resources.getDimensionPixelSize(resId) else 0
    }

    private fun dpToPx(dp: Int): Int = (dp * activity.resources.displayMetrics.density).toInt()

    private fun formatTime(ms: Int): String {
        val sec = ms / 1000
        return String.format(Locale.ROOT, "%02d:%02d", sec / 60, sec % 60)
    }
}
