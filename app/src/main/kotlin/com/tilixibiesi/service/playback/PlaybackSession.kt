package com.tilixibiesi.service.playback

import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean

/**
 * 一次播放会话的全部可变状态。
 *
 * ### 为什么要单独抽一个类
 * 重构前，这些字段（`playGeneration` / `isPaused` / `isUserPaused` /
 * `pendingResumePosition` / `pendingResumePlaying` / `pendingSeekPosition` /
 * `errorCount` / `currentMusicBean`）散落在 `MusicPlayerService` 的 2000 行里，
 * 由 6 个不同的方法各自维护，彼此之间只靠"记得一起改"来保持一致。最典型的后果是
 * 换歌时漏改其中一两个字段，于是出现"新歌播了但 isPaused 还是 true"这类幽灵状态。
 *
 * 现在换歌只有一个入口 [resetForNewTrack]，其余字段各自有明确的语义归属。
 *
 * ### 并发约定（非常重要）
 * **除标注 `@Volatile` 的字段外，其余字段只允许主线程读写。**
 * 异步回调（网络解析、缓存探测）拿到结果后必须 `mainHandler.post` 回主线程、
 * 并用 [isCurrent] 校验代际号后才能动这些字段。违反这条约定不会立刻出错，
 * 但会在"切歌瞬间旧请求返回"时把状态写串——这正是重构前 `onError` 重解析路径的 bug。
 *
 * `@Volatile` 字段是给 UI 线程 / 其它组件读的展示状态（[state] 及其派生 [isPlaying]、
 * [displayName] 等），写入仍只在主线程。
 */
class PlaybackSession {

    /**
     * 代际号：每次"开始播放一个新曲目"递增。
     *
     * ### 它存在的理由
     * B 站音频地址解析是异步的（网络请求 + 主线程回投）。用户在解析途中切歌时，
     * 上一个曲目的解析结果会晚到。如果没有代际号，晚到的结果会直接
     * `setupDataSourceAndPlay()` —— 表现为"点了 B 结果放了 A"。历史上这是本项目
     * 最常见的偶发 bug，修了不止一次，每次都只是"在这个回调里补一句判断"，
     * 下一个新回调又忘了补。
     *
     * 所以现在把它收敛成一个**唯一的门**：任何异步回调落地前都必须先过 [isCurrent]。
     * 新增异步路径时，"忘记校验"会立刻表现为编译不出来（因为拿不到 gen）。
     */
    var generation: Int = 0
        private set

    /** 开启新一代，返回新代号。调用方必须把它一路传到所有异步回调里。 */
    fun nextGeneration(): Int {
        generation++
        return generation
    }

    /**
     * 回调落地前的门。[gen] 是发起请求时记下的代号。
     *
     * 返回 false 表示"这期间换过歌"，调用方应当**直接丢弃结果**，
     * 不要写入任何状态，更不要起播。
     */
    fun isCurrent(gen: Int): Boolean = gen == generation

    // ---- 播放态（三布尔收敛成的唯一真源）----

    /**
     * 播放态。原实现用 `isPlaying` / `isPaused` / `isUserPaused` 三个独立布尔表示，
     * 合法组合只有四种，但写入点各自只改其中一两个字段（换歌时漏改、焦点暂停时
     * 不写用户标记等），随时可能拼出 `isPlaying && isPaused` 这种没有读取点能正确
     * 解释的组合——这正是"新歌播了但 isPaused 还是 true"这类幽灵状态的来源。
     *
     * 四态与原三元组 `(isPlaying, isPaused, isUserPaused)` 的对应关系：
     * - [PLAYING]      = (true,  false, false) 真正在出声；
     * - [PAUSED_USER]  = (false, true,  true)  用户主动暂停（焦点恢复也不自动续播）；
     * - [PAUSED_FOCUS] = (false, true,  false) 非用户暂停（焦点被打断/续播未获焦点）；
     * - [IDLE]         = (false, false, false) 无播放态（出错、停止、恢复记录、重配置中）。
     */
    enum class PlayState { PLAYING, PAUSED_USER, PAUSED_FOCUS, IDLE }

