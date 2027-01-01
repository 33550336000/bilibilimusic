package com.tilixibiesi.service.playback

import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AudioFocusController

import android.content.Context
import android.media.AudioManager
import android.os.Handler

/**
 * 音频焦点门面：[AudioFocusController] 负责低层申请/放弃，[Listener] 回调表达播放器意图，
 * 服务负责 `start()/pause()`；回调经 `Handler` 派发到主线程。
 *
 * 策略由「音频焦点模式」决定：打断模式事件驱动（暂停但保留焦点，等系统 GAIN 续播）；
 * 独占/完全模式暂停后 300ms 重抢一次焦点（[RETRY_DELAY_MS]）。
 */
class FocusController(
    private val context: Context,
    private val handler: Handler,
    private val listener: Listener
) : AudioManager.OnAudioFocusChangeListener {

    /** 回调只表达意图，`MediaPlayer` 与状态广播由调用方执行（见 [PlaybackSession.isUserPaused]）。 */
    interface Listener {
        /** 焦点恢复/延迟授予成功，应续播；由调用方执行 start()。 */
        fun onFocusGainResume()

        /** 焦点短暂打断（通话/导航），应暂停但保留焦点。 */
        fun onFocusLossPause()

        /** 焦点永久丢失，应暂停并放弃焦点。 */
        fun onFocusLossPermanent()
    }

    /** 丢失焦点后的处置策略，由设置项「音频焦点模式」决定。 */
    private enum class Policy {
        /** 事件驱动：暂停等系统回调，不排重试定时器。 */
        INTERRUPTIVE,

        /** 暂停后 300ms 主动重抢一次焦点。 */
        FULL
    }

    private var audioFocus: AudioFocusController? = null
    private var policy: Policy = Policy.FULL

    /**
     * 延迟授予后的自动续播信号：`DELAYED` 时置 true，由 [handleGain] 消费；
     * 服务在 `onPrepared` 读它区分「等 GAIN」与「没拿到」，与 [isHeld] 不可互替。
     */
    var pendingResumeOnGain: Boolean = false
        private set

    /**
     * 此刻是否确认持有音频焦点，供异步 `prepare` 落地时判决能否出声（区别于 [pendingResumeOnGain]）；
     * 仅 `GRANTED` / `AUDIOFOCUS_GAIN` 置 true，[abandon] 与任何 LOSS 置 false。
     */
    @Volatile
    var isHeld: Boolean = false
        private set

    /** [Policy.FULL] 下唯一的重抢重试；单字段防止连续 LOSS 叠加定时器。 */
    private val resumeRunnable = object : Runnable {
        override fun run() {
            val focus = audioFocus ?: return
            // 只有重抢成功才续播，否则交给下一次系统 GAIN。
            if (focus.request() == AudioFocusController.Result.GRANTED) {
                isHeld = true
                listener.onFocusGainResume()
            } else {
                isHeld = false
            }
        }
    }

    /** 创建低层焦点请求并定策略；设置变更时可重复调用，先 [abandon] 避免堆积请求。 */
    fun init() {
        abandon()
        policy = if (SpUtils.getAudioFocusMode(context) == SpUtils.AUDIO_FOCUS_TRANSIENT) {
            Policy.INTERRUPTIVE
        } else {
            // 独占 / 完全（默认）模式均走 Policy.FULL
            Policy.FULL
        }
        val focus = AudioFocusController(context, this, handler)
        focus.init()
        audioFocus = focus
    }

    /** 起播前申请焦点；`DELAYED` 时置 [pendingResumeOnGain]，供后续 GAIN 决定续播。 */
    fun requestForPlayback(): AudioFocusController.Result {
        val focus = audioFocus ?: return AudioFocusController.Result.FAILED
        return when (val result = focus.request()) {
            AudioFocusController.Result.GRANTED -> {
                pendingResumeOnGain = false
                isHeld = true
                result
            }
            AudioFocusController.Result.DELAYED -> {
                pendingResumeOnGain = true
                isHeld = false
                result
            }
            AudioFocusController.Result.FAILED -> {
                pendingResumeOnGain = false
                isHeld = false
                result
            }
        }
    }

    /** 放弃焦点：停播、切歌、销毁时调用，清掉待续播标记与重试（[isHeld] 同步置 false）。 */
    fun abandon() {
        handler.removeCallbacks(resumeRunnable)
        pendingResumeOnGain = false
        isHeld = false
        audioFocus?.abandon()
    }

    /**
     * 永久丢失时是否 abandon：打断模式放弃请求等用户恢复；完全/独占模式保留请求以用 [Policy.FULL] 重抢。
     */
    fun shouldAbandonOnPermanentLoss(): Boolean = policy == Policy.INTERRUPTIVE

    /** 服务销毁时调用：在 [abandon] 基础上丢掉低层对象引用以便回收。 */
    fun release() {
        abandon()
        audioFocus = null
    }

    override fun onAudioFocusChange(focusChange: Int) {
        when (focusChange) {
            AudioManager.AUDIOFOCUS_GAIN -> handleGain()

            AudioManager.AUDIOFOCUS_LOSS -> handleLoss(permanent = true)

            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> handleLoss(permanent = false)

            // DUCK 等其余事件保持沉默：不接受降低音量继续播
            else -> AppLog.d(TAG, "忽略焦点事件: $focusChange")
        }
    }

    /** 收到 GAIN 置 [isHeld]，仅 [pendingResumeOnGain] 为真时回调续播；用户暂停由服务侧决定。 */
    private fun handleGain() {
        isHeld = true
        if (pendingResumeOnGain) {
            pendingResumeOnGain = false
            listener.onFocusGainResume()
        }
    }

    /** @param permanent `AUDIOFOCUS_LOSS` 为 true；`LOSS_TRANSIENT*` 为 false。 */
    private fun handleLoss(permanent: Boolean) {
        // 焦点被拿走即不许出声，直到重新 GRANTED。
        isHeld = false
        when (policy) {
            Policy.INTERRUPTIVE -> {
                // 事件驱动：暂停并保留焦点，等系统 GAIN，不排定时器。
                handler.removeCallbacks(resumeRunnable)
                if (permanent) {
                    listener.onFocusLossPermanent()
                } else {
                    listener.onFocusLossPause()
                }
            }

            Policy.FULL -> {
                // 暂停后 300ms 重抢一次（含永久丢失，见 [Policy.FULL]）。
                listener.onFocusLossPause()
                handler.removeCallbacks(resumeRunnable)
                handler.postDelayed(resumeRunnable, RETRY_DELAY_MS)
            }
        }
    }

    private companion object {
        const val TAG = "FocusController"

        /** 重抢焦点的延迟：给系统音频路由切换留时间。 */
        const val RETRY_DELAY_MS = 300L
    }
}
