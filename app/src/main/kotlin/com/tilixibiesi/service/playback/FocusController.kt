package com.tilixibiesi.service.playback

import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AudioFocusController

import android.content.Context
import android.media.AudioManager
import android.os.Handler

/**
 * 播放流程里的音频焦点门面。
 *
 * 它把「低层申请/放弃」交给 [AudioFocusController]，把「拿到/丢掉焦点后播放器该做什么」
 * 抽象成 [Listener] 三个回调，服务只负责真正调用 `start()/pause()`。
 *
 * 之所以要单独抽一层，是因为不同设置项对应的焦点语义差别很大：
 * - 「独占 / 完全」模式：被通话打断后立刻暂停，并在 300ms 后主动重抢一次焦点（历史行为）。
 * - 「打断」模式：完全事件驱动——被打断就暂停并**保留**焦点，等系统回 `GAIN` 再续播。
 *
 * 后者的意义是：导航播报、短提示音这类瞬态打断只有几百毫秒，旧实现里每来一次
 * `LOSS_TRANSIENT` 就排一个 300ms 的「重抢焦点 + 起播」，密集播报时会叠成一串
 * 定时器互相抢焦点（"焦点风暴"），既耗电又会出现播/停抖动。
 *
 * 所有回调都跑在主线程：[AudioFocusController] 内部用创建时传入的 `Handler` 派发。
 */
