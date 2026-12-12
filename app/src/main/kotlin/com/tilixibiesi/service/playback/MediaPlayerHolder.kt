package com.tilixibiesi.service.playback

import android.app.Service
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.PowerManager

import com.tilixibiesi.util.AppLog

/**
 * 唯一的 [MediaPlayer] 持有者与状态门卫。
 *
 * ### 为什么要有这一层
 * 原来 `MusicPlayerService` 直接把 `MediaPlayer` 裸放在字段里到处调：进度定时器每秒读
 * `duration` / `currentPosition`，通知栏和媒体会话刷新读 `isPlaying`，而切歌时又恰好是
 * 先 `reset()` 再 `setDataSource()` + `prepareAsync()`。`reset()` 把播放器打回 Idle 态，
 * 接下来到 prepare 完成之间的这段窗口里，任何一次 `duration` / `currentPosition` 都会抛
 * `IllegalStateException`，直接把服务进程带走——表现就是"切歌瞬间闪退"。
 *
 * 崩溃点和调用点之间隔着一整个播放状态机，散落在二十多个调用点上逐个补判断既容易漏，
 * 也没法验证，所以把"什么时候允许碰 [MediaPlayer]"收拢到这一个类：
 *
 * * 对外只给两个状态位 [isPrepared] / [isCreated] 和一组安全访问器；
 * * 访问器在"未就绪"时直接返回默认值，**根本不进入** [MediaPlayer]；
 * * 所有对 [MediaPlayer] 的调用都跑在 `runCatching` 里——即使守卫判断与真实状态之间
 *   还有窗口期（prepare 失败、音频路由被系统抢占、设备被拔），最坏也只是留一行日志，
 *   由调用方看返回值决定重试还是换歌。
 *
 * ### 线程约定
 * 沿用原来的用法：[MediaPlayer] 在创建它的线程（服务主线程）上派发回调，因此所有
 * 写操作（[ensureCreated] / [recreate] / [release] / [reset] / [prepare] / [start] /
 * [pause] / [seekTo] / [setLooping] / [refreshAudioAttributes]）**必须在主线程调用**，
 * 本类不加锁。读侧（[positionMs] / [durationMs] / [playing]）允许从媒体会话回调线程
 * 读，[isPrepared] 用 `@Volatile` 保证可见性——读到旧值最多表现为一帧 0 时长，不会崩。
 *
 * @param context 只用于 `setWakeMode` 和带 header 的 `setDataSource`（B 站音频要
 *   Referer / UA），本类不缓存它的任何额外引用；服务销毁时必须调用 [release]。
 * @param audioAttributes 惰性取值而不是构造时取值：音频焦点模式在设置页随时可改，
 *   需要生效的时机只有两个——创建播放器时、以及设置变更后调用 [refreshAudioAttributes]。
 * @param listener 播放事件回调。**故意不把 [MediaPlayer] 交给调用方**，否则调用点又会
 *   长出裸调用的分支，守卫就白做了。
 */
