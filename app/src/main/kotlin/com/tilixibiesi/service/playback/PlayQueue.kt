package com.tilixibiesi.service.playback

import com.tilixibiesi.bili.BiliHistoryHelper
import com.tilixibiesi.bili.BiliMusicZone
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.CacheManager

import android.content.Context
import android.os.Handler

import java.io.File
import java.util.Random

/**
 * 播放队列：主列表、B 站收藏历史、本地文件三种形态，以及"上一首/下一首"的推进逻辑。
 *
 * ### 为什么三种队列放在一起
 * 它们不是并列的三个功能，而是**同一个"当前位置"的三种取值域**。重构前
 * `step()` 里有三层嵌套的 if/else 在这三者之间来回跳，`onCompletion` 里又写了一遍
 * 几乎相同的分支——两份镜像实现，改一处必漏另一处。这里统一成一份。
 *
 * 队列的优先级（与原实现一致，不可改）：文件模式 > 收藏历史 > 主列表。
 *
 * ### 线程约定
 * 播放控制方法（[step] / [indexOfCurrent]）**只能在主线程调用**。
 * 列表加载方法在 io 线程干活、回主线程落地，且必须带代际号——切歌途中到达的旧列表
 * 会污染队列，那是更隐蔽的一类串歌。
 *
 * ### 主列表为什么是静态的
 * UI 在服务还没起来时就要推队列（`startMusicService()` 与 `syncQueue()` 的调用顺序
 * 不保证），进程重启后也要靠它恢复"上次播到第几首"。这份数据属于进程而非服务实例，
 * 所以放在 companion 里；实例只负责在它之上做推进。
 */
