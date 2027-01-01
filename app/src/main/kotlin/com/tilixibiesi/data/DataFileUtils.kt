package com.tilixibiesi.data

import com.tilixibiesi.R
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.model.PlaylistBean
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import org.json.JSONArray
import org.json.JSONObject

import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper

import java.io.*

/**
 * Appdata 目录下业务数据（歌曲列表、歌单、删除记录、重命名映射、屏蔽词）的读写门面。
 * 文件在用户可见目录，可被手工编辑/备份：写入统一走 [AtomicFileWriter]，读取一律容错；
 * 文件名去后缀与重命名映射统一由 `getDisplayName` 系列方法处理。
 */
object DataFileUtils {

    private const val TAG = "DataFileUtils"
    private val AUDIO_SUFFIXES: Set<String> = hashSetOf(
        ".mp3", ".wav", ".flac", ".aac", ".ogg", ".m4a", ".opus", ".wma"
    )

    private const val APPDATA_REL = AppPaths.APPDATA_REL
    private const val MUSIC_FILE_REL = "music.txt"
    private const val PLAYLIST_FILE_REL = "$APPDATA_REL/Playlist.txt"
    private const val DELETE_FILE_REL = "$APPDATA_REL/Delete.txt"
    private const val RENAME_FILE_REL = "$APPDATA_REL/change.txt"
    private const val BLOCKED_WORDS_FILE_REL = "$APPDATA_REL/blocked_words.txt"

    private fun relRead(rel: String): File = StoragePaths.resolveRead(rel)

    /** 写入路径只拼接，不建目录：由 [AtomicFileWriter] 按需创建（[saveDeletedMusicName] 的追加写除外）。 */
    private fun relWrite(rel: String): File = StoragePaths.resolveWrite(rel)

    /**
     * 重命名表的不可变快照：所有索引合在一个对象里，一次 `@Volatile` 换引用即整体生效。
     * 由 [initRenameMap] 预热、[saveRenameEntry] / [removeRenameEntry] 复制-改-换引用更新；
     * 读方 [getDisplayName] 不加锁，两份索引必然同代次。
     */
    private class RenameSnapshot(
        val byRawName: Map<String, String>,
        val bySanitizedName: Map<String, String>
    ) {
        companion object {
            val EMPTY = RenameSnapshot(emptyMap(), emptyMap())
        }
    }

    @Volatile
    private var renameSnapshot: RenameSnapshot = RenameSnapshot.EMPTY

    /** 重命名表代际号：运行期修改时自增，[initRenameMap] 发布前比对以丢弃过期的读盘结果。 */
    private val renameEpoch = java.util.concurrent.atomic.AtomicLong(0L)

    /** 串行化「改内存快照 + 写盘」；[renameEpoch] 只用于给预热结果判代次。 */
    private val renameLock = Any()

    fun initRenameMap() {
        val epoch = renameEpoch.get()
        val byRaw = HashMap<String, String>()
        val byFileName = HashMap<String, String>()
        val file = relRead(RENAME_FILE_REL)
        if (file.exists()) {
            try {
                BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { reader ->
                    reader.lineSequence()
                        .map { it.trim() }
                        .filter { it.isNotEmpty() }
                        .forEach { line ->
                            val idx = line.indexOf('=')
                            if (idx > 0 && idx < line.length - 1) {
                                val original = line.substring(0, idx).trim()
                                val newName = line.substring(idx + 1).trim()
                                if (original.isNotEmpty() && newName.isNotEmpty()) {
                                    byRaw[original] = newName
                                    byFileName[fileNameKey(original)] = newName
                                }
                            }
                        }
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "初始化重命名映射失败: ${e.message}")
            }
        }
        if (epoch != renameEpoch.get()) {
            AppLog.d(TAG, "重命名表读盘期间发生修改，放弃本次预热结果")
            return
        }
        renameSnapshot = RenameSnapshot(byRaw, byFileName)
    }

    private fun fileNameKey(name: String): String =
        AppPaths.sanitizeName(stripAudioExtension(name))

    fun getDisplayName(rawName: String?): String {
        if (rawName == null) return ""
        val snapshot = renameSnapshot
        snapshot.byRawName[rawName]?.let { return it }
        val stripped = stripAudioExtension(rawName)
        snapshot.byRawName[stripped]?.let { return it }
        snapshot.bySanitizedName[AppPaths.sanitizeName(stripped)]?.let { return it }
        return stripped
    }

