package com.tilixibiesi.service.playback

import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean

/**
 * 一次播放会话的全部可变状态；换歌状态统一由 [resetForNewTrack] 写入。
 *
 * 线程约定：除 `@Volatile` 字段外只允许主线程读写；异步回调须回主线程、过 [isCurrent] 后动字段。
 * `@Volatile` 字段供 UI/其它组件读，写入仍只在主线程（见 [generation]）。
 */
class PlaybackSession {

    /**
     * 代际号：每次开始播放新曲目递增，异步回调落地前须过 [isCurrent]（见类注释）。
     */
    var generation: Int = 0
        private set

    /** 开启新一代，返回新代号，传给所有异步回调（见 [generation]）。 */
    fun nextGeneration(): Int {
        generation++
        return generation
    }

    /** 代际门卫：[gen] 为发起请求时的代号；false 表示期间换过歌，须丢弃结果、不写状态不起播。 */
    fun isCurrent(gen: Int): Boolean = gen == generation

    // ---- 播放态 ----

    /**
     * 播放态（唯一真源）：[PLAYING] 出声；[PAUSED_USER] 用户主动暂停（焦点恢复不续播）；
     * [PAUSED_FOCUS] 非用户暂停（焦点打断/未获焦点，恢复可续播）；[IDLE] 停止/出错/重配置。
     * [isPlaying] / [isPaused] / [isUserPaused] 为派生只读属性。
     */
    enum class PlayState { PLAYING, PAUSED_USER, PAUSED_FOCUS, IDLE }

    /** 当前播放态（唯一真源）；`@Volatile` 供 UI/其它组件读（见类注释）。 */
    @Volatile
    var state: PlayState = PlayState.IDLE

    /** 派生：是否正在出声，UI 用它恢复播放按钮状态。 */
    val isPlaying: Boolean
        get() = state == PlayState.PLAYING

    /** 派生：是否处于暂停态（含焦点打断）。 */
    val isPaused: Boolean
        get() = state == PlayState.PAUSED_USER || state == PlayState.PAUSED_FOCUS

    /**
     * 派生：仅 [PlayState.PAUSED_USER] 为真；焦点打断不得记成用户暂停（见 [markUserPauseRequested]）。
     */
    val isUserPaused: Boolean
        get() = state == PlayState.PAUSED_USER

    // ---- 展示状态：UI 直接读，写入仅主线程 ----

    /**
     * 展示名（可能经重命名），给 UI 用；由 [rawName] 现算，播放中改名无需通知。
     */
    val displayName: String?
        get() = rawName?.let { DataFileUtils.getDisplayName(it) }

    /**
     * 原始文件名，曲目身份唯一来源：统计、缓存、去重、磁盘查找必须用它；展示用 [displayName]。
     */
    @Volatile
    var rawName: String? = null

    /**
     * 正在播放的曲目本身，独立于任何列表：队列被替换或刷新时仍可据此取封面与判断有效性。
     * 当前解析上下文见 [currentBean]。
     */
    @Volatile
    var bean: MusicBean? = null
        private set

    // ---- 播放机状态：仅主线程 ----

    /** 用户是否真的发起过播放；启动时恢复进度只置暂停态，此门阻止 onError 兜底误触发自动开播。 */
    var userInitiatedPlayback: Boolean = false

    /** prepare 完成后要恢复到的位置（毫秒）；-1 表示不用恢复。 */
    var pendingResumePosition: Int = -1

    /** prepare 完成后是否需要真的出声（false = 恢复成暂停态）。 */
    var pendingResumePlaying: Boolean = false

    /** prepare 完成前用户拖动的目标位置（毫秒）；[onPrepared][MediaPlayerHolder.Listener.onPrepared] 里补做一次。 */
    var pendingSeekPosition: Int = -1

    var playMode: SpUtils.PlayMode = SpUtils.PlayMode.SINGLE_LOOP

    /**
     * 当前曲目的重试次数；只在 [onTrackPrepared] 与 [resetForNextTrack] 清零。
     * [resetForNewTrack] 也用于同一首重试故不清零；跨曲目兜底见 [failedInStreak]。
     */
    var errorCount: Int = 0

    /**
     * 本轮已放弃的曲目标识（原始 musicName）；全表在内须 stopPlay()，由 [onTrackPrepared] 清空。
     */
    val failedInStreak = HashSet<String>()

    /** 连续放弃的曲目数（跨曲目累计），用于大列表的终止兜底。 */
    private var streakFailures: Int = 0

