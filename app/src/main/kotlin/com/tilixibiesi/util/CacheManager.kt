package com.tilixibiesi.util

import com.tilixibiesi.util.bestEffort

import com.tilixibiesi.R
import com.tilixibiesi.service.DownloadService
import com.tilixibiesi.bili.BiliApiHelper
import com.tilixibiesi.bili.BiliAudioQuality
import com.tilixibiesi.bili.BiliCoverLoader
import com.tilixibiesi.bili.BiliSearchHelper
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import org.json.JSONObject

import android.content.Context
import android.os.Handler
import android.os.Looper

import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicLong

class CacheManager {

    companion object {
        private const val TAG = "CacheManager"

        private const val BILI_DIR_NAME = "bilibili"

        private const val QUALITY_INDEX_FILE = "quality_index.json"

        private val downloadingKeys = HashSet<String>()

        private val AUDIO_EXTENSIONS = setOf(
            "mp3", "wav", "flac", "aac", "ogg", "m4a", "opus", "wma", "mp4"
        )

        fun isBiliAudioFile(file: File): Boolean =
            file.parentFile?.name == BILI_DIR_NAME

        fun nameOf(file: File): String = file.name.substringBeforeLast('.')

        fun baseNameOf(bean: MusicBean): String {
            val actual = DataFileUtils.stripAudioExtension(bean.musicName)
            return actual.ifEmpty { bean.musicName }
        }

        fun isAudioFile(file: File): Boolean =
            file.isFile && !file.name.endsWith(".tmp") &&
                file.name.substringAfterLast('.', "").lowercase() in AUDIO_EXTENSIONS

        fun listAudioFiles(): List<File> {
            val result = mutableListOf<File>()
            for (dir in arrayOf(AppPaths.audioCacheDir(), AppPaths.biliAudioCacheDir())) {
                if (!dir.isDirectory) continue
                dir.listFiles()?.forEach { if (isAudioFile(it)) result.add(it) }
            }
            return result.sortedWith(compareBy({ isBiliAudioFile(it) }, { it.name }))
        }

        /*
         * 音频缓存的内存索引：`baseName -> File`。
         *
         * 为什么需要它：[findAudioFile] 原本每次调用都 `listFiles()` 两个目录 + 过滤 + 排序。
         * 这个函数在**每次切歌**时都会经由 [getCachedFilePath] 走一遍（还有 [biliCacheQualityMismatch]
         * 之类的路径），而 `/sdcard` 是 FUSE 挂载，冷缓存下一次目录扫描实测可达几十毫秒——
         * 那是实打实的切歌掉帧。
         *
         * 现在扫描只在索引失效后的第一次查询时做一次，切歌路径退化成 HashMap 查表 + 一次
         * `isFile`。`isFile` 是为了兜住"用户用文件管理器把缓存删了"这种外部改动——索引过期的
         * 代价只是回到扫描一次，不会误播一个已经不存在的文件。
         *
         * 写法与 [BiliCoverLoader.localCoverName] 的封面索引保持一致：`@Volatile` 持有不可变
         * Map，双重检查锁重建，调用方可以是任意线程。失效点集中在 CacheManager 内部
         * （写入新缓存后、删除过期缓存后各一次），外界只读，不需要关心它的存在。
         */
        @Volatile
        private var audioIndex: Map<String, File>? = null

        /*
         * 音质索引 `quality_index.json` 的进程内副本：`缓存文件名 -> 音质 id`。
         *
         * 为什么需要：[readQualityIndexFromDisk] 要 `readText()` + `JSONObject` 解析，
         * 而它的调用方里有两条在**主线程**上：`PlaybackResolver.refreshCacheQuality`
         * （切歌时探测缓存音质）和 `reloadWithNewQuality`（切音质）。文件不大，但解析
         * JSON 是纯 CPU 抖动，放在切歌/切音质的关键帧上就是一次掉帧。
         *
         * 现在索引只在"第一次访问"或显式 [refreshAudioIndex] 时读盘，之后都是查表。
         * 写入（[writeQualityIndexLocked]）成功后同步更新这份副本，因此不存在
         * "刚写完缓存、索引还是旧的"的窗口；写失败则丢掉副本，下次重新以文件为准。
         *
         * 线程安全：`@Volatile` + 不可变 Map 换引用，读取方不加锁；重建走
         * [qualityIndexCacheLock] 双重检查，避免多个线程同时读盘。
         */
        @Volatile
        private var qualityIndexCache: Map<String, Int>? = null

        private val qualityIndexCacheLock = Any()

        /**
         * 音频索引的代际号：任何一次失效（新缓存落地、删除过期缓存、切换存储根）都会自增。
         *
         * ### 为什么必须有它
         * [buildAudioIndex] 是一次真实的目录扫描（`/sdcard` 是 FUSE，冷缓存可达几十毫秒）。
         * 如果扫描期间发生了失效，这份快照就已经过期——把过期快照发布到 [audioIndex]，
         * 会把这个失效动作**吞掉**，新落地（或换根后）的文件在索引里根本不存在。
         *
         * 发布前比对代际号即可丢弃这类迟到的结果。同理，[findAudioFile] 的兜底重建
         * 与 [refreshAudioIndex] 的预热都走这套校验，因此"预热"与"运行期更新"不会互相覆盖。
         */
        private val audioIndexEpoch = AtomicLong(0L)

        /** 音质索引的代际号；语义与 [audioIndexEpoch] 相同。 */
        private val qualityIndexEpoch = AtomicLong(0L)

        /** 预热索引。放在 io 线程调，把首次扫描的代价挪出切歌路径。 */
        fun refreshAudioIndex() {
            // 扫描前记下代际：扫描期间若发生失效，这份结果就是过期的，不能发布。
            val epoch = audioIndexEpoch.get()
            val built = buildAudioIndex()
            if (epoch == audioIndexEpoch.get()) audioIndex = built

            // 音质索引一并预载：切音质路径要读它，不能等主线程第一次访问时才去读盘。
            // "未填则填"整体放在锁内判断，避免与后台下载刚发布的更新快照交错。
            synchronized(qualityIndexCacheLock) {
                if (qualityIndexCache == null) {
                    val epoch = qualityIndexEpoch.get()
                    val fromDisk = readQualityIndexFromDisk()
                    if (epoch == qualityIndexEpoch.get()) qualityIndexCache = fromDisk
                }
            }
        }

        /**
         * 使索引失效；下次 [findAudioFile] 触发一次重建。
         *
         * **切换存储根后必须调用**（见 `StoragePaths` 的根变更回调）：索引里存的是
         * `File` 绝对路径，换根后旧目录会被删除，而 `audioIndex != null` 会让重建分支
         * 永远进不去 —— 表现为整个进程生命周期内所有本地缓存"消失"。
         */
        fun invalidateAudioIndex() {
            audioIndexEpoch.incrementAndGet()
            audioIndex = null
        }

        /** 使音质索引的内存副本失效；下次读取重新解析 `quality_index.json`。 */
        fun invalidateQualityIndex() {
            qualityIndexEpoch.incrementAndGet()
            synchronized(qualityIndexCacheLock) { qualityIndexCache = null }
        }

        /** 发布新的音质索引快照。所有写入都必须经过这里，保证不会与预载交错。 */
        private fun publishQualityIndex(map: Map<String, Int>) {
            synchronized(qualityIndexCacheLock) { qualityIndexCache = map }
        }

        private fun readQualityIndexCached(): Map<String, Int> {
            qualityIndexCache?.let { return it }
            synchronized(qualityIndexCacheLock) {
                qualityIndexCache?.let { return it }
                // 读盘期间若发生失效（例如换存储根、后台下载重写索引），这份结果
                // 指向的可能是已被删除的旧根，不能发布进缓存；只返回给本次查询。
                val epoch = qualityIndexEpoch.get()
                return readQualityIndexFromDisk().also {
                    if (epoch == qualityIndexEpoch.get()) qualityIndexCache = it
                }
            }
        }

        private fun readQualityIndexFromDisk(): Map<String, Int> {
            val file = File(AppPaths.biliAudioCacheDir(), QUALITY_INDEX_FILE)
            if (!file.exists()) return emptyMap()
            return try {
                val obj = JSONObject(file.readText())
                val map = mutableMapOf<String, Int>()
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    map[key] = obj.optInt(key, -1)
                }
                map
            } catch (e: Exception) {
                AppLog.d(TAG, "读取音质索引失败，回退空表: ${e.message}")
                emptyMap()
            }
        }

