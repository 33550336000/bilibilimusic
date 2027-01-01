package com.tilixibiesi.service.playback

import android.app.Service
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.PowerManager

import com.tilixibiesi.util.AppLog

/**
 * 唯一的 [MediaPlayer] 持有者与状态门卫：经 [isPrepared] 与安全访问器隔离裸播放器，
 * 未就绪返回默认值，调用包在 `runCatching` 内，失败由调用方决定重试或换歌。
 *
 * 线程约定：写操作（[ensureCreated] / [recreate] / [release] / [reset] / [prepare] /
 * [start] / [pause] / [seekTo] / [setLooping] / [refreshAudioAttributes]）必须在主线程，本类不加锁；
 * 读侧允许媒体会话回调线程读；[isPrepared] 为 `@Volatile`。
 *
 * @param context 仅用于 `setWakeMode` 与带 header 的 `setDataSource`；销毁时须调 [release]。
 * @param audioAttributes 惰性取值，创建播放器与 [refreshAudioAttributes] 时使用。
 * @param listener 播放事件回调；不向调用方暴露 [MediaPlayer]。
 */
class MediaPlayerHolder(
    private val context: Service,
    private val audioAttributes: () -> AudioAttributes,
    private val listener: Listener
) {

    /** 播放器事件回调：主线程派发且经 `it === player` 身份比对，[release] / [recreate] 后旧实例回调一律丢弃。 */
    interface Listener {

        /** 数据源准备完成，可 [start] / [seekTo]。 */
        fun onPrepared()

        /** 自然播放结束（循环模式下不回调）。 */
        fun onCompletion()

        /**
         * 播放器报错。
         * @return `true` 表示错误已处理、系统不做默认动作；用户未发起过播放时返回 true 吞掉冷启动 -38。
         */
        fun onError(what: Int, extra: Int): Boolean
    }

    companion object {
        private const val TAG = "MediaPlayerHolder"

        /**
         * prepare 超时上限：网络数据源的 `MediaHTTPConnection` 默认无限等待，
         * 既不回调 onPrepared 也不回调 onError 时按播放器错误交给 [Listener.onError] 处理。
         */
        private const val PREPARE_TIMEOUT_MS = 15_000L

        /** AOSP `system/core` 的 `UNKNOWN_ERROR`（`@hide`，编译期不可见故写字面值）。 */
        private const val UNKNOWN_ERROR = Int.MIN_VALUE
    }

    /** 当前播放器实例；null 表示未创建或已释放。 */
    private var player: MediaPlayer? = null

    /** prepare 超时看门狗（见 [PREPARE_TIMEOUT_MS]）。 */
    private val prepareTimeout = Runnable {
        // 已就绪 / 已销毁（见 [destroyed]）/ 无数据源时都不报超时。
        if (isPrepared || destroyed || !hasDataSource) return@Runnable
        AppLog.d(TAG, "prepare 超时（${PREPARE_TIMEOUT_MS}ms 未就绪），按播放器错误处理")
        // 交给上层已有的 onError 链路处理；extra 用 UNKNOWN_ERROR 与网络错误一致。
        listener.onError(MediaPlayer.MEDIA_ERROR_UNKNOWN, UNKNOWN_ERROR)
    }

    private val mainHandler by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /**
     * 宿主服务是否已销毁（[release] 置位且不可逆）：置位后 [ensureCreated] 拒绝新建、[prepare] 返回 false，
     * 阻止 onDestroy 后迟到的异步回调起播；[recreate] 不置位。
     */
    @Volatile
    private var destroyed = false

    /**
     * 当前实例是否已设置数据源（非 Idle 态）：供 [refreshAudioAttributes] 判断 `setAudioAttributes` 是否合法；
     * [prepare] 成功置 true，[reset] / [disposePlayer] 置 false。
     */
    private var hasDataSource = false

    /** 最近一次 [prepare] 的数据源入参，供 [reprepareLast] 换实例后用同地址恢复播放。 */
    private var lastPath: String? = null
    private var lastHeaders: Map<String, String> = emptyMap()

    /**
     * 是否已 prepare 完成，安全访问器的守卫依据：只在 OnPreparedListener 置 true，
     * [reset] / [release] / [recreate] / [prepare] 开始时置 false；不可在 `prepareAsync()` 返回后置 true。
     */
    @Volatile
    var isPrepared: Boolean = false
        private set

    /**
     * 保证持有可用实例（不保证已 prepare），幂等；[destroyed] 时拒绝新建，失败保持 `player == null`。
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

        // setWakeMode 只在 Idle 态可调，必须先于任何 setDataSource。
        val configured = runCatching {
            mp.setAudioAttributes(audioAttributes())
            mp.setOnPreparedListener { p ->
                // 身份比对：丢弃 recreate 后旧实例上迟到的回调。
                if (p === player) {
                    // 先撤销超时看门狗，避免慢但成功的 prepare 被误判为超时。
                    mainHandler.removeCallbacks(prepareTimeout)
                    isPrepared = true
                    listener.onPrepared()
                }
            }
            mp.setOnCompletionListener { p ->
                if (p === player) listener.onCompletion()
            }
            mp.setOnErrorListener { p, what, extra ->
                // 旧实例的错误直接消费，不做系统默认处理
                mainHandler.removeCallbacks(prepareTimeout)
                if (p === player) listener.onError(what, extra) else true
            }
            mp.setWakeMode(context, PowerManager.PARTIAL_WAKE_LOCK)
            mp.isLooping = false
        }

        if (configured.isFailure) {
            AppLog.d(TAG, "配置 MediaPlayer 失败: ${configured.exceptionOrNull()?.message}")
            // 半配置实例已占原生资源，必须释放
            runCatching { mp.release() }
                .onFailure { AppLog.d(TAG, "丢弃半配置播放器时 release 失败: ${it.message}") }
            return
        }

        player = mp
    }

    /**
     * 丢弃当前播放器并重建（Error 态不接受 `setDataSource`）；[isPrepared] 由 [disposePlayer] 置 false，
     * 调用方须重新 [prepare]，不置 [destroyed]。
     */
    fun recreate() {
        disposePlayer()
        ensureCreated()
    }

    /** 释放播放器并永久禁用本持有者（服务销毁时调用），置 [destroyed] 后拒绝一切重建与准备。 */
    fun release() {
        destroyed = true
        disposePlayer()
    }

    /**
     * 丢掉当前实例但保留再创建能力（[recreate] 用）：先清引用再 `release()` 使在途回调失效，
     * 同时清 [hasDataSource] 使新实例处于 Idle 态。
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
     * 打回 Idle 态并保留实例（供下次 [prepare] 复用）：[prepare] 前必调，否则 `setDataSource` 抛异常；
     * 同时清 [hasDataSource]。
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
     * 设置数据源并异步准备，返回是否发起成功；不做播放决策，失败由调用方处理，[destroyed] 时返回 false。
     * @param path 本地文件路径或 http(s) 地址。
     * @param headers 网络地址附加请求头（B 站需 Referer / User-Agent）；非 http(s) 时忽略。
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

        // prepare 开始即未就绪，不依赖 reset 的内部实现。
        isPrepared = false
        reset()

        // 记下数据源供 [reprepareLast] 在换实例后复用。
        lastPath = path
        lastHeaders = headers

        return runCatching {
            if (path.startsWith("http") && headers.isNotEmpty()) {
                mp.setDataSource(context, Uri.parse(path), headers)
            } else {
                mp.setDataSource(path)
            }
            // setDataSource 成功即离开 Idle 态，此后 setAudioAttributes 不再合法。
            hasDataSource = true
            mp.prepareAsync()
            // 网络数据源可能既不回调，需看门狗；onPrepared 会撤销它。
            mainHandler.removeCallbacks(prepareTimeout)
            mainHandler.postDelayed(prepareTimeout, PREPARE_TIMEOUT_MS)
        }.onFailure {
            AppLog.d(TAG, "准备播放器失败($path): ${it.message}")
        }.isSuccess
    }

    /** 用最近一次 [prepare] 的地址重新准备；false 表示无地址可复用或准备失败，调用方应放弃续播。 */
    fun reprepareLast(): Boolean {
        val path = lastPath ?: return false
        return prepare(path, lastHeaders)
    }

    /** 设置单曲循环；Idle 态也可调，[prepare] 前后均安全。 */
    fun setLooping(loop: Boolean) {
        val mp = player ?: return
        runCatching { mp.isLooping = loop }
            .onFailure { AppLog.d(TAG, "设置循环模式失败: ${it.message}") }
    }

    /** 音频属性刷新结果；只有 [RECREATED] 需要调用方重新 prepare，见 [refreshAudioAttributes]。 */
    enum class AudioAttributesResult {
        /** 没有可用播放器（服务正在销毁）。 */
        UNAVAILABLE,

        /** Idle 态已直接 apply，无需重新 prepare。 */
        APPLIED,

        /** 非 Idle 态已换实例，须用 [reprepareLast] 续上数据源。 */
        RECREATED
    }

    /**
     * 用最新音频属性刷新现存播放器：`setAudioAttributes()` 只在 Idle 态合法，
     * Idle（[hasDataSource] == false）返回 [APPLIED]，否则 [recreate] 返回 [RECREATED]。
     * 换实例打断播放，调用方须先记位置与是否在播，收到 [RECREATED] 后调 [reprepareLast] 恢复。
     */
    fun refreshAudioAttributes(): AudioAttributesResult {
        if (destroyed) return AudioAttributesResult.UNAVAILABLE
        val mp = player ?: return AudioAttributesResult.UNAVAILABLE

        if (!hasDataSource) {
            // Idle 态直接 apply，不打断播放。
            val ok = runCatching { mp.setAudioAttributes(audioAttributes()) }
                .onFailure { AppLog.d(TAG, "刷新 AudioAttributes 失败: ${it.message}") }
                .isSuccess
            return if (ok) AudioAttributesResult.APPLIED else AudioAttributesResult.UNAVAILABLE
        }

        // 非 Idle 态 setAudioAttributes 会抛 IllegalStateException，只能换实例。
        recreate()
        if (player == null) {
            AppLog.d(TAG, "刷新 AudioAttributes 失败: 重建播放器失败")
            return AudioAttributesResult.UNAVAILABLE
        }
        AppLog.d(TAG, "播放器非 Idle 态，已重建以应用新的 AudioAttributes")
        return AudioAttributesResult.RECREATED
    }

    /** 开始/继续播放；未就绪返回 false，不碰 [MediaPlayer]。 */
    fun start(): Boolean {
        if (!isPrepared) return false
        val mp = player ?: return false
        return runCatching { mp.start() }
            .onFailure { AppLog.d(TAG, "开始播放失败: ${it.message}") }
            .isSuccess
    }

    /** 暂停；未就绪返回 false。 */
    fun pause(): Boolean {
        if (!isPrepared) return false
        val mp = player ?: return false
        return runCatching { mp.pause() }
            .onFailure { AppLog.d(TAG, "暂停失败: ${it.message}") }
            .isSuccess
    }

    /** 跳转；未就绪返回 false。 */
    fun seekTo(ms: Int): Boolean {
        if (!isPrepared) return false
        val mp = player ?: return false
        return runCatching { mp.seekTo(ms) }
            .onFailure { AppLog.d(TAG, "seekTo($ms) 失败: ${it.message}") }
            .isSuccess
    }

    /** 当前播放位置（毫秒）；未就绪返回 0，不碰 [MediaPlayer]（见类注释）。 */
    fun positionMs(): Long {
        if (!isPrepared) return 0L
        val mp = player ?: return 0L
        return runCatching { mp.currentPosition.toLong() }
            .onFailure { AppLog.d(TAG, "读取播放位置失败: ${it.message}") }
            .getOrDefault(0L)
    }

    /** 总时长（毫秒）；未就绪返回 0，Prepared 之前读 `duration` 非法。 */
    fun durationMs(): Long {
        if (!isPrepared) return 0L
        val mp = player ?: return 0L
        return runCatching { mp.duration.toLong() }
            .onFailure { AppLog.d(TAG, "读取总时长失败: ${it.message}") }
            .getOrDefault(0L)
    }

    /** 是否正在播放；未就绪返回 false。 */
    fun playing(): Boolean {
        if (!isPrepared) return false
        val mp = player ?: return false
        return runCatching { mp.isPlaying }
            .onFailure { AppLog.d(TAG, "读取播放状态失败: ${it.message}") }
            .getOrDefault(false)
    }
}