    fun stripAudioExtension(rawName: String?): String {
        if (rawName == null) return ""
        val dot = rawName.lastIndexOf('.')
        if (dot < 0) return rawName
        val ext = rawName.substring(dot).lowercase()
        return if (ext in AUDIO_SUFFIXES) rawName.substring(0, dot) else rawName
    }

    /** [queriedName] 可能是展示名或原始名（持久化历史数据里存过原始名），两者都需匹配。 */
    fun matchesName(rawName: String, queriedName: String): Boolean =
        rawName == queriedName || getDisplayName(rawName) == queriedName

    fun saveRenameEntry(originalName: String?, newDisplayName: String?) {
        if (originalName == null || newDisplayName == null) return
        synchronized(renameLock) {
            renameEpoch.incrementAndGet()
            val current = renameSnapshot
            renameSnapshot = RenameSnapshot(
                HashMap(current.byRawName).apply { put(originalName, newDisplayName) },
                HashMap(current.bySanitizedName).apply {
                    put(fileNameKey(originalName), newDisplayName)
                }
            )
        }
        try {
            writeRenameFile()
        } catch (e: Exception) {
            AppLog.d(TAG, "保存重命名映射失败: ${e.message}")
        }
    }

    fun removeRenameEntry(originalName: String): Boolean {
        val key = fileNameKey(originalName)
        val removed: Boolean
        synchronized(renameLock) {
            val current = renameSnapshot
            removed = current.byRawName.containsKey(originalName)
            if (removed) {
                renameEpoch.incrementAndGet()
                renameSnapshot = RenameSnapshot(
                    HashMap(current.byRawName).apply { remove(originalName) },
                    HashMap(current.bySanitizedName).apply { remove(key) }
                )
            }
        }
        if (removed) {
            try {
                writeRenameFile()
            } catch (e: Exception) {
                AppLog.d(TAG, "删除重命名映射失败: ${e.message}")
            }
        }
        return removed
    }

    /** 把当前快照整表写回 `change.txt`；[renameLock] 保证并发重命名按序落盘，与内存一致。 */
    private fun writeRenameFile() {
        synchronized(renameLock) {
            val sb = StringBuilder()
            renameSnapshot.byRawName.forEach { (k, v) -> sb.append(k).append('=').append(v).append('\n') }
            AtomicFileWriter.writeText(relWrite(RENAME_FILE_REL), sb.toString())
        }
    }

    fun loadDeletedMusicNames(): HashSet<String> {
        val deleted = HashSet<String>()
        try {
            val file = relRead(DELETE_FILE_REL)
            if (!file.exists()) return deleted
            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { reader ->
                reader.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .forEach { deleted.add(it) }
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "读取删除名单失败: ${e.message}")
        }
        return deleted
    }

    fun saveDeletedMusicName(musicName: String) {
        try {
            val dir = relWrite(APPDATA_REL)
            if (!dir.exists()) dir.mkdirs()
            OutputStreamWriter(FileOutputStream(relWrite(DELETE_FILE_REL), true), Charsets.UTF_8).use { writer ->
                writer.write("$musicName\n")
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "写入删除名单失败: ${e.message}")
        }
    }

    fun saveDeletedMusicNameSafe(musicName: String, context: Context): Boolean {
        for (keyword in ProtectedWords.KEYWORDS) {
            if (musicName.contains(keyword)) {
                Handler(Looper.getMainLooper()).post {
                    AlertDialog.Builder(context)
                        .setTitle(LanguageUtils.getString(context, R.string.delete_restricted_title))
                        .setMessage(LanguageUtils.getString(context, R.string.delete_restricted_message, musicName))
                        .setPositiveButton(LanguageUtils.getString(context, R.string.btn_ok), null)
                        .setNegativeButton(LanguageUtils.getString(context, R.string.btn_ok), null)
                        .create()
                        .apply {
                            setCanceledOnTouchOutside(false)
                            show()
                        }
                }
                return false
            }
        }
        saveDeletedMusicName(musicName)
        return true
    }