    /** 当前播放链路对应的 B 站 bean（歌词、封面、缓存质量判断）；换歌/放弃时清空。与 [bean] 分工不同。 */
    var currentBean: MusicBean? = null

    // ---- 状态迁移 ----

    /** 置 [PlayState.PLAYING]：开始出声 / 开始准备新曲目。 */
    fun markPlaying() {
        state = PlayState.PLAYING
    }

    /** 用户主动暂停：置 [PlayState.PAUSED_USER]，焦点恢复不自动续播。 */
    fun markPausedByUser() {
        state = PlayState.PAUSED_USER
    }

    /** 置 [PlayState.PAUSED_FOCUS]：焦点打断、续播/重播未获焦点、改设置先停声。 */
    fun markPausedByFocus() {
        state = PlayState.PAUSED_FOCUS
    }

    /** 置 [PlayState.IDLE]：停止、onError、恢复记录、重配置期间。 */
    fun markIdle() {
        state = PlayState.IDLE
    }

    /**
     * prepare 完成后的落地（尚未 start）：据 [startPlaying] 与 [pendingFocusResume] 落四态之一。
     */
    fun onPlayerPrepared(startPlaying: Boolean, pendingFocusResume: Boolean) {
        state = when {
            startPlaying -> PlayState.PLAYING
            pendingFocusResume -> PlayState.PAUSED_FOCUS
            else -> PlayState.PAUSED_USER
        }
    }

    /**
     * 用户按暂停：仅暂停态改记 [PlayState.PAUSED_USER]，阻止焦点恢复续播；其余状态不变。
     */
    fun markUserPauseRequested() {
        if (isPaused) state = PlayState.PAUSED_USER
    }

    /** 清除用户主动暂停：[PlayState.PAUSED_USER] → [PlayState.PAUSED_FOCUS]，允许焦点恢复续播。 */
    fun clearUserPaused() {
        if (state == PlayState.PAUSED_USER) state = PlayState.PAUSED_FOCUS
    }

    /** 重新 prepare 失败后的暂停落地：保留 [PlayState.PAUSED_USER]，其余落 [PlayState.PAUSED_FOCUS]。 */
    fun markPausedKeepingUserPause() {
        if (state != PlayState.PAUSED_USER) state = PlayState.PAUSED_FOCUS
    }

    /**
     * 换歌唯一入口：清残留状态并写入新曲目，只收 [rawName]（[displayName] 现算）。
     * 同一首重试也走这里，故不清 [errorCount]；换新曲用 [resetForNextTrack]。
     */
    fun resetForNewTrack(bean: MusicBean?, rawName: String?) {
        markPlaying()
        userInitiatedPlayback = true
        pendingResumePosition = -1
        pendingResumePlaying = false
        pendingSeekPosition = -1
        this.bean = bean
        this.rawName = rawName
    }

    /** 主动跳到不同曲目：清零 [errorCount] 后走 [resetForNewTrack]。 */
    fun resetForNextTrack(bean: MusicBean?, rawName: String?) {
        errorCount = 0
        resetForNewTrack(bean, rawName)
    }

    /** prepare 成功：清零失败计数与连续失败记录（见 [errorCount]）。 */
    fun onTrackPrepared() {
        errorCount = 0
        failedInStreak.clear()
        streakFailures = 0
    }

    /** 放弃当前曲目后调用：下一首从零开始计重试次数。 */
    fun resetErrorCount() {
        errorCount = 0
    }

    /** 记一次失败，返回累计次数。 */
    fun noteError(): Int {
        errorCount++
        return errorCount
    }

    /** 记一次放弃曲目，返回连续失败总数（区别于 [errorCount] 的单曲重试计数）。 */
    fun noteStreakFailure(): Int {
        streakFailures++
        return streakFailures
    }

    /** 把当前曲目标识记进 [failedInStreak]。 */
    fun markFailed(key: String?) {
        if (!key.isNullOrEmpty()) failedInStreak.add(key)
    }

    /** 停止播放：清空全部展示与失败状态。 */
    fun resetForStop() {
        markIdle()
        userInitiatedPlayback = false
        rawName = null
        bean = null
        currentBean = null
        pendingResumePosition = -1
        pendingResumePlaying = false
        pendingSeekPosition = -1
        errorCount = 0
        failedInStreak.clear()
        streakFailures = 0
    }

    /**
     * 队列形态：下标只在 [MAIN] 下有意义且存于 [PlayQueue]；[BILI_HISTORY] / [FILE] 对外下标恒为 -1。
     */
    enum class QueueMode { MAIN, BILI_HISTORY, FILE }

    var queueMode: QueueMode = QueueMode.MAIN
}