        /**
         * 按原始文件名（去扩展名）查缓存音频。
         *
         * 命中判定多一次 `isFile`：兜住"用户用文件管理器把缓存删了"这类外部改动，
         * 索引过期的代价只是回到扫描一次，不会误播一个已经不存在的文件。
         */
        fun findAudioFile(name: String): File? {
            val target = AppPaths.sanitizeName(name)
            if (target.isEmpty()) return null
            val index = cachedAudioIndex()
            return index[target]?.takeIf { it.isFile }
        }

        /**
         * 取音频索引，未建立时在主线程同步建一次。
         *
         * 扫描期间若发生失效（[audioIndexEpoch] 变化），这份快照就是过期的，
         * **不发布**、直接返回它供本次查询使用，下次查询会重新扫描。
         */
        private fun cachedAudioIndex(): Map<String, File> {
            audioIndex?.let { return it }
            synchronized(this) {
                audioIndex?.let { return it }
                val epoch = audioIndexEpoch.get()
                val built = buildAudioIndex()
                if (epoch == audioIndexEpoch.get()) audioIndex = built
                return built
            }
        }

        private fun buildAudioIndex(): Map<String, File> {
            val files = listAudioFiles()
            val map = HashMap<String, File>(files.size)
            // 不用 HashMap.putIfAbsent（API 24+）：同名文件以先扫到的为准，
            // 显式 containsKey 判断在 API 21 上完全可用。
            files.forEach { file ->
                val name = nameOf(file)
                if (!map.containsKey(name)) map[name] = file
            }
            return map
        }

