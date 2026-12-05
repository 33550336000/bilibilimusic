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
 * Appdata 目录下各类业务数据的读写门面：歌曲列表、歌单、删除记录、重命名映射、屏蔽词。
 *
 * 这些数据都直接落在用户可见的 Appdata 目录下的 txt 文件里（不是 App 私有目录），用户可以
 * 手动编辑或备份。因此：
 * - 写文件统一走 [AtomicFileWriter]，避免写一半断电留下坏文件
 * - 读文件全部容错，解析失败就返回空集合，不让 App 起不来
 * - 文件名相关的逻辑（去后缀、重命名映射）集中在 `getDisplayName` 系列方法，
 *   其它地方不要自己 `substringBeforeLast('.')`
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

    private fun relWrite(rel: String): File =
        StoragePaths.resolveWrite(rel).apply { parentFile?.mkdirs() }

    private val renameMap = mutableMapOf<String, String>()

    private val renameMapByFileName = mutableMapOf<String, String>()

    fun initRenameMap() {
        renameMap.clear()
        renameMapByFileName.clear()
        val file = relRead(RENAME_FILE_REL)
        if (!file.exists()) return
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
                                renameMap[original] = newName
                                renameMapByFileName[fileNameKey(original)] = newName
                            }
                        }
                    }
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "初始化重命名映射失败: ${e.message}")
        }
    }

    private fun fileNameKey(name: String): String =
        AppPaths.sanitizeName(stripAudioExtension(name))

    fun getDisplayName(rawName: String?): String {
        if (rawName == null) return ""
        renameMap[rawName]?.let { return it }
        val stripped = stripAudioExtension(rawName)
        renameMap[stripped]?.let { return it }
        renameMapByFileName[AppPaths.sanitizeName(stripped)]?.let { return it }
        return stripped
    }

    fun stripAudioExtension(rawName: String?): String {
        if (rawName == null) return ""
        val dot = rawName.lastIndexOf('.')
        if (dot < 0) return rawName
        val ext = rawName.substring(dot).lowercase()
        return if (ext in AUDIO_SUFFIXES) rawName.substring(0, dot) else rawName
    }

    fun saveRenameEntry(originalName: String?, newDisplayName: String?) {
        if (originalName == null || newDisplayName == null) return
        renameMap[originalName] = newDisplayName
        renameMapByFileName[fileNameKey(originalName)] = newDisplayName
        try {
            val dir = relWrite(APPDATA_REL)
            if (!dir.exists()) dir.mkdirs()
            writeRenameFile()
        } catch (e: Exception) {
            AppLog.d(TAG, "保存重命名映射失败: ${e.message}")
        }
    }

    fun removeRenameEntry(originalName: String): Boolean {
        val removed = renameMap.remove(originalName) != null
        renameMapByFileName.remove(fileNameKey(originalName))
        if (removed) {
            try {
                val dir = relWrite(APPDATA_REL)
                if (!dir.exists()) dir.mkdirs()
                writeRenameFile()
            } catch (e: Exception) {
                AppLog.d(TAG, "读取重命名映射失败: ${e.message}")
            }
        }
        return removed
    }

    private fun writeRenameFile() {
        val sb = StringBuilder()
        renameMap.forEach { (k, v) -> sb.append(k).append('=').append(v).append('\n') }
        AtomicFileWriter.writeText(relWrite(RENAME_FILE_REL), sb.toString())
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
     * 主界面的歌曲列表只以本方法落盘（[MUSIC_FILE_REL]）。
     *
     * 历史上有第二条通路 `SpUtils.saveMusicList`，它把列表塞进偏好设置文件、而且
     * 只保存 5 个字段（丢 bvid / author / coverUrl / duration），于是同一个列表出现
     * "UI 读到的是全字段、播放服务读到的是残字段"的分裂。现在 SpUtils 一侧已经删除，
     * 需要修改列表的代码请只调用本方法写入。
     *
     * @param allowEmpty 是否允许写入空列表。
     *
     * **默认不允许**：空列表绝大多数是"数据源暂时为空"而不是"用户清空了歌曲库"
     * （例如 B 站音乐区里的条目全部 `isBilibili = true`，过滤后必然为空）。
     * 一旦写进 `[]`，就等于把用户的整个歌曲库覆盖掉，而且 mtime 会刷新，
     * 主界面还会把它当成有效缓存。确实需要清空时（用户主动清空）显式传 true。
     *
     * @return 是否真的写入了文件；被跳过的空列表也算成功（没有破坏任何数据）。
     */
    fun saveMusicList(list: List<MusicBean>, allowEmpty: Boolean = false): Boolean {
        if (list.isEmpty() && !allowEmpty) {
            AppLog.d(TAG, "拒绝用空列表覆盖歌曲列表（如确需清空请传 allowEmpty = true）")
            return true
        }
        return try {
            val dir = relWrite(APPDATA_REL)
            if (!dir.exists()) dir.mkdirs()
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

    /**
     * 读取主界面歌曲列表。
     *
     * 解析失败时**不**返回空列表：文件会被改名成 `music.txt.bad` 留档，
     * 然后按"没有歌曲列表"处理。否则下一次 [saveMusicList] 会把用户
     * 还能人工抢救的内容直接覆盖掉。
     */
    fun loadMusicList(): List<MusicBean> {
        val list = mutableListOf<MusicBean>()
        try {
            val file = relRead(MUSIC_FILE_REL)
            if (file.isFile) {
                val jsonStr = BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).readText()
                val arr = JSONArray(jsonStr)
                for (i in 0 until arr.length()) {
                    list.add(jsonToMusicBean(arr.getJSONObject(i)))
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
            val dir = relWrite(APPDATA_REL)
            if (!dir.exists()) dir.mkdirs()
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

    fun loadPlaylists(): List<PlaylistBean> {
        val list = mutableListOf<PlaylistBean>()
        try {
            val file = relRead(PLAYLIST_FILE_REL)
            if (!file.exists()) return list
            val jsonStr = BufferedReader(InputStreamReader(FileInputStream(file), Charsets.UTF_8)).readText()
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val plObj = arr.getJSONObject(i)
                list.add(jsonToPlaylist(plObj))
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "读取歌单失败: ${e.message}")
        }
        return list
    }

    private fun jsonToPlaylist(obj: JSONObject): PlaylistBean {
        val pl = PlaylistBean(obj.getString("id"), obj.getString("name"))
        val musicArr = obj.getJSONArray("musicList")
        for (j in 0 until musicArr.length()) {
            pl.musicList.add(jsonToMusicBean(musicArr.getJSONObject(j)))
        }
        if (obj.has("subPlaylists")) {
            val subArr = obj.getJSONArray("subPlaylists")
            for (k in 0 until subArr.length()) {
                val subObj = subArr.getJSONObject(k)
                pl.subPlaylists.add(jsonToPlaylist(subObj))
            }
        }
        return pl
    }

    private fun musicBeanToJson(bean: MusicBean): JSONObject = JSONObject().apply {
        put("musicName", bean.musicName)
        // B 站音频地址带时效签名，落盘后再读出来基本已经失效；存了个死地址反而会让
        // 播放先失败一次再重试。这类条目播放时按 bvid 重新解析，所以不写 musicUrl。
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
            localPath = obj.optString("localPath", "").ifEmpty { null }
            isDownloaded = obj.optBoolean("isDownloaded", false)
            isBilibili = obj.optBoolean("isBilibili", false)
            bvid = obj.optString("bvid", "").ifEmpty { null }
            author = obj.optString("author", "").ifEmpty { null }
            duration = obj.optInt("duration", 0)
            coverUrl = obj.optString("coverUrl", "").ifEmpty { null }
        }

    fun loadBlockedWords(): HashSet<String> {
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

    fun saveBlockedWords(words: Collection<String>) {
        try {
            val dir = relWrite(APPDATA_REL)
            if (!dir.exists()) dir.mkdirs()
            val sb = StringBuilder()
            words.forEach { sb.append(it).append('\n') }
            AtomicFileWriter.writeText(relWrite(BLOCKED_WORDS_FILE_REL), sb.toString())
        } catch (e: Exception) {
            AppLog.d(TAG, "保存屏蔽词失败: ${e.message}")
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