class FocusController(
    private val context: Context,
    private val handler: Handler,
    private val listener: Listener
) : AudioManager.OnAudioFocusChangeListener {

    /**
     * 播放器对焦点事件的响应契约。
     *
     * 三个回调只表达「意图」，真正动 `MediaPlayer` 与状态广播由调用方做——
     * 因为 `isUserPaused`、当前曲目、进度、通知这些状态只有服务自己知道。
     */
    interface Listener {
        /** 焦点恢复/延迟授予成功，应续播。调用方负责真正的 start()。 */
        fun onFocusGainResume()

        /** 焦点被短暂打断（通话/导航），应暂停但**保留**焦点。 */
        fun onFocusLossPause()

        /** 焦点被永久拿走，应暂停并放弃焦点。 */
        fun onFocusLossPermanent()
    }

    /** 丢失焦点后的处置策略，由设置项「音频焦点模式」决定。 */
    private enum class Policy {
        /** 打断即停、等系统回调：不排队任何重试定时器。 */
        INTERRUPTIVE,

        /** 历史行为：暂停后 300ms 主动重抢一次焦点。 */
        FULL
    }

    private var audioFocus: AudioFocusController? = null
    private var policy: Policy = Policy.FULL

    /**
     * 是否处在「系统延迟授予焦点、之后会自动续播」的状态。
     *
     * `DELAYED` 时置 true，[handleGain] 消费它并回调
     * [Listener.onFocusGainResume]；`GRANTED` / `FAILED` / [abandon] 都置 false。
     *
     * 服务侧需要**读**它来做判决：`onPrepared` 发现没焦点时可以据此区分两种情形——
     * true 表示"系统稍后会授予，安静地停在暂停态等回调就行"；false 表示"这次干脆没
     * 拿到，不会有人来叫我们续播"，状态要如实落成用户可见的暂停。
     *
     * 写入口只在本类内部（`private set`），状态归属仍然单一。
     */
    var pendingResumeOnGain: Boolean = false
        private set

    /**
     * 此刻是否**确认**持有播放所需的音频焦点。
     *
     * 与 [pendingResumeOnGain] 的分工（两者不能互相替代）：
     * - [pendingResumeOnGain] 回答的是「系统之后回 GAIN 时，要不要自动续播」——它是
     *   一个**重试信号**，只在 `DELAYED` 时置位；
     * - 本属性回答的是「**此刻**能不能真的出声」——它是**判决依据**，供那些
     *   "申请焦点的结果早就返回了、现在才真正要出声"的时机查询，典型就是
     *   `prepare` 是异步的：`onPrepared` 到达时可能已经过了几秒，这期间焦点可能
     *   从未授予（通话中）或被系统拿走。
     *
     * 置 true 的时机只有两个：`requestForPlayback()` 拿到 `GRANTED`、或收到
     * `AUDIOFOCUS_GAIN` 回调（延迟授予后系统兑现）。`abandon()` 与任何 LOSS 都置 false，
     * 宁可少出声也不要在没焦点时硬播。
     */
    @Volatile
    var isHeld: Boolean = false
        private set

    /**
     * [Policy.FULL] 下唯一的「重抢焦点」重试。
     *
     * 它是**单个字段**而不是每次 LOSS 现 new 一个：旧实现每收到一次 LOSS 就
     * `postDelayed` 一个 lambda，几个连续的焦点事件就会留下多个待执行的重试，
     * 到点后一起 `request()` 并各自 `start()`，正是要修掉的那处抖动。
     */
    private val resumeRunnable = object : Runnable {
        override fun run() {
            val focus = audioFocus ?: return
            // 只有真的重新拿到焦点才续播；仍被占用就保持暂停，
            // 把续播的决定权交回给系统的下一次 GAIN 回调。
            if (focus.request() == AudioFocusController.Result.GRANTED) {
                isHeld = true
                listener.onFocusGainResume()
            } else {
                isHeld = false
            }
        }
    }

    /**
     * 创建低层焦点请求并确定策略。
     *
     * 可重复调用：设置变更时会再调一次，所以内部先 [abandon] 掉旧请求，
     * 避免同一个进程里堆着多个 `AudioFocusRequest`。
     */
    fun init() {
        abandon()
        policy = if (SpUtils.getAudioFocusMode(context) == SpUtils.AUDIO_FOCUS_TRANSIENT) {
            Policy.INTERRUPTIVE
        } else {
            // 其余两种（独占 / 完全，后者为默认值）沿用原有行为
            Policy.FULL
        }
        val focus = AudioFocusController(context, this, handler)
        focus.init()
        audioFocus = focus
    }

    /**
     * 起播前申请焦点。
     *
     * [AudioFocusController.Result.DELAYED] 表示通话/导航占着焦点、系统稍后会授予；
     * 这里记下「待续播」，否则之后收到 `GAIN` 也没人知道该不该起播。
     */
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

    /** 放弃焦点：停播、切歌、销毁时调用。同时清掉待续播标记与已排队的重试。 */
    fun abandon() {
        handler.removeCallbacks(resumeRunnable)
        pendingResumeOnGain = false
        // 主动放弃之后就不再有"可以出声"的授权了：直到下一次拿到 GRANTED 为止，
        // 任何"要出声"的判断都应当被拒绝。
        isHeld = false
        audioFocus?.abandon()
    }

    /**
     * 永久丢失焦点时，调用方要不要顺手 abandon 掉请求。
     *
     * 两种策略的语义不同，这个判断只能由控制器持有：
     * - 打断模式：永久丢失即"别人要长期播"，放弃焦点、等用户手动恢复；
     * - 完全/独占模式：保留请求对象，让既有的 300ms 重抢逻辑还能用；
     *   此时 abandon 掉会让下次 `request()` 变成一次全新的申请，行为等同于重来，
     *   与原实现不符。
     */
    fun shouldAbandonOnPermanentLoss(): Boolean = policy == Policy.INTERRUPTIVE

    /**
     * 服务销毁时调用：在 [abandon] 基础上丢掉低层对象。
     *
     * 丢掉引用是为了让旧的 `AudioFocusRequest` 与监听器能被回收；
     * 之后再 [init] 会重新建一个。
     */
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

            // 其余取值（如 DUCK / 未来的新增事件）保持沉默：本应用不接受"降低音量继续播"
            else -> AppLog.d(TAG, "忽略焦点事件: $focusChange")
        }
    }

    /**
     * 焦点回到手上。
     *
     * 只在「之前被延迟授予」时才续播。旧实现末尾还有一段
     * `mediaPlayer?.isPlaying == false && !isUserPaused` 的无条件续播，
     * 那段现在由 [Listener.onFocusGainResume] 承担——`isUserPaused` 只有服务知道，
     * 这里无权替他决定用户是不是手动暂停的。
     */
    private fun handleGain() {
        // 系统回 GAIN 就意味着焦点现在确实在我们手上（含 DELAYED 之后的兑现）。
        isHeld = true
        if (pendingResumeOnGain) {
            pendingResumeOnGain = false
            listener.onFocusGainResume()
        }
    }

    /**
     * 焦点被打断。
     *
     * @param permanent `AUDIOFOCUS_LOSS`（别的播放器要长期占用）为 true；
     *   `LOSS_TRANSIENT*`（通话、导航播报）为 false。
     */
    private fun handleLoss(permanent: Boolean) {
        // 焦点被拿走（含瞬态）：在重新拿到 GRANTED 之前都不许出声。
        isHeld = false
        when (policy) {
            Policy.INTERRUPTIVE -> {
                // 事件驱动：暂停就好，焦点留着，等系统回 GAIN 再续播。
                // 不排定时器、不主动重抢——瞬态打断本来就会自己结束。
                handler.removeCallbacks(resumeRunnable)
                if (permanent) {
                    listener.onFocusLossPermanent()
                } else {
                    listener.onFocusLossPause()
                }
            }

            Policy.FULL -> {
                // 保持项目原有行为：先暂停，再 300ms 后重抢一次焦点。
                // 永久丢失也走这条路（历史如此，改动会影响既有用户的播放体验）。
                listener.onFocusLossPause()
                handler.removeCallbacks(resumeRunnable)
                handler.postDelayed(resumeRunnable, RETRY_DELAY_MS)
            }
        }
    }

    private companion object {
        const val TAG = "FocusController"

        /** 重抢焦点的延迟：给系统的音频路由切换留一点时间。 */
        const val RETRY_DELAY_MS = 300L
    }
}