    /**
     * 当前播放态（唯一真源）。`@Volatile` 是为了让 UI 线程/其它组件直接读到最新值，
     * 写入仍只在主线程。
     */
    @Volatile
    var state: PlayState = PlayState.IDLE

    /** 兼容派生：当前是否正在播放（原 `isPlaying`）。UI 用它恢复播放按钮状态。 */
    val isPlaying: Boolean
        get() = state == PlayState.PLAYING

    /** 兼容派生：当前是否处于暂停态，含被焦点打断的暂停（原 `isPaused`）。 */
    val isPaused: Boolean
        get() = state == PlayState.PAUSED_USER || state == PlayState.PAUSED_FOCUS

    /**
     * 兼容派生：是否用户主动暂停（原 `isUserPaused`）。
     *
     * 只有 [PlayState.PAUSED_USER] 才算：焦点打断导致的暂停绝不能记成用户暂停，
     * 否则 onFocusGainResume 的闸门会直接 return，系统稍后授予焦点也永远不续播。
     */
    val isUserPaused: Boolean
        get() = state == PlayState.PAUSED_USER

    // ---- 展示状态：UI 直接读（写入仍只在主线程）----

    /**
     * 当前曲目的展示名（可能是重命名后的名字）。**直接给 UI 用。**
     *
     * ### 为什么是从 [rawName] 现算，而不是换歌时存一份快照
     * 早先这里是一个 `var`，在 [resetForNewTrack] 里存下 `getDisplayName()` 的结果。
     * 用户在**播放中重命名**时，重命名表更新了而快照不会跟着变，于是所有读它的出口
     * （系统通知栏、锁屏元数据、播放状态广播）继续发布旧曲名；界面按展示名反查
     * 正在播放的那首也全部落空——表现为暂停后标题退回旧名、封面空白、列表不再高亮。
     *
     * 展示名本来就是原始名的纯函数（[com.tilixibiesi.data.DataFileUtils.getDisplayName]），
     * 存快照就必须额外保证"它与映射表同步"，而这件事没有任何地方能强制。改成现算之后，
     * 重命名不需要通知任何人，下一次读取天然就是新名字。
     */
    val displayName: String?
        get() = rawName?.let { DataFileUtils.getDisplayName(it) }

    /**
     * 当前曲目的原始文件名，**曲目身份的唯一来源**。
     *
     * 统计、缓存、去重、磁盘查找都必须用它（重命名不影响磁盘上的文件）；
     * 界面显示用 [displayName]。混用会导致"统计到改名后的歌名、缓存找不到文件"。
     */
    @Volatile
    var rawName: String? = null

    /**
     * 正在播放的那首歌本身，独立于任何列表而存在。
     *
     * 为什么需要它：同一个队列既当"歌曲库"又当"播放队列"。用户在歌单里点歌时队列
     * 被换成歌单，回到主界面时主页又把歌曲库推回来，正在播的那首歌就从队列里消失了——
     * 封面包不出来、按播放键还会被当成"歌曲已失效"。有了这个字段，只要是服务自己播的，
     * 就永远知道"正在播哪首"。
     */
    @Volatile
    var bean: MusicBean? = null
        private set

    // ---- 播放机状态：仅主线程 ----

    /**
     * 用户是否真的发起过播放。
     *
     * 启动时恢复上次进度只会把曲目摆成**暂停**态，此时 [displayName] 有值、
     * 下标也有效，但用户并没有要求播放。没有这道门，`onError` 的兜底分支
     * （"重试当前曲目 / 换下一首"）会把"启动时播放器状态异常"误判成"播放失败"，
     * 进而直接开播——这就是历史上"打开应用自己响"的来源。
     */
    var userInitiatedPlayback: Boolean = false

    /** prepare 完成后要恢复到的位置（毫秒）；-1 表示不用恢复。 */
    var pendingResumePosition: Int = -1

    /** prepare 完成后是否需要真的出声（false = 恢复成暂停态）。 */
    var pendingResumePlaying: Boolean = false

    /** prepare 完成前用户拖动的目标位置（毫秒）；[onPrepared][MediaPlayerHolder.Listener.onPrepared] 里补做一次。 */
    var pendingSeekPosition: Int = -1

