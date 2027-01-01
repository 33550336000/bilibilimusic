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

        /**
         * 音频缓存的内存索引：`baseName -> File`，供切歌路径 [findAudioFile] 免目录扫描。
         * `@Volatile` 持有不可变 Map，双重检查锁重建，任意线程可读；命中后多做一次 `isFile`
         * 兜住用户外部删除，过期代价仅是一次重扫。失效集中在写入新缓存、删除过期缓存与 [invalidateAudioIndex]。
         */
        @Volatile
        private var audioIndex: Map<String, File>? = null

        /**
         * `quality_index.json` 的进程内副本：`缓存文件名 -> 音质 id`，供主线程切歌/切音质免读盘解析 JSON。
         * `@Volatile` 不可变 Map 换引用，重建走 [qualityIndexCacheLock] 双重检查；
         * 写入经 [writeQualityIndexLocked] 成功后同步更新副本，失败则 [invalidateQualityIndex]。
         */
        @Volatile
        private var qualityIndexCache: Map<String, Int>? = null

        private val qualityIndexCacheLock = Any()

        /** 音频索引代际号：失效时自增，[buildAudioIndex] 扫描期间若发生失效则丢弃过期快照。 */
        private val audioIndexEpoch = AtomicLong(0L)

        /** 音质索引代际号；语义同 [audioIndexEpoch]。 */
        private val qualityIndexEpoch = AtomicLong(0L)

        /** 预热索引；由 io 线程调用，把首次扫描挪出切歌路径。 */
        fun refreshAudioIndex() {
            val epoch = audioIndexEpoch.get()
            val built = buildAudioIndex()
            if (epoch == audioIndexEpoch.get()) audioIndex = built

            synchronized(qualityIndexCacheLock) {
                if (qualityIndexCache == null) {
                    val epoch = qualityIndexEpoch.get()
                    val fromDisk = readQualityIndexFromDisk()
                    if (epoch == qualityIndexEpoch.get()) qualityIndexCache = fromDisk
                }
            }
        }

        /**
         * 使音频索引失效，下次 [findAudioFile] 重建；**切换存储根后必须调用**
         * （见 `StoragePaths` 根变更回调），否则索引中的绝对 `File` 路径在换根后全失效。
         */
        fun invalidateAudioIndex() {
            audioIndexEpoch.incrementAndGet()
            audioIndex = null
        }

        /** 使音质索引内存副本失效；下次读取重新解析 `quality_index.json`。 */
        fun invalidateQualityIndex() {
            qualityIndexEpoch.incrementAndGet()
            synchronized(qualityIndexCacheLock) { qualityIndexCache = null }
        }

        /** 发布新的音质索引快照；所有写入须经此，避免与预载交错。 */
        private fun publishQualityIndex(map: Map<String, Int>) {
            synchronized(qualityIndexCacheLock) { qualityIndexCache = map }
        }

        private fun readQualityIndexCached(): Map<String, Int> {
            qualityIndexCache?.let { return it }
            synchronized(qualityIndexCacheLock) {
                qualityIndexCache?.let { return it }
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

        /** 按原始文件名（去扩展名）查缓存音频；命中后校验 `isFile` 兜住外部删除。 */
        fun findAudioFile(name: String): File? {
            val target = AppPaths.sanitizeName(name)
            if (target.isEmpty()) return null
            val index = cachedAudioIndex()
            return index[target]?.takeIf { it.isFile }
        }

        /** 取音频索引，未建立时同步建一次；扫描期间若发生失效则不发布过期快照。 */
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
        val index = qualityIndexCache ?: return false
        return index[file.name] != qualityId
    }

    /**
     * 在 io 线程删除音质不匹配的 B 站缓存，并在**主线程**回调 [onDone]。
     * 由 `PlaybackResolver.reloadWithNewQuality` 调用；参数表示「当前缓存不可用，需重新解析播放地址」
     * （含 `getCachedFilePath() == null` 的情形，避免主线程再碰磁盘）。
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

    /** [removeOutdatedBiliCache] 的同步实现，只允许在 io 线程调用；返回是否删掉了音质不匹配的缓存。 */
    private fun removeOutdatedBiliCacheBlocking(musicBean: MusicBean, qualityId: Int): Boolean {
        val file = findAudioFile(baseNameOf(musicBean)) ?: return false
        if (!isBiliAudioFile(file)) return false
        synchronized(qualityIndexLock) {
            val recorded = readQualityIndexCached()[file.name] ?: return false
            if (recorded == qualityId) return false
            if (!file.delete()) return false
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

    /** 回主线程用的 handler：异步清理结果交给调用方（播放解析在主线程）。 */
    private val mainHandler = Handler(Looper.getMainLooper())
}
