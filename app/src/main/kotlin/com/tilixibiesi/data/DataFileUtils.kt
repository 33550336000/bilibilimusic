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

    /*
     * 重命名表的索引，是**不可变快照**，靠整表换引用来保证可见性。
     *
     * ### 为什么是一份而不是两份
     * 早先这里是两个独立的 `@Volatile Map`（按原始名、按文件名），各自赋值。两次赋值
     * 之间不是原子的，读方可以观察到"新的按原始名表 + 旧的按文件名表"——两个字段
     * 取自不同代次。而 [getDisplayName] 依次查这两份表，于是可能命中一条**已经被删掉**
     * 的重命名记录。现在合成 [RenameSnapshot] 一个对象，一次赋值即整体生效。
     *
     * ### 为什么不能直接用可变的 Map
     * 这两个表被两个线程并发写——[com.tilixibiesi.ui.page.SongsPage] 在 io 线程调
     * [initRenameMap]，[com.tilixibiesi.service.MusicPlayerService] 在主线程也会调；
     * 与此同时有 50 多处 [getDisplayName] 在各线程上读。`mutableMapOf` 的
     * clear()+写入期间读到的是**半初始化**状态（表被清空、只填了一半），
     * 表现为"偶发的歌曲显示成原始名"。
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

    /**
     * 重命名表的代际号：每次运行期修改（[saveRenameEntry] / [removeRenameEntry]）自增。
     *
     * [initRenameMap] 要读整份 `change.txt`，而它在 io 线程跑、耗时可达数十毫秒（`/sdcard`
     * 是 FUSE）。若这期间用户在界面上重命名了一首歌，读盘结果是**过期**的，
     * 直接发布就会把那次重命名从内存里抹掉（磁盘上却已经写进去了），直到下次
     * [initRenameMap] 才自愈。发布前比对代际号即可丢弃这类迟到的预热结果。
     */
    private val renameEpoch = java.util.concurrent.atomic.AtomicLong(0L)

    /** 串行化"改内存快照 + 写盘"这一对操作；[renameEpoch] 只负责给预热结果判代次。 */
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
        // 读盘期间发生过运行期修改：这份结果已经过期，不能覆盖内存里的新记录。
        // 不发布即可——内存中已是"旧表 + 那次修改"的正确状态。
        if (epoch != renameEpoch.get()) {
            AppLog.d(TAG, "重命名表读盘期间发生修改，放弃本次预热结果")
            return
        }
        // 文件不存在/解析失败都落到空表，语义与原来的 clear() 一致。
        renameSnapshot = RenameSnapshot(byRaw, byFileName)
    }

    private fun fileNameKey(name: String): String =
        AppPaths.sanitizeName(stripAudioExtension(name))

    fun getDisplayName(rawName: String?): String {
        if (rawName == null) return ""
        // 只取一次快照：两份索引同属一个对象，天然同代次，不会出现
        // "新的按原始名表 + 旧的按文件名表"导致命中已删除记录的情况。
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

    /**
     * [rawName] 这首曲目是否在某个名字下被引用（[queriedName] 可能是展示名，也可能是原始名）。
     *
     * 两种形态都要接受，因为"名字"的来源不止一个：
     * - 服务与界面之间传的是展示名（重命名后的名字）；
     * - 但**持久化的历史数据**（旧版 `current_music_name`、用户手改过的 txt）里存过原始名。
     *
     * 只比展示名会让重命名过的歌在恢复播放时匹配不上，表现为"重启后提示歌曲已不存在"。
     * 反过来只比原始名，则重命名后的 UI 永远认不出正在播放的是哪首。
     */
    fun matchesName(rawName: String, queriedName: String): Boolean =
        rawName == queriedName || getDisplayName(rawName) == queriedName

    fun saveRenameEntry(originalName: String?, newDisplayName: String?) {
        if (originalName == null || newDisplayName == null) return
        // 先推进代际号再改内存：并发的 initRenameMap 看到代际变化就会放弃发布它那份
        // 读盘结果，因此不会把这次重命名覆盖掉。
        synchronized(renameLock) {
            renameEpoch.incrementAndGet()
            // 复制-改-换引用：不原地改快照，读方永远看到完整的一代。
            val current = renameSnapshot
            renameSnapshot = RenameSnapshot(
                HashMap(current.byRawName).apply { put(originalName, newDisplayName) },
                HashMap(current.bySanitizedName).apply {
                    put(fileNameKey(originalName), newDisplayName)
                }
            )
        }
        try {
            val dir = relWrite(APPDATA_REL)
            if (!dir.exists()) dir.mkdirs()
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
                val dir = relWrite(APPDATA_REL)
                if (!dir.exists()) dir.mkdirs()
                writeRenameFile()
            } catch (e: Exception) {
                AppLog.d(TAG, "删除重命名映射失败: ${e.message}")
            }
        }
        return removed
    }

    /**
     * 把当前快照整表写回 `change.txt`。
     *
     * 用 [renameLock] 串行化：两个线程同时重命名时，后写者必须基于
     * 前者的结果写，否则内容与内存不一致。锁内只做一次内存遍历 + 一次原子写。
     */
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

    /**
     * 读取歌单。
     *
     * 解析失败时把文件改名成 `Playlist.txt.bad` 留档，再返回空列表。
     *
     * ### 为什么必须备份
     * 调用方（[PlaylistManager] 的读改写）拿到列表后会改完再整份写回。
     * 如果这里静默返回空表，那次写回就会用"空"覆盖掉用户全部歌单，
     * 而且原文件已经不可恢复。改名留档至少让用户还能手工抢救。
     */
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
            backupCorruptFile(relRead(PLAYLIST_FILE_REL))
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

    /*
     * 屏蔽词的进程内缓存。
     *
     * 为什么需要：[loadBlockedWords] 是"列表里每条歌都要过一遍"的热路径——
     * [com.tilixibiesi.ui.page.SongsPage] 刷列表要调 3 次、
     * [com.tilixibiesi.service.playback.PlayQueue] 建全量队列要调 2~3 次、
     * [com.tilixibiesi.util.ShareHelper] 分享歌单要调 1 次，而它每次都 `BufferedReader`
     * 读一遍 `/sdcard` 上的 blocked_words.txt。文件本身只有几十行，但 `/sdcard` 是 FUSE
     * 挂载，冷缓存下一次 open+read 就是毫秒级，主线程上重复做几十次非常不划算。
     *
     * 失效机制（**改屏蔽词必须走这三个入口之一**）：
     * - [saveBlockedWords]：写盘成功后直接把缓存换成刚写下去的内容（不失效、不重读盘）；
     *   写盘失败则 [invalidateBlockedWords]，宁可下次重新读盘也不要内存与文件不一致。
     * - [addBlockedWord] / [removeBlockedWord]：都委托给 [saveBlockedWords]，因此自动覆盖。
     * - [invalidateBlockedWords]：给"用户绕过 App 直接编辑 txt""切换存储根"这类
     *   外部改动留的手动刷新入口。另外缓存记住自己是从哪个存储根读出来的
     *   （[blockedWordsCacheRoot]），换根之后即使没人调 [invalidateBlockedWords]
     *   也会自动重读，不会把旧根那份屏蔽词一直用到进程结束。
     *
     * 与 [renameSnapshot] 一样用"不可变快照 + @Volatile 换引用"：读取方不加锁，
     * 拿到的永远是某一次完整读盘的结果。注意 [loadBlockedWords] 返回的是**副本**，
     * 因为 [addBlockedWord] 这类调用方会在返回值上直接 `add`/`remove`，
     * 直接吐缓存会污染进程级状态。
     */
    @Volatile
    private var blockedWordsCache: Set<String>? = null

    /** 缓存是基于哪个存储根读出来的：换了存储根缓存就指向旧文件，必须重新读。 */
    @Volatile
    private var blockedWordsCacheRoot: String? = null

    private val blockedWordsLock = Any()

    fun loadBlockedWords(): HashSet<String> {
        val cached = blockedWordsCache
        if (cached != null && blockedWordsCacheRoot == StoragePaths.root()) return HashSet(cached)
        val loaded = synchronized(blockedWordsLock) {
            // 双重检查：并发的第一次调用只允许一个线程真的读盘。
            // 根目录在这里再取一次：等锁期间可能刚好切换了存储根。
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

    /** 手动失效屏蔽词缓存（例如用户在 App 之外直接编辑了 blocked_words.txt 之后）。 */
    fun invalidateBlockedWords() {
        blockedWordsCache = null
        blockedWordsCacheRoot = null
    }

    fun saveBlockedWords(words: Collection<String>) {
        val snapshot = words.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val written = try {
            val dir = relWrite(APPDATA_REL)
            if (!dir.exists()) dir.mkdirs()
            val sb = StringBuilder()
            snapshot.forEach { sb.append(it).append('\n') }
            AtomicFileWriter.writeText(relWrite(BLOCKED_WORDS_FILE_REL), sb.toString())
        } catch (e: Exception) {
            AppLog.d(TAG, "保存屏蔽词失败: ${e.message}")
            false
        }
        if (written) {
            // 写成功：内存直接跟进，下一次过滤不必再读盘。
            blockedWordsCache = snapshot
            blockedWordsCacheRoot = StoragePaths.root()
        } else {
            // 写失败：内存与文件可能已经不一致，丢掉缓存，下次重新以文件为准。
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