    /**
     * 主界面歌曲列表的唯一落盘入口（[MUSIC_FILE_REL]）；其它模块不要另建写入通路。
     * @param allowEmpty 默认 false，防止数据源暂时为空时覆盖用户歌曲库；仅用户主动清空传 true。
     * @return 是否写入成功；被跳过的空列表也算成功。
     */
    fun saveMusicList(list: List<MusicBean>, allowEmpty: Boolean = false): Boolean {
        if (list.isEmpty() && !allowEmpty) {
            AppLog.d(TAG, "拒绝用空列表覆盖歌曲列表（如确需清空请传 allowEmpty = true）")
            return true
        }
        return try {
            val arr = JSONArray()
            for (bean in list) {
                arr.put(musicBeanToJson(bean))
            }
            AtomicFileWriter.writeText(relWrite(MUSIC_FILE_REL), arr.toString())
        } catch (e: Exception) {
            AppLog.d(TAG, "保存歌曲列表失败: ${e.message}")
            false
        }
    }

    /** 解析失败时把文件改名 `.bad` 留档（见 [backupCorruptFile]），避免被后续 [saveMusicList] 覆盖。 */
    fun loadMusicList(): List<MusicBean> {
        val list = mutableListOf<MusicBean>()
        try {
            val file = relRead(MUSIC_FILE_REL)
            if (file.isFile) {
                val jsonStr = BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).readText()
                val arr = JSONArray(jsonStr)
                for (obj in arr.requireObjects()) {
                    list.add(jsonToMusicBean(obj))
                }
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "读取歌曲列表失败: ${e.message}")
            backupCorruptFile(relRead(MUSIC_FILE_REL))
        }
        return list
    }

    /** 把损坏的数据文件改名留档，避免被后续写入覆盖。 */
    private fun backupCorruptFile(file: File) {
        if (!file.isFile) return
        runCatching {
            val backup = File(file.parentFile, file.name + ".bad")
            if (backup.exists()) backup.delete()
            file.renameTo(backup)
        }.onFailure { AppLog.d(TAG, "备份损坏文件失败: ${it.message}") }
    }

    fun savePlaylists(playlists: List<PlaylistBean>) {
        try {
            val arr = JSONArray()
            for (pl in playlists) {
                arr.put(playlistToJson(pl))
            }
            AtomicFileWriter.writeText(relWrite(PLAYLIST_FILE_REL), arr.toString())
        } catch (e: Exception) {
            AppLog.d(TAG, "保存歌单失败: ${e.message}")
        }
    }

    private fun playlistToJson(pl: PlaylistBean): JSONObject {
        val obj = JSONObject()
        obj.put("id", pl.id)
        obj.put("name", pl.name)
        val musicArr = JSONArray()
        for (m in pl.musicList) {
            musicArr.put(musicBeanToJson(m))
        }
        obj.put("musicList", musicArr)
        val subArr = JSONArray()
        for (sub in pl.subPlaylists) {
            subArr.put(playlistToJson(sub))
        }
        obj.put("subPlaylists", subArr)
        return obj
    }

    /**
     * 读取歌单；解析失败时改名 `Playlist.txt.bad` 留档并返回空列表，避免 [PlaylistManager] 读改写时清空用户歌单。
     */
    fun loadPlaylists(): List<PlaylistBean> {
        val list = mutableListOf<PlaylistBean>()
        try {
            val file = relRead(PLAYLIST_FILE_REL)
            if (!file.exists()) return list
            val jsonStr = BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).readText()
            val arr = JSONArray(jsonStr)
            for (plObj in arr.requireObjects()) {
                list.add(jsonToPlaylist(plObj))
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "读取歌单失败: ${e.message}")
            backupCorruptFile(relRead(PLAYLIST_FILE_REL))
        }
        return list
    }

    private fun jsonToPlaylist(obj: JSONObject): PlaylistBean {
        val pl = PlaylistBean(obj.getString("id"), obj.getString("name"))
        for (m in obj.getJSONArray("musicList").requireObjects()) {
            pl.musicList.add(jsonToMusicBean(m))
        }
        if (obj.has("subPlaylists")) {
            for (subObj in obj.getJSONArray("subPlaylists").requireObjects()) {
                pl.subPlaylists.add(jsonToPlaylist(subObj))
            }
        }
        return pl
    }

    private fun musicBeanToJson(bean: MusicBean): JSONObject = JSONObject().apply {
        put("musicName", bean.musicName)
        put("musicUrl", if (bean.isBilibili) "" else bean.musicUrl)
        put("localPath", bean.localPath ?: "")
        put("isDownloaded", bean.isDownloaded)
        put("isBilibili", bean.isBilibili)
        put("bvid", bean.bvid ?: "")
        put("author", bean.author ?: "")
        put("duration", bean.duration)
        put("coverUrl", bean.coverUrl ?: "")
    }

    private fun jsonToMusicBean(obj: JSONObject): MusicBean =
        MusicBean(obj.getString("musicName"), obj.getString("musicUrl")).apply {
            localPath = obj.strOrNull("localPath")
            isDownloaded = obj.optBoolean("isDownloaded", false)
            isBilibili = obj.optBoolean("isBilibili", false)
            bvid = obj.strOrNull("bvid")
            author = obj.strOrNull("author")
            duration = obj.optInt("duration", 0)
            coverUrl = obj.strOrNull("coverUrl")
        }

    /**
     * 屏蔽词的进程内 `@Volatile` 不可变快照（同 [renameSnapshot] 的换引用方式），供过滤热路径免读盘。
     * 按 [blockedWordsCacheRoot] 记忆存储根，换根自动重读；[loadBlockedWords] 返回副本，调用方可直接修改。
     * 修改一律经 [saveBlockedWords]（[addBlockedWord] / [removeBlockedWord] 委托它），
     * 外部改动用 [invalidateBlockedWords] 手动刷新。
     */
    @Volatile
    private var blockedWordsCache: Set<String>? = null

    /** 缓存是从哪个存储根读出来的；换根后自动重读。 */
    @Volatile
    private var blockedWordsCacheRoot: String? = null

    private val blockedWordsLock = Any()

    fun loadBlockedWords(): HashSet<String> {
        val cached = blockedWordsCache
        if (cached != null && blockedWordsCacheRoot == StoragePaths.root()) return HashSet(cached)
        val loaded = synchronized(blockedWordsLock) {
            val rootNow = StoragePaths.root()
            blockedWordsCache
                ?.takeIf { blockedWordsCacheRoot == rootNow }
                ?: readBlockedWordsFromDisk().also {
                    blockedWordsCache = it
                    blockedWordsCacheRoot = rootNow
                }
        }
        return HashSet(loaded)
    }

    private fun readBlockedWordsFromDisk(): Set<String> {
        val words = HashSet<String>()
        try {
            val file = relRead(BLOCKED_WORDS_FILE_REL)
            if (!file.exists()) return words
            BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).use { reader ->
                reader.lineSequence()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .forEach { words.add(it) }
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "读取屏蔽词失败: ${e.message}")
        }
        return words
    }

    /** 外部直接编辑 `blocked_words.txt` 后手动失效缓存。 */
    fun invalidateBlockedWords() {
        blockedWordsCache = null
        blockedWordsCacheRoot = null
    }

    fun saveBlockedWords(words: Collection<String>) {
        val snapshot = words.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val written = try {
            val sb = StringBuilder()
            snapshot.forEach { sb.append(it).append('\n') }
            AtomicFileWriter.writeText(relWrite(BLOCKED_WORDS_FILE_REL), sb.toString())
        } catch (e: Exception) {
            AppLog.d(TAG, "保存屏蔽词失败: ${e.message}")
            false
        }
        if (written) {
            blockedWordsCache = snapshot
            blockedWordsCacheRoot = StoragePaths.root()
        } else {
            invalidateBlockedWords()
        }
    }

    fun addBlockedWord(word: String) {
        val words = loadBlockedWords()
        words.add(word.trim())
        saveBlockedWords(words)
    }

    fun removeBlockedWord(word: String) {
        val words = loadBlockedWords()
        words.remove(word.trim())
        saveBlockedWords(words)
    }

    fun isBlocked(bean: MusicBean, blockedWords: Set<String>): Boolean {
        if (blockedWords.isEmpty()) return false
        return blockedWords.any { word -> bean.musicName.contains(word, ignoreCase = true) }
    }

    fun isBlocked(bean: MusicBean): Boolean = isBlocked(bean, loadBlockedWords())

    fun filterBlocked(list: List<MusicBean>, blockedWords: Set<String>): List<MusicBean> {
        if (blockedWords.isEmpty()) return list
        return list.filterNot { isBlocked(it, blockedWords) }
    }

    fun removeBlocked(list: MutableList<MusicBean>, blockedWords: Set<String>) {
        if (blockedWords.isEmpty()) return
        list.removeAll { isBlocked(it, blockedWords) }
    }

    fun removeDeleted(list: MutableList<MusicBean>, deletedNames: Set<String>) {
        if (deletedNames.isEmpty()) return
        list.removeAll { deletedNames.contains(it.musicName) }
    }

    fun removeInvisible(list: MutableList<MusicBean>) {
        removeDeleted(list, loadDeletedMusicNames())
        removeBlocked(list, loadBlockedWords())
    }
}
