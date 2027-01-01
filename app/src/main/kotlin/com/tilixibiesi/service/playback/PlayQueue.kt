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
 * 播放队列：主列表、B 站收藏历史、本地文件三种取值域的推进；优先级不可改：文件 > 历史 > 主列表。
 * 上/下一首（[playNext] / [playPrev]）始终按队列顺序推进，与 [PlaybackSession.playMode] 无关；
 * 播放模式只决定自然播完后的 [advanceOnCompletion]。
 * 线程约定：播放控制（[stepSequential] / [advanceOnCompletion] / [indexOfCurrent]）仅主线程；异步加载在 io 干活、主线程落地并校验
 * [PlaybackSession.isCurrent]。主列表存于 companion 为进程级共享（UI 可在服务启动前推队列）。
 */
class PlayQueue(
    private val context: Context,
    private val mainHandler: Handler,
    private val session: PlaybackSession,
    private val host: Host
) {

    /** 队列只决定播哪一首，起播由服务通过 [MediaPlayerHolder] 执行。 */
    interface Host {
        /** 播主队列第 [index] 首。 */
        fun playIndex(index: Int)

        /** 直接播一个 bean（可能不在主队列里）。 */
        fun playBean(bean: MusicBean)

        /** 播一个本地文件。 */
        fun playFile(path: String, displayName: String?)

        /** 队列走投无路时的出口。 */
        fun stopPlayback()
    }

    companion object {
        private const val TAG = "PlayQueue"

        /** 主队列；唯一合法写入口是 [applyQueue]（校正下标越界），`@Volatile` 供跨线程读。 */
        @Volatile
        private var queue: MutableList<MusicBean>? = null

        /** 当前曲目在 [queue] 里的下标；-1 表示没有。 */
        @Volatile
        private var queueIndex: Int = -1

        fun currentQueue(): MutableList<MusicBean>? = queue

        fun currentQueueIndex(): Int = queueIndex

        /** 用户点歌时整表替换队列，无论是否包含正在播放的歌。 */
        fun setQueue(list: List<MusicBean>, playing: MusicBean?) =
            applyQueue(list, force = true, playing = playing)

        /** 列表原地刷新：新列表不含正在播放的歌时放弃同步，避免打断歌单播放。 */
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
            // 列表变短后下标可能越界，复位为 -1
            if (queueIndex >= copy.size) queueIndex = -1
        }

        /** 同一首判断：歌单存原始名，主列表可能显示重命名后的名字。 */
        private fun isSameTrack(a: MusicBean, b: MusicBean): Boolean =
            a.musicName == b.musicName ||
                DataFileUtils.getDisplayName(a.musicName) == DataFileUtils.getDisplayName(b.musicName)

        /** 顺序推进目标下标；越界返回 null，由调用方决定衔接下一取值域或回绕。 */
        internal fun sequentialTarget(currentIndex: Int, delta: Int, size: Int): Int? {
            if (size <= 0) return null
            val base = when {
                currentIndex in 0 until size -> currentIndex
                delta > 0 -> -1
                else -> size
            }
            val target = base + delta
            return if (target in 0 until size) target else null
        }

        /** 随机目标下标；[avoidCurrent] 为 true 且列表多于一首时排除当前下标。空列表返回 -1。 */
        internal fun randomTarget(
            size: Int,
            currentIndex: Int,
            avoidCurrent: Boolean,
            random: Random
        ): Int {
            if (size <= 0) return -1
            if (!avoidCurrent || size == 1) return random.nextInt(size)
            var target: Int
            do {
                target = random.nextInt(size)
            } while (target == currentIndex)
            return target
        }
    }

    private val random = Random()


    /** 收藏历史列表；空表示未加载。 */
    var historyList: List<MusicBean> = emptyList()
        private set

    /** 当前曲目在 [historyList] 里的下标；-1 表示不在历史里。 */
    var historyIndex: Int = -1
        private set


    var fileList: List<String> = emptyList()
        private set

    var fileIndex: Int = -1
        private set

    /** 文件模式下显示的曲名（缓存文件名 → 展示名）。 */
    var currentDisplayName: String? = null
        private set

    fun isFileMode(): Boolean = session.queueMode == PlaybackSession.QueueMode.FILE

    /** 当前曲目在主队列里的下标；找不到返回 -1。 */
    fun indexOfCurrent(): Int {
        val name = session.displayName ?: return -1
        val list = queue ?: return -1
        return list.indexOfFirst { DataFileUtils.matchesName(it.musicName, name) }
    }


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

    /** 直接播某文件时保留已加载的 [fileList]，同批内换曲不重扫目录以免 fileIndex 跳歌。 */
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


    fun playNext() = stepSequential(+1)

    fun playPrev() = stepSequential(-1)

    /** 手动上/下一首：严格按队列顺序，不受播放模式影响；优先级 文件 > 收藏历史 > 主列表。 */
    private fun stepSequential(delta: Int) {
        if (isFileMode()) {
            stepFile(delta)
            return
        }

        if (historyList.isNotEmpty() && historyIndex != -1) {
            val target = sequentialTarget(historyIndex, delta, historyList.size)
            if (target != null) {
                host.playBean(historyList[target])
                return
            }
            // 历史用完先回主列表，两空才重拉历史
            clearHistory()
            val list = queue
            if (!list.isNullOrEmpty()) {
                host.playIndex(if (delta > 0) 0 else list.size - 1)
                return
            }
            // 主列表也空：重拉历史，仍空则停播
            stepWithHistoryFallback(delta, pickRandom = false) { host.stopPlayback() }
            return
        }

        val list = queue
        if (list.isNullOrEmpty()) {
            stepWithHistoryFallback(delta, pickRandom = false) { host.stopPlayback() }
            return
        }
        val target = sequentialTarget(indexOfCurrent(), delta, list.size)
        if (target != null) {
            host.playIndex(target)
            return
        }
        // 主列表到头须先衔接收藏历史，不能直接回绕到 0（否则会跳过全部收藏）。
        stepWithHistoryFallback(delta, pickRandom = false) {
            host.playIndex(if (delta > 0) 0 else list.size - 1)
        }
    }

    /** 队列两空的兜底：io 线程拉收藏历史并校验代际号，有则播首/尾，否则 onExhausted。 */
    private fun stepWithHistoryFallback(delta: Int, pickRandom: Boolean, onExhausted: () -> Unit) {
        val gen = session.generation
        loadHistoryAsync(gen, session::isCurrent, bean = null) {
            if (historyList.isEmpty()) {
                onExhausted()
            } else {
                val bean = if (pickRandom) {
                    historyList.getOrNull(
                        randomTarget(historyList.size, currentIndex = -1, avoidCurrent = false, random = random)
                    )
                } else if (delta > 0) {
                    historyList.first()
                } else {
                    historyList.last()
                }
                if (bean != null) host.playBean(bean) else onExhausted()
            }
        }
    }

    /** 文件模式推进：首尾相接，`.mod()` 对负数同样成立。 */
    private fun stepFile(delta: Int) {
        if (fileList.isEmpty()) {
            host.stopPlayback()
            return
        }
        fileIndex = (fileIndex + delta).mod(fileList.size)
        val path = fileList[fileIndex]
        host.playFile(path, File(path).name)
    }

    /** 自然播完后按播放模式决定下一首：顺序走 [stepSequential]，随机走 [advanceRandom]；单曲循环的瞬间重播由调用方处理。 */
    fun advanceOnCompletion() {
        if (session.playMode == SpUtils.PlayMode.RANDOM) {
            advanceRandom()
            return
        }
        stepSequential(+1)
    }

    /** 随机模式的自然推进：文件列表避免连续重复，历史与主列表保持随机抽取。 */
    private fun advanceRandom() {
        if (isFileMode()) {
            if (fileList.isEmpty()) return
            val nextIndex = randomTarget(fileList.size, fileIndex, avoidCurrent = true, random = random)
            if (nextIndex >= 0) fileIndex = nextIndex
            fileList.getOrNull(fileIndex)?.let { host.playFile(it, File(it).name) }
            return
        }
        if (historyList.isNotEmpty() && historyIndex != -1) {
            val target = randomTarget(historyList.size, historyIndex, avoidCurrent = false, random = random)
            if (target >= 0) {
                host.playBean(historyList[target])
                return
            }
        }
        val list = queue
        if (list.isNullOrEmpty()) {
            stepWithHistoryFallback(delta = +1, pickRandom = true) { host.stopPlayback() }
            return
        }
        val target = randomTarget(list.size, indexOfCurrent(), avoidCurrent = false, random = random)
        if (target >= 0) host.playIndex(target) else host.stopPlayback()
    }


    /** io 线程构建完整播放列表，主线程回调；避免主线程同步读盘。 */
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
     * 异步加载收藏历史；[historyList] 非空时直接复用。
     * @param gen 发起时的 [PlaybackSession.generation]；过期时 [onLoaded] 不调用
     * @param bean 要在历史里定位的曲目，null 表示不定位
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

    /** 异步扫描缓存目录构建音频文件列表，落地前校验代际号。 */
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

    /** 起播时更新当前在队列里的位置；下标只在这里维护，不存进会话。 */
    fun publishIndex(index: Int) {
        queueIndex = index
    }
}