        fun audioFileName(baseName: String, extension: String): String =
            AppPaths.sanitizeName(baseName) + "." + extension.trimStart('.')
    }

    fun getCachedFilePath(musicBean: MusicBean): String? =
        findAudioFile(baseNameOf(musicBean))?.absolutePath

    fun startBackgroundCache(musicBean: MusicBean, context: Context, audioUrl: String) {
        if (!SpUtils.isAutoCacheEnabled(context)) return
        if (audioUrl.isEmpty() || !audioUrl.startsWith("http")) return
        val cachedPath = musicBean.localPath
        if (musicBean.isDownloaded && cachedPath != null && File(cachedPath).exists()) return
        synchronized(downloadingKeys) {
            if (!downloadingKeys.add(musicBean.musicName)) return
        }

        val isBili = musicBean.isBilibili
        val dir = if (isBili) AppPaths.biliAudioCacheDir() else AppPaths.audioCacheDir()
        if (!dir.exists()) dir.mkdirs()

        val baseName = baseNameOf(musicBean)
        val notifyName = DataFileUtils.getDisplayName(musicBean.musicName)
            .ifEmpty { baseName }
        val notifyId = DownloadNotifier.notifyId(musicBean.musicName)
        DownloadNotifier.ensureChannel(context)
        DownloadService.begin(context)
        DownloadNotifier.showProgress(
            context,
            notifyId,
            DownloadService.title(context),
            notifyName,
            0
        )

        AppExecutors.io.execute {
            try {
                val qualityId = if (isBili) {
                    BiliAudioQuality.fromSetting(SpUtils.getBiliAudioQuality(context)).id
                } else 0
                val existing = findAudioFile(baseName)?.takeIf { it.parentFile == dir }
                val extension = existing?.name?.substringAfterLast('.')
                    ?: audioExtension(audioUrl, isBili)
                val finalFile = File(dir, audioFileName(baseName, extension))

                if (finalFile.exists() && !needsRedownload(finalFile, isBili, qualityId)) {
                    musicBean.localPath = finalFile.absolutePath
                    DownloadNotifier.cancel(context, notifyId)
                    downloadCoverIfNeeded(musicBean)
                    return@execute
                }

                val tempFile = File(dir, finalFile.name + "." + System.nanoTime() + ".tmp")
                val ok = downloadToFile(context, audioUrl, tempFile, notifyId, notifyName)
                if (!ok) {
                    tempFile.delete()
                    DownloadNotifier.cancel(context, notifyId)
                    return@execute
                }

                val backup = if (finalFile.exists()) File(dir, finalFile.name + ".bak") else null
                backup?.let { b ->
                    if (b.exists()) b.delete()
                    finalFile.renameTo(b)
                }
                val renamed = tempFile.renameTo(finalFile)
                if (renamed) {
                    backup?.delete()
                    if (isBili) writeQuality(finalFile, qualityId)
                    musicBean.localPath = finalFile.absolutePath
                    // 目录里多了一个文件，索引必须失效，否则切歌时查不到这份新缓存。
                    invalidateAudioIndex()
                    DownloadNotifier.finish(
                        context,
                        musicBean.musicName,
                        LanguageUtils.getString(context, R.string.download_complete),
                        finalFile.name
                    )
                } else {
                    AppLog.d(TAG, "缓存文件重命名失败，恢复旧文件")
                    tempFile.delete()
                    backup?.let { b -> if (b.exists()) b.renameTo(finalFile) }
                    DownloadNotifier.cancel(context, notifyId)
                }
                downloadCoverIfNeeded(musicBean)
            } catch (e: Exception) {
                AppLog.d(TAG, "缓存下载失败: ${e.message}")
                DownloadNotifier.cancel(context, notifyId)
            } finally {
                synchronized(downloadingKeys) {
                    downloadingKeys.remove(musicBean.musicName)
                }
                DownloadService.end(context)
            }
        }
    }

    private fun needsRedownload(file: File, isBili: Boolean, qualityId: Int): Boolean {
        if (!isBili) return false
        val recorded = readQualityIndexCached()[file.name] ?: return false
        return recorded != qualityId
    }

    private fun downloadToFile(
        context: Context,
        url: String,
        tempFile: File,
        notifyId: Int,
        displayName: String
    ): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.requestMethod = "GET"
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
            )
            conn.setRequestProperty("Accept", "*/*")
            if (BiliApiHelper.needsBiliHeaders(url)) {
                conn.setRequestProperty("Referer", "https://www.bilibili.com/")
                conn.setRequestProperty("Origin", "https://www.bilibili.com")
            }

            if (conn.responseCode != 200) return false

            val totalLength = conn.contentLength.toLong()
            var downloaded = 0L
            var lastPercent = 0
            var lastEmitAt = 0L
            conn.inputStream.use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var len: Int
                    while (input.read(buffer).also { len = it } != -1) {
                        output.write(buffer, 0, len)
                        downloaded += len
                        val progress = DownloadProgress.percent(downloaded, totalLength, lastPercent)
                        val now = System.currentTimeMillis()
                        if (DownloadProgress.shouldEmit(progress, lastPercent, now, lastEmitAt)) {
                            lastPercent = progress
                            lastEmitAt = now
                            DownloadNotifier.showProgress(
                                context,
                                notifyId,
                                DownloadService.title(context),
                                "$displayName $progress%",
                                progress
                            )
                        }
                    }
                }
            }
            true
        } catch (e: Exception) {
            AppLog.d(TAG, "音频下载失败: ${e.message}")
            false
        } finally {
            bestEffort { conn?.disconnect() }
        }
    }

    private fun downloadCoverIfNeeded(musicBean: MusicBean) {
        if (!musicBean.isBilibili) return

        val bvid = musicBean.bvid?.takeIf { it.isNotEmpty() }
        if (bvid == null && musicBean.coverUrl.isNullOrEmpty()) return
        val baseName = baseNameOf(musicBean)

        val cachedCover = musicBean.coverUrl?.takeIf { it.isNotEmpty() }
        val remoteCover = cachedCover
            ?: bvid?.let { BiliSearchHelper.getVideoDetail(it)?.coverUrl }.orEmpty()
        val coverUrl = BiliCoverLoader.highestQualityUrl(remoteCover)
        if (coverUrl.isEmpty()) return

        val dir = AppPaths.biliCoverDir()
        if (!dir.exists()) dir.mkdirs()
        val target = File(dir, audioFileName(baseName, coverExtension(coverUrl)))
        if (target.exists() && target.length() > 0) return

        val tempFile = File(dir, target.name + ".tmp")
        val ok = try {
            val conn = URL(coverUrl).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 15000
                conn.readTimeout = 20000
                conn.setRequestProperty("Referer", "https://www.bilibili.com/")
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                if (conn.responseCode == 200) {
                    conn.inputStream.use { input ->
                        FileOutputStream(tempFile).use { output -> input.copyTo(output) }
                    }
                    true
                } else false
            } finally {
                bestEffort { conn.disconnect() }
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "下载封面失败: ${e.message}")
            false
        }
        if (ok && tempFile.length() > 0) {
            if (target.exists()) target.delete()
            if (tempFile.renameTo(target)) {

                BiliCoverLoader.invalidateCoverIndex()
            } else {
                tempFile.delete()
            }
        } else {
            tempFile.delete()
        }
    }

    fun biliCacheQualityMismatch(musicBean: MusicBean, qualityId: Int): Boolean {
        val file = findAudioFile(baseNameOf(musicBean)) ?: return false
        if (!isBiliAudioFile(file)) return false
        // 这份调用在切歌路径上（PlaybackResolver.refreshCacheQuality），属于主线程，
        // 所以只查内存副本、绝不在这里读盘。索引由 MusicPlayerService.onCreate 里的
        // CacheManager.refreshAudioIndex() 在 io 线程预载；万一还没预热完（极窄的启动竞态），
        // 按"无音质不一致"处理——只是这一次不触发后台补缓存，不影响播放。
        val index = qualityIndexCache ?: return false
        return index[file.name] != qualityId
    }

    /**
     * 删掉"音质不匹配的 B 站缓存"，并顺带判断要不要重新解析地址。
     *
     * 这是切音质路径上的清理动作（[com.tilixibiesi.service.playback.PlaybackResolver.reloadWithNewQuality]
     * 调用）：读 `quality_index.json`、`File.delete()`、重写索引，全是磁盘 IO。
     * 改造前它整段在主线程同步执行，切音质那一下必然掉帧。现在整段丢给
     * [AppExecutors.io]，结果回主线程回调。
     *
     * @param onDone 在**主线程**回调。参数为 true 表示"当前缓存不可用，需要重新解析
     * 播放地址"（原来的返回值语义是 removed，这里把调用方紧接着做的
     * `getCachedFilePath() == null` 也一并算进来，避免主线程再碰一次磁盘）：
     * ```
     * val needReResolve = removeOutdatedBiliCacheBlocking(bean, qualityId) ||
     *     getCachedFilePath(bean) == null
     * ```
     */
    fun removeOutdatedBiliCache(musicBean: MusicBean, qualityId: Int, onDone: (Boolean) -> Unit) {
        AppExecutors.io.execute {
            val needReResolve = try {
                removeOutdatedBiliCacheBlocking(musicBean, qualityId) ||
                    getCachedFilePath(musicBean) == null
            } catch (e: Exception) {
                AppLog.d(TAG, "清理过期缓存失败，按需要重解析处理: ${e.message}")
                true
            }
            mainHandler.post { onDone(needReResolve) }
        }
    }

    /**
     * [removeOutdatedBiliCache] 的同步实现，**只允许在 io 线程调用**。
     *
     * 返回 true 表示确实删掉了一份音质不匹配的缓存。
     */
    private fun removeOutdatedBiliCacheBlocking(musicBean: MusicBean, qualityId: Int): Boolean {
        val file = findAudioFile(baseNameOf(musicBean)) ?: return false
        if (!isBiliAudioFile(file)) return false
        synchronized(qualityIndexLock) {
            val recorded = readQualityIndexCached()[file.name] ?: return false
            if (recorded == qualityId) return false
            if (!file.delete()) return false
            // 目录里少了一个文件：索引里还留着它，下次切歌会命中一个不存在的路径。
            invalidateAudioIndex()
            writeQualityIndexLocked(readQualityIndexCached().toMutableMap().apply { remove(file.name) })
        }
        return true
    }

    private fun writeQuality(file: File, qualityId: Int) {

        synchronized(qualityIndexLock) {
            val map = readQualityIndexCached().toMutableMap()
            map[file.name] = qualityId
            writeQualityIndexLocked(map)
        }
    }

    private fun writeQualityIndexLocked(map: Map<String, Int>) {
        try {
            val indexFile = File(AppPaths.biliAudioCacheDir(), QUALITY_INDEX_FILE)
            indexFile.parentFile?.mkdirs()
            val obj = JSONObject()
            map.forEach { (name, id) -> obj.put(name, id) }
            if (AtomicFileWriter.writeText(indexFile, obj.toString())) {
                // 写成功才让内存副本跟进；失败的话保留旧副本也没意义，直接失效重读。
                publishQualityIndex(map)
            } else {
                invalidateQualityIndex()
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "音质索引写入失败: ${e.message}")
            invalidateQualityIndex()
        }
    }

    private fun audioExtension(url: String, isBili: Boolean): String {
        val path = url.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('.', "").lowercase()
        if (isBili) return if (ext == "mp4") "mp4" else "m4a"
        return if (ext in AUDIO_EXTENSIONS) ext else "mp3"
    }

    private fun coverExtension(url: String): String {
        val path = url.substringBefore('?').substringBefore('#')
        val ext = path.substringAfterLast('.', "").lowercase()
        return when (ext) {
            "png", "webp", "gif", "jpeg", "jpg" -> if (ext == "jpeg") "jpg" else ext
            else -> "jpg"
        }
    }

    private val qualityIndexLock = Any()

    /** 回主线程用的 handler：异步清理完成后要把结果交给调用方（播放解析在主线程）。 */
    private val mainHandler = Handler(Looper.getMainLooper())
}