class PlayQueue(
    private val context: Context,
    private val mainHandler: Handler,
    private val session: PlaybackSession,
    private val host: Host
) {

    /**
     * 播放控制回传给服务的出口。
     *
     * 队列自己不知道怎么做"起播"（那是 MediaPlayer 的事），只负责**决定播哪一首**。
     */
    interface Host {
        /** 播主队列第 [index] 首。 */
        fun playIndex(index: Int)

        /** 直接播一个 bean（可能不在主队列里，例如收藏历史里的歌）。 */
        fun playBean(bean: MusicBean)

        /** 播一个本地文件。 */
        fun playFile(path: String, displayName: String?)

        /** 队列走投无路时的出口。 */
        fun stopPlayback()
    }

    companion object {
        private const val TAG = "PlayQueue"

        /**
         * 主队列。**唯一合法写入口是 [applyQueue]**——直接赋值会跳过下标越界校正，
         * 历史上 5 处散落赋值就是这么来的。
         */
        @Volatile
        private var queue: MutableList<MusicBean>? = null

        /** 当前曲目在 [queue] 里的下标；-1 表示没有。 */
        @Volatile
        private var queueIndex: Int = -1

        fun currentQueue(): MutableList<MusicBean>? = queue

        fun currentQueueIndex(): Int = queueIndex

        /** **用户点歌**时整表换队列：无论新旧列表是否包含正在播放的歌，都直接替换。 */
        fun setQueue(list: List<MusicBean>, playing: MusicBean?) =
            applyQueue(list, force = true, playing = playing)

        /**
         * **列表原地刷新**（加载更多、重载观看历史、切数据源）时同步队列。
         *
         * 如果新列表里没有正在播放的那首歌，就放弃这次同步：这次刷新只是"主页数据变了"，
         * 不该打断用户从歌单里发起的播放，更不该让队列退化成只有歌曲库。
         */
        fun syncQueue(list: List<MusicBean>, playing: MusicBean?) =
            applyQueue(list, force = false, playing = playing)

        @Synchronized
        private fun applyQueue(list: List<MusicBean>, force: Boolean, playing: MusicBean?) {
            if (!force && playing != null && list.none { isSameTrack(it, playing) }) return
            val copy = list.toMutableList()
            queue = copy
            if (playing != null) {
                val index = copy.indexOfFirst { isSameTrack(it, playing) }
                if (index != -1) queueIndex = index
            }
            // 列表变短后，原来的下标可能已经越界，复位成"没有正在播放的歌曲"
            if (queueIndex >= copy.size) queueIndex = -1
        }

        private fun setQueueIndex(index: Int) {
            queueIndex = index
        }

        /** 判断两个条目是不是同一首歌（歌单里存原始名，主列表可能显示重命名后的名字）。 */
        private fun isSameTrack(a: MusicBean, b: MusicBean): Boolean =
            a.musicName == b.musicName ||
                DataFileUtils.getDisplayName(a.musicName) == DataFileUtils.getDisplayName(b.musicName)
    }

    private val random = Random()

    // ---- 收藏历史（主队列的补充队列）----

    /** 收藏历史列表；为空表示"未加载"。 */
    var historyList: List<MusicBean> = emptyList()
        private set

    /** 当前曲目在 [historyList] 里的下标；-1 表示不在历史里。 */
    var historyIndex: Int = -1
        private set

    // ---- 文件模式 ----

    var fileList: List<String> = emptyList()
        private set

    var fileIndex: Int = -1
        private set

    /** 文件模式下实际用于显示的曲名（缓存文件名 → 展示名）。 */
    var currentDisplayName: String? = null
        private set

    fun isFileMode(): Boolean = session.queueMode == PlaybackSession.QueueMode.FILE

    /** 当前曲目在主队列里的下标；找不到返回 -1。 */
    fun indexOfCurrent(): Int {
        val name = session.displayName ?: return -1
        val list = queue ?: return -1
        return list.indexOfFirst {
            DataFileUtils.getDisplayName(it.musicName) == DataFileUtils.getDisplayName(name)
        }
    }

    // ---- 模式切换 ----

    /** 进入主队列模式（点主列表里的歌）。 */
    fun enterMainMode() {
        session.queueMode = PlaybackSession.QueueMode.MAIN
        historyList = emptyList()
        historyIndex = -1
        fileList = emptyList()
        fileIndex = -1
        currentDisplayName = null
    }

    /** 进入收藏历史模式（点收藏里的歌）。 */
    fun enterHistoryMode(list: List<MusicBean>, bean: MusicBean) {
        session.queueMode = PlaybackSession.QueueMode.BILI_HISTORY
        historyList = list
        historyIndex = list.indexOfFirst {
            it.bvid == bean.bvid && it.musicName == bean.musicName
        }
        fileList = emptyList()
        fileIndex = -1
        currentDisplayName = null
    }

    /** 进入文件模式。 */
    fun enterFileMode(list: List<String>, index: Int, displayName: String?) {
        session.queueMode = PlaybackSession.QueueMode.FILE
        fileList = list
        fileIndex = index
        currentDisplayName = displayName
        historyList = emptyList()
        historyIndex = -1
    }

    /**
     * 直接播某个文件时更新文件模式状态，**保留已加载的 [fileList]**。
     *
     * 与 [enterFileMode] 的区别：后者用于"整表替换"（首次进入文件模式），
     * 本方法用于"在这一批文件里换一首"。旧实现每次 `playFile` 都重新
     * `buildFilePlayList()` 扫一遍目录，既慢、又让 `fileIndex` 依赖扫描结果，
     * 列表在两次"下一首"之间变化时会跳歌。
     */
    fun markFileMode(path: String, displayName: String?) {
        session.queueMode = PlaybackSession.QueueMode.FILE
        currentDisplayName = displayName
        historyList = emptyList()
        historyIndex = -1
        if (fileList.isNotEmpty()) {
            val idx = fileList.indexOf(path)
            if (idx != -1) fileIndex = idx
        } else {
            fileList = listOf(path)
            fileIndex = 0
        }
    }

    /** 清空历史队列（切回主列表时用）。 */
    fun clearHistory() {
        historyList = emptyList()
        historyIndex = -1
    }

    // ---- 推进 ----

    fun playNext() = step(+1)

    fun playPrev() = step(-1)

    /**
     * 前进/后退一首。
     *
     * 三条队列的优先级：文件模式 > B 站收藏历史 > 主列表。
     *
     * 与原实现的唯一差别是：所有"历史用完、主列表也空"的兜底不再同步读盘，
     * 而是走异步加载（见 [stepWithHistoryFallback]）。
     */
    fun step(delta: Int) {
        if (isFileMode()) {
            stepFile(delta)
            return
        }

        if (historyList.isNotEmpty() && historyIndex != -1) {
            val size = historyList.size
            val target = if (session.playMode == SpUtils.PlayMode.RANDOM) {
                random.nextInt(size)
            } else {
                historyIndex + delta
            }
            if (target in 0 until size) {
                host.playBean(historyList[target])
                return
            }
            // 历史用完：先回主列表，主列表也空才重新拉一次历史
            clearHistory()
            val list = queue
            if (!list.isNullOrEmpty()) {
                host.playIndex(if (delta > 0) 0 else list.size - 1)
                return
            }
            // 主列表也空：重拉历史，仍空就停播（原实现在这里是"什么都不做"，会卡死）
            stepWithHistoryFallback(delta) { host.stopPlayback() }
            return
        }

        val list = queue
        if (list.isNullOrEmpty()) {
            stepWithHistoryFallback(delta) { host.stopPlayback() }
            return
        }
        val baseIndex = indexOfCurrent()
        val target = when (session.playMode) {
            SpUtils.PlayMode.RANDOM -> random.nextInt(list.size)
            else -> if (baseIndex >= 0) baseIndex + delta else (if (delta > 0) 0 else list.size - 1)
        }
        if (target in list.indices) {
            host.playIndex(target)
            return
        }
        // 主列表到头：重新拉一次收藏历史，有就播首/尾，没有才回到列表另一端。
        // 与原实现严格一致——这里**不能**直接回绕到下标 0，
        // 否则"主列表 + 收藏"两段队列会失去衔接，用户按下一首会跳过全部收藏。
        stepWithHistoryFallback(delta) {
            host.playIndex(if (delta > 0) 0 else list.size - 1)
        }
    }

    /**
     * 队列两空时的最后兜底：异步拉一次收藏历史，有就播首尾。
     *
     * 原来这里是同步 `loadAndSetBiliHistory()`——一次全量收藏 JSON 解析卡在主线程上。
     * 现在走 io，并用代际号防止"加载途中用户已经点歌"造成的抢播。
     */
    private fun stepWithHistoryFallback(delta: Int, onExhausted: () -> Unit) {
        val gen = session.generation
        loadHistoryAsync(gen, session::isCurrent, bean = null) {
            if (historyList.isEmpty()) {
                onExhausted()
            } else {
                host.playBean(if (delta > 0) historyList.first() else historyList.last())
            }
        }
    }

    /**
     * 文件模式下的推进。
     *
     * 与原实现一致：**首尾相接**（不是到边界就停），因为文件列表就是缓存目录本身，
     * 没有"顺序播放到头"的概念。`.mod()` 对负数也是对的（-1 → size-1）。
     */
    private fun stepFile(delta: Int) {
        if (fileList.isEmpty()) {
            host.stopPlayback()
            return
        }
        fileIndex = (fileIndex + delta).mod(fileList.size)
        val path = fileList[fileIndex]
        host.playFile(path, File(path).name)
    }

    /**
     * 一曲播完后决定下一首（单曲循环的瞬间重播由调用方自己处理，不进这里）。
     */
    fun advanceOnCompletion() {
        if (isFileMode()) {
            if (session.playMode == SpUtils.PlayMode.RANDOM) {
                if (fileList.size > 1) {
                    var nextIndex: Int
                    do {
                        nextIndex = random.nextInt(fileList.size)
                    } while (nextIndex == fileIndex)
                    fileIndex = nextIndex
                }
                fileList.getOrNull(fileIndex)?.let { host.playFile(it, File(it).name) }
                return
            }
            stepFile(+1)
            return
        }
        step(+1)
    }

    // ---- 异步加载（替代原来的主线程同步读盘）----

    /**
     * 构建完整播放列表。
     *
     * **这是重构前最重的主线程 IO**：`onStartCommand` 的无 action 分支会同步调用它，
     * 读 Music.json + 全量收藏 JSON + 屏蔽词过滤。集合上千条时冷启动直接掉帧甚至 ANR。
     */
    fun buildFullListAsync(onLoaded: (MutableList<MusicBean>) -> Unit) {
        AppExecutors.io.execute {
            val built = buildFullListBlocking()
            mainHandler.post { onLoaded(built) }
        }
    }

    fun buildFullListBlocking(): MutableList<MusicBean> {
        if (SpUtils.isMainSourceBiliZone(context)) {
            val zone = BiliMusicZone.loadCached()
            if (zone.isNotEmpty()) {
                return DataFileUtils.filterBlocked(
                    zone,
                    DataFileUtils.loadBlockedWords()
                ).toMutableList()
            }
        }
        val local = DataFileUtils.loadMusicList()
        val bili = loadHistoryBlocking()
        val full = ArrayList<MusicBean>(bili.size + local.size)
        full.addAll(bili)
        full.addAll(local)
        return DataFileUtils.filterBlocked(full, DataFileUtils.loadBlockedWords()).toMutableList()
    }

    fun loadHistoryBlocking(): List<MusicBean> = try {
        DataFileUtils.filterBlocked(
            BiliHistoryHelper.loadAllNormalized(),
            DataFileUtils.loadBlockedWords()
        )
    } catch (e: Exception) {
        AppLog.d(TAG, "加载屏蔽词失败，按空处理")
        emptyList()
    }

    /**
     * 异步加载收藏历史。
     *
     * 重构前 `playMusicByBean` **每次切歌**都同步 `loadAndSetBiliHistory()`（整份收藏
     * JSON 解析）。列表非空时直接复用，不打网络也不读盘。
     *
     * @param gen 发起时的代际号
     * @param isCurrent 代际校验器
     * @param bean 要在历史里定位的曲目；为 null 表示只加载不定位
     * @param onLoaded 主线程回调；**代际过期时不会被调用**
     */
    fun loadHistoryAsync(
        gen: Int,
        isCurrent: (Int) -> Boolean,
        bean: MusicBean?,
        onLoaded: (targetIndex: Int) -> Unit
    ) {
        if (historyList.isNotEmpty()) {
            onLoaded(locateInHistory(bean))
            return
        }
        AppExecutors.io.execute {
            val loaded = loadHistoryBlocking()
            mainHandler.post {
                if (!isCurrent(gen)) return@post
                historyList = loaded
                onLoaded(locateInHistory(bean))
            }
        }
    }

    private fun locateInHistory(bean: MusicBean?): Int {
        if (bean == null) {
            historyIndex = -1
            return -1
        }
        val index = historyList.indexOfFirst {
            it.bvid == bean.bvid && it.musicName == bean.musicName
        }
        historyIndex = index
        return index
    }

    /** 异步构建设备上的音频文件列表（缓存目录扫描）。 */
    fun loadFileListAsync(
        gen: Int,
        isCurrent: (Int) -> Boolean,
        targetPath: String,
        onLoaded: (list: List<String>, index: Int) -> Unit
    ) {
        AppExecutors.io.execute {
            val files = CacheManager.listAudioFiles().map { it.absolutePath }
            mainHandler.post {
                if (!isCurrent(gen)) return@post
                val index = files.indexOf(targetPath)
                if (index == -1) {
                    fileList = listOf(targetPath)
                    fileIndex = 0
                } else {
                    fileList = files
                    fileIndex = index
                }
                onLoaded(fileList, fileIndex)
            }
        }
    }

    /** 起播时更新"当前在队列里的位置"。下标只在这里维护，不存进会话。 */
    fun publishIndex(index: Int) {
        setQueueIndex(index)
    }
}