    var playMode: SpUtils.PlayMode = SpUtils.PlayMode.SINGLE_LOOP

    /**
     * 本首曲目在当前"连续失败链"里已经失败过几次。
     *
     * ### 为什么不再在"换下一首"时清零
     * 重构前这里是 `errorCount`，在"重新解析拿到新地址"、"放弃 B 站曲目"、
     * "重试 2 次后换下一首"三条路径上都会被置 0。于是单曲队列时会出现：
     * 出错 → 重试 → 出错 → **清零后换下一首（还是同一首）** → 无限循环，
     * 每轮还附带一次 B 站网络解析，UI 一直显示"播放中"。
     *
     * 现在只在两个时机清零：
     * - [onTrackPrepared]：真的放出来了，这一带的坏运气到此为止；
     * - [resetForNextTrack]：主动跳到一首**新**曲目。
     *
     * "重试当前曲目"这条路径不经过 [resetForNextTrack]，所以计数会正常累加到上限。
     * 终止性由 [failedInStreak] 与 [noteStreakFailure] 返回的连续失败计数兜底。
     */
    var errorCount: Int = 0

    /**
     * 本轮"连续失败链"中已经放弃过的曲目标识（原始 musicName）。
     *
     * 这是无限重试的第二道闸：每放弃一首就记下来，当主队列里**每一首**都在集合里时，
     * 说明整张表都放不出来，此处必须 `stopPlay()` 而不是继续转圈。
     * 任意一次成功 prepare 会清空它。
     */
    val failedInStreak = HashSet<String>()

    /** 连续放弃的曲目数（跨曲目累计）。收藏上千条时靠它兜底，不指望"全部标记完"才停。 */
    private var streakFailures: Int = 0

    /**
     * 当前曲目对应的 B 站 bean（用于歌词、封面、缓存质量判断）。
     *
     * 与 [bean] 的区别：[bean] 是"给 UI 看的、跨队列可靠的正在播放条目"，
     * 本字段是"这条播放链路当前对应的解析上下文"，换歌/放弃时会被清空。
     */
    var currentBean: MusicBean? = null

    // ---- 状态迁移 ----

    /** 真正开始出声 / 开始准备一首新曲目：原 (isPlaying, isPaused, isUserPaused) = (true, false, false)。 */
    fun markPlaying() {
        state = PlayState.PLAYING
    }

    /** 用户主动暂停：原 (false, true, true)。只有它会让 onFocusGainResume 不自动续播。 */
    fun markPausedByUser() {
        state = PlayState.PAUSED_USER
    }

    /**
     * 非用户主动的暂停：原 (false, true, false)。
     *
     * 用于焦点被打断（onFocusLossPause）、续播/单曲重播未获焦点（resumePlay/restartFromStart）、
     * 改设置后先停声（applyFocusModeChange）等"想播但不能播"的场景。
     */
    fun markPausedByFocus() {
        state = PlayState.PAUSED_FOCUS
    }

    /** 无播放态：原 (false, false, false)。停止、onError、恢复上次记录、重配置期间使用。 */
    fun markIdle() {
        state = PlayState.IDLE
    }

    /**
     * prepare 完成后的落地（尚未 start）。
     *
     * 原实现是连续三行写入：`isPlaying = startPlaying`、`isPaused = !startPlaying`、
     * `isUserPaused = !startPlaying && !pendingFocusResume`。逐组合映射：
     * - `startPlaying = true` → (T,F,F) = [PlayState.PLAYING]；
     * - `startPlaying = false, pendingFocusResume = true` → (F,T,F) = [PlayState.PAUSED_FOCUS]
     *   （用户想听、只是暂时没焦点，不能算作用户主动暂停）；
     * - `startPlaying = false, pendingFocusResume = false` → (F,T,T) = [PlayState.PAUSED_USER]。
     */
    fun onPlayerPrepared(startPlaying: Boolean, pendingFocusResume: Boolean) {
        state = when {
            startPlaying -> PlayState.PLAYING
            pendingFocusResume -> PlayState.PAUSED_FOCUS
            else -> PlayState.PAUSED_USER
        }
    }