class MediaPlayerHolder(
    private val context: Service,
    private val audioAttributes: () -> AudioAttributes,
    private val listener: Listener
) {

    /**
     * 播放器事件回调。
     *
     * 这些回调只会在主线程收到，且只会收到**当前**播放器的回调：内部用
     * `it === player` 做身份比对，[release] / [recreate] 之后迟到的旧回调一律丢弃。
     */
    interface Listener {

        /** 数据源准备完成，可以 [start] / [seekTo] 了。 */
        fun onPrepared()

        /** 自然播放结束（循环模式下不会回调）。 */
        fun onCompletion()

        /**
         * 播放器报错。
         *
         * @return `true` 表示错误已被处理，系统不再做默认动作（原样透传给
         *   [MediaPlayer.OnErrorListener]）。原项目在"用户没发起过播放"时返回 true
         *   吞掉冷启动的 -38，调用方要保持同样的语义。
         */
        fun onError(what: Int, extra: Int): Boolean
    }

    companion object {
        private const val TAG = "MediaPlayerHolder"

        /**
         * prepare 的超时上限。
         *
         * ### 为什么必须有这道闸
         * `MediaPlayer` 走网络数据源时用的是 AOSP 内部的 `MediaHTTPConnection`，
         * 它的 `connectTimeout` 默认是 **0 = 无限等待**，且没有公开 API 可改。
         * 一旦 CDN 节点不响应（不是立刻 403，而是连上之后长时间不给数据），
         * `prepareAsync()` 既不回调 `onPrepared` 也不回调 `onError`——
         * 用户看到的就是"点了歌，一直没声音也没反应"，而且**没有任何路径能恢复**。
         *
         * 这正是"某些 B 站音乐要等很久"里最坏的那一档：不是重试慢，而是永远等不到。
         *
         * 超时后主动当作一次播放器错误处理，让上层走它已有的
         * "换备选地址 → 重解析 → 换下一首"链路。取 15 秒：正常 B 站音频
         * `prepare` 在 1~2 秒内完成，15 秒足够容忍慢网，又不至于让用户干等。
         */
        private const val PREPARE_TIMEOUT_MS = 15_000L

        /**
         * AOSP `system/core` 的 `UNKNOWN_ERROR`（`INT32_MIN`）。
         *
         * `MediaPlayer.MEDIA_ERROR_SYSTEM` 就是它，但那个常量是 `@hide` 的，编译期不可见，
         * 所以这里写字面值。见真机日志 `onError(what=1, extra=-2147483648)`。
         */
        private const val UNKNOWN_ERROR = Int.MIN_VALUE
    }

    /** 当前播放器实例；null 表示已被释放或尚未创建。 */
    private var player: MediaPlayer? = null

    /** prepare 超时看门狗（见 [PREPARE_TIMEOUT_MS]）。 */
    private val prepareTimeout = Runnable {
        // 三道守卫，缺一都会造成误报：
        // - 已就绪：slow-but-successful，onPrepared 已撤销（这里再挡一次，防竞态）；
        // - 已销毁：服务 onDestroy 之后不该再往上层打错误，否则"幽灵播放"的
        //   最后一道路径又会把停掉的歌重新拉起来；
        // - 没有数据源：说明已经 reset/换实例，这一轮 prepare 已被放弃。
        if (isPrepared || destroyed || !hasDataSource) return@Runnable
        AppLog.d(TAG, "prepare 超时（${PREPARE_TIMEOUT_MS}ms 未就绪），按播放器错误处理")
        // 复用 onError 的处理链路：上层已经有完整的"换备选/重解析/换下一首"逻辑，
        // 不需要在这里再造一套。extra 用 AOSP 的 UNKNOWN_ERROR（Int.MIN_VALUE，
        // 即 system/core 里定义的 `UNKNOWN_ERROR`），与网络上真实的
        // `onError(1, -2147483648)` 完全一致 —— 上层日志里看到的就是同一种失败。
        listener.onError(MediaPlayer.MEDIA_ERROR_UNKNOWN, UNKNOWN_ERROR)
    }

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /**
     * 宿主服务是否已经销毁（[release] 之后为 true，且**不可逆**）。
     *
     * 这是"幽灵播放"的最后一道闸。服务 [android.app.Service.onDestroy] 之后，任何在途
     * 异步任务回到主线程时都还会看到"代际号没变"，若它顺手调 [prepare]，[ensureCreated]
     * 就会无条件 `new MediaPlayer()` ——用户已经停了的歌重新响起来，而且此时通知栏、
     * UI、媒体会话都已释放，**没有任何入口能把它停下来**。
     *
     * 置位点在 [release]（服务销毁时必然调用）；[recreate] 走的是内部
     * [disposePlayer]，**不**置位——错误恢复要能重建播放器。置位后
     * [ensureCreated] 直接返回，[prepare] 自然失败，调用方拿到的就是 false。
     */
    @Volatile
    private var destroyed = false

    /**
     * 当前实例上是否已经设置过数据源（即"不在 Idle 态"）。
     *
     * [MediaPlayer] 没有公开的状态查询接口，而 [refreshAudioAttributes] 必须知道
     * `setAudioAttributes()` 能不能调（该方法**只在 Idle 态合法**）。所以在
     * [prepare] 成功 `setDataSource` 后置 true，在 [reset]（打回 Idle）与
     * [disposePlayer]（换实例/释放）里置 false。
     */
    private var hasDataSource = false

    /**
     * 最近一次 [prepare] 的数据源入参。
     *
     * 非 Idle 态刷新音频属性只能换实例（见 [refreshAudioAttributes]），换完必须用**同一个
     * 地址**重新 prepare，否则"改设置"就变成"停播"。存下来比让调用方回滚 resolver
     * 重新寻址要轻：地址刚用过、通常仍然有效，不必再打一次网络。
     */
    private var lastPath: String? = null
    private var lastHeaders: Map<String, String> = emptyMap()

    /**
     * 数据源是否已经 prepare 完成。
     *
     * 这是所有状态守卫的判断依据，也是最容易被写错的地方：只能在
     * [MediaPlayer.OnPreparedListener] 里置 true，在 [reset] / [release] / [recreate] /
     * [prepare] 开始时置 false。**不要**在 `prepareAsync()` 返回后就置 true——那时播放器
     * 仍是 Preparing 态，读 `duration` 一样会抛。
     *
     * 接口要求的是 `val isPrepared`（外部只读）；这里写成带 private setter 的 `var`，
     * 是为了让本类内部的写入点一眼可数——全文件只有 [ensureCreated] 的 prepared 回调
     * 与四处"失效"点会写它。
     */
    @Volatile
    var isPrepared: Boolean = false
        private set

    /** 是否持有一个播放器实例（不代表可用，可用要看 [isPrepared]）。 */
    val isCreated: Boolean
        get() = player != null

    /**
     * 保证持有一个可用的播放器实例（不保证已 prepare）。
     *
     * 幂等：已经有实例时什么也不做。创建失败（极少数情况下 `MediaPlayer()` 本身或
     * `setWakeMode` 抛异常）只记日志、保持 `player == null`，调用方据此返回失败即可。
     *
     * **已销毁（[destroyed]）时直接返回，不新建实例**：这是"幽灵播放"的关键一环——
     * 服务 onDestroy 之后迟到的解析结果再走 [prepare] 时，这里必须拒绝。
     */
    fun ensureCreated() {
        if (destroyed) {
            AppLog.d(TAG, "服务已销毁，拒绝创建 MediaPlayer")
            return
        }
        if (player != null) return

        val mp = runCatching { MediaPlayer() }.getOrElse {
            AppLog.d(TAG, "分配 MediaPlayer 失败: ${it.message}")
            return
        }

        // 创建时的配置照抄原 initMediaPlayer()，顺序也保持一致：
        // setWakeMode 只在 Idle 态可调，所以必须在任何 setDataSource 之前完成。
        val configured = runCatching {
            mp.setAudioAttributes(audioAttributes())
            mp.setOnPreparedListener { p ->
                // 身份比对是必须的：recreate() 之后旧实例上可能还有迟到的回调，
                // 它们会把 isPrepared 置 true 并让上层对着一个已释放的播放器开播。
                if (p === player) {
                    // 先撤销超时看门狗再回调：否则 slow-but-successful 的 prepare
                    // 会被自己上一轮排的看门狗误判成错误。
                    mainHandler.removeCallbacks(prepareTimeout)
                    isPrepared = true
                    listener.onPrepared()
                }
            }
            mp.setOnCompletionListener { p ->
                if (p === player) listener.onCompletion()
            }
            mp.setOnErrorListener { p, what, extra ->
                // 旧实例的错误直接消费掉，别让系统再对死实例做默认处理
                mainHandler.removeCallbacks(prepareTimeout)
                if (p === player) listener.onError(what, extra) else true
            }
            mp.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            mp.isLooping = false
        }

        if (configured.isFailure) {
            AppLog.d(TAG, "配置 MediaPlayer 失败: ${configured.exceptionOrNull()?.message}")
            // 半配置的实例已占着原生音频资源，且状态未知，必须还回去
            runCatching { mp.release() }
                .onFailure { AppLog.d(TAG, "丢弃半配置播放器时 release 失败: ${it.message}") }
            return
        }

        player = mp
    }

    /**
     * 丢弃当前播放器并换一个新的。
     *
     * 与原 `onError` 里的处理同构（`release()` + `initMediaPlayer()`）：`MediaPlayer` 一旦
     * 进入 Error 态就不再接受 `setDataSource`，只能重建。[isPrepared] 由 [disposePlayer]
     * 置 false，所以重建后调用方必须重新 [prepare]。
     *
     * 这里**不置** [destroyed]：错误恢复本来就要求重建播放器，那是合法路径。
     */
    fun recreate() {
        disposePlayer()
        ensureCreated()
    }

    /**
     * 释放播放器并**永久禁用本持有者**（服务销毁时调用）。
     *
     * 置 [destroyed] 之后 [ensureCreated] 一律拒绝创建、[prepare] 一律返回 false，
     * 于是 onDestroy 之后迟到的异步回调再也无法把播放重新拉起来。
     */
    fun release() {
        destroyed = true
        disposePlayer()
    }

    /**
     * 丢掉当前实例，但保留"可以再创建"的能力（[recreate] 用）。
     *
     * 先清引用再 `release()`：release 期间若还有原生线程在派发回调，回调里的
     * `it === player` 会立刻为 false，绝不会再打到 [listener]。
     *
     * `hasDataSource` 必须一起清：新实例处于 Idle 态，只有它才允许 `setAudioAttributes`。
     */
    private fun disposePlayer() {
        mainHandler.removeCallbacks(prepareTimeout)
        isPrepared = false
        hasDataSource = false
        val mp = player ?: return
        player = null
        runCatching { mp.release() }
            .onFailure { AppLog.d(TAG, "释放 MediaPlayer 失败: ${it.message}") }
    }

    /**
     * 把播放器打回 Idle 态，保留实例（下次 [prepare] 直接复用）。
     *
     * reset 不会清掉监听器，所以重建配置没必要；但**不 reset 就 setDataSource 会抛**
     * `IllegalStateException`，所以 [prepare] 里必调一次。
     *
     * `hasDataSource` 必须一起清：回到 Idle 之后 `setAudioAttributes` 才重新合法
     * （见 [refreshAudioAttributes]）。
     */
    fun reset() {
        mainHandler.removeCallbacks(prepareTimeout)
        isPrepared = false
        hasDataSource = false
        val mp = player ?: return
        runCatching { mp.reset() }
            .onFailure { AppLog.d(TAG, "重置 MediaPlayer 失败: ${it.message}") }
    }

    /**
     * 设置数据源并异步准备，返回是否成功发起。
     *
     * 这里**不**做任何播放决策：失败只记日志并返回 false，重试当前曲、换下一首、还是
     * 弹提示，全部交给调用方——原来在 catch 里直接 `playNext()`，结果"下一首也失败"时
     * 会形成递归换歌。
     *
     * 已销毁时直接返回 false（见 [destroyed]）：这是"幽灵播放"的最后一道闸，服务
     * `onDestroy` 之后迟到的解析结果不可能再通过这里把声音放出来。
     *
     * @param path 本地文件路径或 http(s) 地址。
     * @param headers 网络地址的附加请求头（B 站音频需要 Referer / User-Agent）；
     *   本地文件、或地址不是 http(s) 时忽略。
     */
    fun prepare(path: String, headers: Map<String, String>): Boolean {
        if (destroyed) {
            AppLog.d(TAG, "服务已销毁，拒绝准备播放器($path)")
            return false
        }
        ensureCreated()
        val mp = player ?: run {
            AppLog.d(TAG, "准备播放器失败($path): 播放器不可用")
            return false
        }

        // reset() 内部也会置 false，这里显式再写一次，避免以后有人改动 reset 的实现
        // 时丢掉"prepare 开始即未就绪"这条不变式。
        isPrepared = false
        reset()

        // 记下数据源：非 Idle 态刷新音频属性只能换实例，换完要用同一个地址重新
        // prepare（见 [reprepareLast]），否则"改设置"就变成"停播"。
        lastPath = path
        lastHeaders = headers

        return runCatching {
            if (path.startsWith("http") && headers.isNotEmpty()) {
                mp.setDataSource(context, Uri.parse(path), headers)
            } else {
                mp.setDataSource(path)
            }
            // setDataSource 成功即离开 Idle 态：此后 setAudioAttributes 不再合法。
            hasDataSource = true
            mp.prepareAsync()
            // 网络数据源可能既不 onPrepared 也不 onError（MediaHTTPConnection
            // 默认无限等待），必须自己看门。onPrepared 会撤销它。
            mainHandler.removeCallbacks(prepareTimeout)
            mainHandler.postDelayed(prepareTimeout, PREPARE_TIMEOUT_MS)
        }.onFailure {
            AppLog.d(TAG, "准备播放器失败($path): ${it.message}")
        }.isSuccess
    }

    /**
     * 用最近一次 [prepare] 的地址重新准备（换实例之后使用）。
     *
     * @return false 表示没有可复用的地址，或重新准备失败——调用方应放弃这次续播。
     */
    fun reprepareLast(): Boolean {
        val path = lastPath ?: return false
        return prepare(path, lastHeaders)
    }

    /**
     * 设置单曲循环。
     *
     * Idle 态下也能调，所以 [prepare] 前后都安全——原实现在 `setDataSource` 之后、
     * `prepareAsync()` 之前设置，正是靠这个特性。
     */
    fun setLooping(loop: Boolean) {
        val mp = player ?: return
        runCatching { mp.isLooping = loop }
            .onFailure { AppLog.d(TAG, "设置循环模式失败: ${it.message}") }
    }

    /**
     * 音频属性刷新结果。
     *
     * 调用方必须按结果分流：只有 [RECREATED] 需要重新 prepare，见 [refreshAudioAttributes]。
     */
    enum class AudioAttributesResult {
        /** 没有可用播放器（服务正在销毁），什么都没做。 */
        UNAVAILABLE,

        /** 播放器在 Idle 态，已直接 apply，**不需要**重新 prepare。 */
        APPLIED,

        /** 播放器非 Idle 态，已换实例；调用方必须用 [reprepareLast] 续上数据源。 */
        RECREATED
    }

    /**
     * 用最新的音频属性刷新现存播放器，返回刷新方式。
     *
     * ### 为什么不能只是 `setAudioAttributes()`
     * 对应原来的 `updateMediaPlayerUsage()`：用户在设置页切换"通话音量优化"后要让之后
     * 的路由生效。但 `MediaPlayer.setAudioAttributes()` **只在 Idle 态可调用**，播放中
     * 调用会抛 `IllegalStateException`——旧实现用 `runCatching` 吞掉，于是设置项"看起来
     * 保存成功了、实际一点没生效"，且没有任何反馈。
     *
     * 现在的策略按状态分流：
     * * **Idle 态**（[hasDataSource] == false）：直接 apply，最轻，[APPLIED]；
     * * **非 Idle 态**（已 setDataSource / 播放中）：换实例——[recreate] 出来的新实例
     *   在 [ensureCreated] 里就用最新的 `audioAttributes()` 配置好了，[RECREATED]。
     *
     * **换实例必然打断播放**，所以本方法不自己续播：调用方负责先记下当前位置与是否在播，
     * 再在收到 [RECREATED] 后调用 [reprepareLast]，让 `onPrepared` 按
     * `PlaybackSession.pendingResumePosition` 回到原位置。
     */
    fun refreshAudioAttributes(): AudioAttributesResult {
        if (destroyed) return AudioAttributesResult.UNAVAILABLE
        val mp = player ?: return AudioAttributesResult.UNAVAILABLE

        if (!hasDataSource) {
            // Idle 态：直接 apply，不打断任何东西。
            val ok = runCatching { mp.setAudioAttributes(audioAttributes()) }
                .onFailure { AppLog.d(TAG, "刷新 AudioAttributes 失败: ${it.message}") }
                .isSuccess
            return if (ok) AudioAttributesResult.APPLIED else AudioAttributesResult.UNAVAILABLE
        }

        // 非 Idle 态：setAudioAttributes 会抛 IllegalStateException，只能换实例。
        recreate()
        if (player == null) {
            AppLog.d(TAG, "刷新 AudioAttributes 失败: 重建播放器失败")
            return AudioAttributesResult.UNAVAILABLE
        }
        AppLog.d(TAG, "播放器非 Idle 态，已重建以应用新的 AudioAttributes")
        return AudioAttributesResult.RECREATED
    }

    /** 开始/继续播放。未就绪时直接返回 false，不做任何调用。 */
    fun start(): Boolean {
        if (!isPrepared) return false
        val mp = player ?: return false
        return runCatching { mp.start() }
            .onFailure { AppLog.d(TAG, "开始播放失败: ${it.message}") }
            .isSuccess
    }

    /** 暂停。未就绪时直接返回 false，不做任何调用。 */
    fun pause(): Boolean {
        if (!isPrepared) return false
        val mp = player ?: return false
        return runCatching { mp.pause() }
            .onFailure { AppLog.d(TAG, "暂停失败: ${it.message}") }
            .isSuccess
    }

    /** 跳转。未就绪时直接返回 false，不做任何调用。 */
    fun seekTo(ms: Int): Boolean {
        if (!isPrepared) return false
        val mp = player ?: return false
        return runCatching { mp.seekTo(ms) }
            .onFailure { AppLog.d(TAG, "seekTo($ms) 失败: ${it.message}") }
            .isSuccess
    }

    /**
     * 当前播放位置（毫秒），未就绪时返回 0。
     *
     * **这是本次修复的核心**：守卫在读取之前，`!isPrepared` 时连 `player` 都不碰，
     * 于是切歌窗口期里每秒一次的进度刷新读到的只是 0，而不是一次崩溃。
     */
    fun positionMs(): Long {
        if (!isPrepared) return 0L
        val mp = player ?: return 0L
        return runCatching { mp.currentPosition.toLong() }
            .onFailure { AppLog.d(TAG, "读取播放位置失败: ${it.message}") }
            .getOrDefault(0L)
    }

    /** 总时长（毫秒），未就绪时返回 0。到达 Prepared 之前 `duration` 是非法调用。 */
    fun durationMs(): Long {
        if (!isPrepared) return 0L
        val mp = player ?: return 0L
        return runCatching { mp.duration.toLong() }
            .onFailure { AppLog.d(TAG, "读取总时长失败: ${it.message}") }
            .getOrDefault(0L)
    }

    /** 是否正在播放，未就绪时返回 false。 */
    fun playing(): Boolean {
        if (!isPrepared) return false
        val mp = player ?: return false
        return runCatching { mp.isPlaying }
            .onFailure { AppLog.d(TAG, "读取播放状态失败: ${it.message}") }
            .getOrDefault(false)
    }
}