    /**
     * 用户按了暂停按钮：原实现先单独写 `isUserPaused = true` 再走 pausePlay。
     * - 已处于暂停态（[PlayState.PAUSED_FOCUS]）→ 改记为 [PlayState.PAUSED_USER]，
     *   这样焦点恢复时不会自动续播；
     * - [PlayState.PLAYING] / [PlayState.IDLE] 下单独置位会拼出 (T,F,T)/(F,F,T) 非法组合，
     *   4 态模型里保持原状态；随后 onPrepared 会按真实出声结果重新落地。
     */
    fun markUserPauseRequested() {
        if (isPaused) state = PlayState.PAUSED_USER
    }

    /**
     * 清除"用户主动暂停"标记：原实现只写 `isUserPaused = false`（用户切歌/重新发起播放时）。
     *
     * 暂停态下即 [PlayState.PAUSED_USER] → [PlayState.PAUSED_FOCUS]（仍是暂停，但允许
     * 焦点恢复时自动续播）；其余状态本来就没有这个标记，保持不变。
     */
    fun clearUserPaused() {
        if (state == PlayState.PAUSED_USER) state = PlayState.PAUSED_FOCUS
    }

    /**
     * 重新 prepare 失败后的暂停落地：原实现只写 `isPaused = true`、`isPlaying = false`，
     * **不动** `isUserPaused`——所以用户主动暂停的会话保持 [PlayState.PAUSED_USER]，
     * 其余一律落 [PlayState.PAUSED_FOCUS]。
     */
    fun markPausedKeepingUserPause() {
        if (state != PlayState.PAUSED_USER) state = PlayState.PAUSED_FOCUS
    }

    /**
     * 换歌的唯一入口：把上一首的全部残留状态一次清干净，并写入新曲目。
     *
     * 只接收 [rawName] 一个名字：展示名由 [displayName] 现算。早先这里还要传一份
     * 展示名快照，那正是"播放中重命名后通知栏/高亮/封面全部停在旧名字"的根源——
     * 快照与重命名表之间没有任何机制保证同步。
     *
     * **注意**：[errorCount] 与 [failedInStreak] 刻意不在这里清零——
     * "重试当前曲目"也走这个方法（同一首重播），如果在这里清计数，
     * 就等于把无限重试装回去了。见 [resetForNextTrack] 与 [onTrackPrepared]。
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

    /**
     * 主动跳到一首**不同**的曲目：换歌状态 + 重置失败计数。
     *
     * 与 [resetForNewTrack] 分开是因为后者也用于"同一首曲目重试"，
     * 那种情况下绝不能清计数（那样 `errorCount` 永远到不了上限）。
     */
    fun resetForNextTrack(bean: MusicBean?, rawName: String?) {
        errorCount = 0
        resetForNewTrack(bean, rawName)
    }

    /** prepare 成功：这一带的坏运气到此为止。 */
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

    /**
     * 记一次"放弃一首曲目"，返回连续失败的总数。
     *
     * 与 [noteError] 分开：[errorCount] 是"同一首的重试次数"，这个是"连着换了多少首
     * 都放不出来"。后者用来给整表失效兜底（收藏上千条时不能指望全部标记完才停）。
     */
    fun noteStreakFailure(): Int {
        streakFailures++
        return streakFailures
    }

    /** 把当前曲目标识记进"本轮已放弃"。 */
    fun markFailed(key: String?) {
        if (!key.isNullOrEmpty()) failedInStreak.add(key)
    }

    /** 停止播放：清空所有展示状态。 */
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
     * 队列形态。
     *
     * 下标只在 [MAIN] 模式下有意义，且**存放在 [PlayQueue] 的静态字段里**
     * （那份列表本身就是进程级的），这里只记"当前在哪个取值域"：
     * - [MAIN]：下标指向主队列
     * - [BILI_HISTORY]：下标指向收藏历史，对外下标恒为 -1
     * - [FILE]：播的是缓存文件，不对应任何列表条目，对外下标恒为 -1
     */
    enum class QueueMode { MAIN, BILI_HISTORY, FILE }

    var queueMode: QueueMode = QueueMode.MAIN
}
