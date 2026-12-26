package com.tilixibiesi.data

import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.model.PlaylistBean
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * [DataFileUtils] 的文件读写与重命名语义测试（纯 JVM，真实 `org.json`）。
 *
 * ### 为什么值得测
 * - 磁盘文件名 / JSON 字段名 / 目录名一旦漂移，用户已有数据就读不回来，且这类错误
 *   在真机上表现为"歌单/歌曲列表莫名清空"，没有崩溃可供排查；
 * - 重命名语义是踩过大坑的地方（见 AGENTS.md）：磁盘与统计用**原始名**，展示用
 *   `getDisplayName`。`matchesName` 必须同时接受原始名与展示名；
 * - 本次删掉了一批冗余 `mkdirs()`，这里用全新临时存储根验证各写入口在不预先建目录时
 *   仍能落盘（由 `AtomicFileWriter` 按需建目录），同时确认追加写 `saveDeletedMusicName`
 *   仍保留显式建目录。
 *
 * 测试通过 `StoragePaths.setRoot` 指向临时目录，结束恢复 `MAIN_ROOT` 并删除临时目录。
 * `DataFileUtils.saveDeletedMusicNameSafe` 依赖 Android `Context`/`Handler`/`AlertDialog`，
 * 不在纯 JVM 可测范围内，本类不调用它；`VideoProgressStore` 的公开 API 需要 `Context`，
 * 同样不在这里测。
 */
class DataFileUtilsTest {

    private lateinit var root: File

    private val appdata: File get() = File(root, "Appdata")
    private val musicFile: File get() = File(root, "music.txt")
    private val playlistFile: File get() = File(appdata, "Playlist.txt")
    private val changeFile: File get() = File(appdata, "change.txt")
    private val deleteFile: File get() = File(appdata, "Delete.txt")
    private val blockedWordsFile: File get() = File(appdata, "blocked_words.txt")

    @Before
    fun setUp() {
        root = Files.createTempDirectory("DataFileUtilsTest-").toFile()
        StoragePaths.setRoot(root.absolutePath)
        DataFileUtils.invalidateBlockedWords()
        // 重命名表是进程级不可变快照，用当前（空）临时根重新加载一次，避免上一条用例残留。
        DataFileUtils.initRenameMap()
    }

    @After
    fun tearDown() {
        DataFileUtils.invalidateBlockedWords()
        StoragePaths.setRoot(StoragePaths.MAIN_ROOT)
        // 把进程级重命名快照从临时根恢复回主根状态，避免污染后续用例。
        DataFileUtils.initRenameMap()
        root.deleteRecursively()
    }

    private fun readText(file: File): String = file.readText(Charsets.UTF_8)

    private fun writeRaw(file: File, text: String) {
        file.parentFile?.mkdirs()
        file.writeText(text, Charsets.UTF_8)
    }

    private fun musicJsonKeys(obj: JSONObject): Set<String> {
        val keys = obj.keys()
        val out = LinkedHashSet<String>()
        while (keys.hasNext()) out.add(keys.next())
        return out
    }

    // ---------------------------------------------------------------- 重命名语义

    @Test
    fun `stripAudioExtension 只去掉已知音频后缀且大小写不敏感`() {
        assertEquals("歌", DataFileUtils.stripAudioExtension("歌.mp3"))
        assertEquals("歌", DataFileUtils.stripAudioExtension("歌.MP3"))
        assertEquals("歌", DataFileUtils.stripAudioExtension("歌.flac"))
        assertEquals("歌", DataFileUtils.stripAudioExtension("歌.m4a"))
        assertEquals("a.b", DataFileUtils.stripAudioExtension("a.b.mp3"))
        assertEquals("", DataFileUtils.stripAudioExtension(null))
        // 非音频后缀、没有后缀都原样返回
        assertEquals("歌.txt", DataFileUtils.stripAudioExtension("歌.txt"))
        assertEquals("歌", DataFileUtils.stripAudioExtension("歌"))
        assertEquals("", DataFileUtils.stripAudioExtension(""))
    }

    @Test
    fun `无重命名时 getDisplayName 等于去后缀的原始名`() {
        assertEquals("歌", DataFileUtils.getDisplayName("歌.mp3"))
        assertEquals("歌", DataFileUtils.getDisplayName("歌.MP3"))
        assertEquals("歌.txt", DataFileUtils.getDisplayName("歌.txt"))
        assertEquals("歌", DataFileUtils.getDisplayName("歌"))
        assertEquals("", DataFileUtils.getDisplayName(null))
        assertEquals("", DataFileUtils.getDisplayName(""))
    }

    @Test
    fun `matchesName 未重命名时同时接受原始名与展示名`() {
        assertTrue(DataFileUtils.matchesName("歌.mp3", "歌.mp3"))
        assertTrue(DataFileUtils.matchesName("歌.mp3", "歌"))
        assertFalse(DataFileUtils.matchesName("歌.mp3", "别的"))
    }

    @Test
    fun `saveRenameEntry 后原始名和带后缀名都解析到展示名`() {
        DataFileUtils.saveRenameEntry("原始歌.mp3", "新名字")

        assertEquals("新名字", DataFileUtils.getDisplayName("原始歌.mp3"))
        assertEquals("新名字", DataFileUtils.getDisplayName("原始歌"))
        // 同一首歌换成别的音频后缀，按文件名索引也能命中
        assertEquals("新名字", DataFileUtils.getDisplayName("原始歌.flac"))
        // 其它歌不受影响
        assertEquals("别的歌", DataFileUtils.getDisplayName("别的歌.mp3"))
    }

    @Test
    fun `matchesName 重命名后同时接受原始名与展示名`() {
        DataFileUtils.saveRenameEntry("原始歌.mp3", "新名字")

        assertTrue(DataFileUtils.matchesName("原始歌.mp3", "原始歌.mp3"))
        assertTrue(DataFileUtils.matchesName("原始歌.mp3", "新名字"))
        assertFalse(DataFileUtils.matchesName("原始歌.mp3", "原始歌"))
        assertFalse(DataFileUtils.matchesName("原始歌.mp3", "别的"))
    }

    @Test
    fun `重命名表按原始名等号展示名落盘到 Appdata change_txt`() {
        DataFileUtils.saveRenameEntry("原始歌.mp3", "新名字")
        DataFileUtils.saveRenameEntry("另一首.flac", "另一个名字")

        assertTrue("change.txt 应当位于 Appdata 下", changeFile.isFile)
        assertEquals(
            setOf("原始歌.mp3=新名字", "另一首.flac=另一个名字"),
            readText(changeFile).lines().filter { it.isNotBlank() }.toSet()
        )
        // 文件不放原名：不产生其它路径
        assertFalse(File(root, "change.txt").exists())
    }

    @Test
    fun `initRenameMap 从磁盘整表重载并能忽略空行与坏行`() {
        // 模拟"冷启动"：磁盘上是手工可编辑的 change.txt，包含空行、无等号的行、空键和空值。
        writeRaw(
            changeFile,
            "\n原始歌.mp3=新名字\n\n坏行没有等号\n=只有值\n只有键=\n 带空格.mp3 = 带空格的展示名 \n"
        )
        DataFileUtils.initRenameMap()

        assertEquals("新名字", DataFileUtils.getDisplayName("原始歌.mp3"))
        assertEquals("带空格的展示名", DataFileUtils.getDisplayName("带空格.mp3"))
        // 坏行不生效，对应名字保持原名
        assertEquals("坏行没有等号", DataFileUtils.getDisplayName("坏行没有等号"))
    }

    @Test
    fun `removeRenameEntry 删除内存与磁盘记录并返回是否存在`() {
        DataFileUtils.saveRenameEntry("原始歌.mp3", "新名字")
        assertTrue(DataFileUtils.removeRenameEntry("原始歌.mp3"))
        assertEquals("原始歌", DataFileUtils.getDisplayName("原始歌.mp3"))
        assertTrue(readText(changeFile).lines().filter { it.isNotBlank() }.isEmpty())

        // 再删一次：不存在，返回 false，不抛异常
        assertFalse(DataFileUtils.removeRenameEntry("原始歌.mp3"))
        // 只删指定条目，其它条目保留
        DataFileUtils.saveRenameEntry("A.mp3", "甲")
        DataFileUtils.saveRenameEntry("B.mp3", "乙")
        assertTrue(DataFileUtils.removeRenameEntry("A.mp3"))
        assertEquals("A", DataFileUtils.getDisplayName("A.mp3"))
        assertEquals("乙", DataFileUtils.getDisplayName("B.mp3"))
        assertEquals(setOf("B.mp3=乙"), readText(changeFile).lines().filter { it.isNotBlank() }.toSet())
    }

    @Test
    fun `saveRenameEntry 入参为 null 时静默忽略且不创建文件`() {
        DataFileUtils.saveRenameEntry(null, "新名字")
        DataFileUtils.saveRenameEntry("原始歌.mp3", null)
        assertFalse(changeFile.exists())
        assertEquals("原始歌", DataFileUtils.getDisplayName("原始歌.mp3"))
    }

    // ---------------------------------------------------------------- 歌曲列表

    @Test
    fun `saveMusicList 与 loadMusicList 往返保留全部字段`() {
        val local = MusicBean("本地歌.mp3", "http://example.com/a.mp3").apply {
            localPath = "/sdcard/TilixiBiesiMusic/本地歌.mp3"
            isDownloaded = true
            isBilibili = false
            duration = 183
            // 非 B 站条目的 bvid/author/coverUrl 为空串落盘，读回应为 null
        }
        val bili = MusicBean("B站歌.m4a", "http://signed-url").apply {
            isBilibili = true
            bvid = "BV1xx411c7mD"
            author = "某UP主"
            duration = 245
            coverUrl = "https://i0.hdslb.com/cover.jpg"
        }
        assertTrue(DataFileUtils.saveMusicList(listOf(local, bili)))

        assertTrue("歌曲列表应落在存储根下的 music.txt", musicFile.isFile)
        val loaded = DataFileUtils.loadMusicList()
        assertEquals(2, loaded.size)

        val l = loaded[0]
        assertEquals("本地歌.mp3", l.musicName)
        assertEquals("http://example.com/a.mp3", l.musicUrl)
        assertEquals("/sdcard/TilixiBiesiMusic/本地歌.mp3", l.localPath)
        assertTrue(l.isDownloaded)
        assertFalse(l.isBilibili)
        assertNull(l.bvid)
        assertNull(l.author)
        assertEquals(183, l.duration)
        assertNull(l.coverUrl)

        val b = loaded[1]
        assertEquals("B站歌.m4a", b.musicName)
        // 写入侧约定：B 站音频地址带时效签名，不落盘真实地址
        assertEquals("", b.musicUrl)
        assertTrue(b.isBilibili)
        assertEquals("BV1xx411c7mD", b.bvid)
        assertEquals("某UP主", b.author)
        assertEquals(245, b.duration)
        assertEquals("https://i0.hdslb.com/cover.jpg", b.coverUrl)
    }

    @Test
    fun `music_txt 的字段名与既有格式完全一致`() {
        val bean = MusicBean("歌.mp3", "http://example.com/a.mp3").apply {
            isBilibili = true
            bvid = "BV1"
            author = "作者"
            duration = 10
            coverUrl = "http://c"
        }
        DataFileUtils.saveMusicList(listOf(bean))

        val text = readText(musicFile)
        val arr = JSONArray(text)
        assertEquals(1, arr.length())
        val obj = arr.getJSONObject(0)
        // 锁定字段集合：改字段名会让用户已有 music.txt 读不回来
        assertEquals(
            setOf(
                "musicName", "musicUrl", "localPath", "isDownloaded", "isBilibili",
                "bvid", "author", "duration", "coverUrl"
            ),
            musicJsonKeys(obj)
        )
        // B 站条目的 musicUrl 写空串，不写带签名的死地址
        assertEquals("", obj.getString("musicUrl"))
        assertEquals("BV1", obj.getString("bvid"))
    }

    @Test
    fun `saveMusicList 默认拒绝用空列表覆盖`() {
        assertTrue(DataFileUtils.saveMusicList(listOf(MusicBean("歌.mp3", ""))))
        val before = readText(musicFile)

        assertTrue("被跳过的空列表也算成功", DataFileUtils.saveMusicList(emptyList()))
        assertEquals("原文件不能被空列表覆盖", before, readText(musicFile))
        assertEquals(1, DataFileUtils.loadMusicList().size)
    }

    @Test
    fun `saveMusicList 显式允许时可以清空`() {
        DataFileUtils.saveMusicList(listOf(MusicBean("歌.mp3", "")))
        assertTrue(DataFileUtils.saveMusicList(emptyList(), allowEmpty = true))
        assertEquals("[]", readText(musicFile).trim())
        assertTrue(DataFileUtils.loadMusicList().isEmpty())
    }

    @Test
    fun `loadMusicList 文件不存在返回空列表且不创建文件`() {
        assertTrue(DataFileUtils.loadMusicList().isEmpty())
        assertFalse(musicFile.exists())
    }

    @Test
    fun `loadMusicList 解析失败时保留已读条目并改名备份为 bad`() {
        // 第二个元素是数字而不是对象：严格遍历在读到时抛异常，文件整体判坏并留档，
        // 第一个已解析条目按旧循环语义保留在返回值里。
        writeRaw(musicFile, """[{"musicName":"好歌.mp3","musicUrl":""},123]""")

        val loaded = DataFileUtils.loadMusicList()
        assertEquals(1, loaded.size)
        assertEquals("好歌.mp3", loaded[0].musicName)
        assertFalse("坏文件应被改名留档", musicFile.exists())
        assertTrue(File(root, "music.txt.bad").isFile)
    }

    @Test
    fun `loadMusicList 顶层不是数组或非法 json 时备份为 bad`() {
        writeRaw(musicFile, "not json at all")
        assertTrue(DataFileUtils.loadMusicList().isEmpty())
        assertFalse(musicFile.exists())
        assertTrue(File(root, "music.txt.bad").isFile)

        writeRaw(musicFile, """{"musicName":"x"}""")
        assertTrue(DataFileUtils.loadMusicList().isEmpty())
        assertTrue(File(root, "music.txt.bad").isFile)
    }

    @Test
    fun `loadMusicList 对显式 null 的可选字段按缺失处理而非字符串 null`() {
        // 手工编辑的文件可能写出显式 null；Android org.json 的 optString 会读成字符串 "null"，
        // 统一归一化为 null，避免出现名为 "null" 的作者/封面。
        writeRaw(
            musicFile,
            """[{"musicName":"歌.mp3","musicUrl":"","bvid":null,"author":null,"localPath":null,"coverUrl":null}]"""
        )
        val loaded = DataFileUtils.loadMusicList()
        assertEquals(1, loaded.size)
        assertNull(loaded[0].bvid)
        assertNull(loaded[0].author)
        assertNull(loaded[0].localPath)
        assertNull(loaded[0].coverUrl)
    }

    // ---------------------------------------------------------------- 歌单

    @Test
    fun `savePlaylists 与 loadPlaylists 往返保留嵌套歌单`() {
        val playlist = PlaylistBean("pl-1", "我的歌单").apply {
            musicList.add(MusicBean("歌A.mp3", "http://a").apply { duration = 12 })
            musicList.add(
                MusicBean("歌B.m4a", "http://signed").apply {
                    isBilibili = true
                    bvid = "BV2"
                    author = "UP"
                    duration = 34
                }
            )
        }
        playlist.subPlaylists.add(
            PlaylistBean("sub-1", "子歌单").apply {
                musicList.add(MusicBean("子歌.mp3", "").apply { isDownloaded = true })
            }
        )

        DataFileUtils.savePlaylists(listOf(playlist))

        // 删除冗余 mkdirs 后，Appdata 目录应由 AtomicFileWriter 按需创建，文件仍要落到约定路径
        assertTrue("歌单应落在 Appdata/Playlist.txt", playlistFile.isFile)
        assertEquals(
            setOf("id", "name", "musicList", "subPlaylists"),
            musicJsonKeys(JSONArray(readText(playlistFile)).getJSONObject(0))
        )

        val loaded = DataFileUtils.loadPlaylists()
        assertEquals(1, loaded.size)
        val pl = loaded[0]
        assertEquals("pl-1", pl.id)
        assertEquals("我的歌单", pl.name)
        assertEquals(2, pl.musicList.size)
        assertEquals("歌A.mp3", pl.musicList[0].musicName)
        assertEquals("http://a", pl.musicList[0].musicUrl)
        assertEquals(12, pl.musicList[0].duration)
        assertEquals("歌B.m4a", pl.musicList[1].musicName)
        assertEquals("", pl.musicList[1].musicUrl)
        assertTrue(pl.musicList[1].isBilibili)
        assertEquals("BV2", pl.musicList[1].bvid)
        assertEquals("UP", pl.musicList[1].author)
        assertEquals(34, pl.musicList[1].duration)

        assertEquals(1, pl.subPlaylists.size)
        val sub = pl.subPlaylists[0]
        assertEquals("sub-1", sub.id)
        assertEquals("子歌单", sub.name)
        assertEquals(1, sub.musicList.size)
        assertEquals("子歌.mp3", sub.musicList[0].musicName)
        assertTrue(sub.musicList[0].isDownloaded)
    }

    @Test
    fun `loadPlaylists 文件不存在时返回空列表`() {
        assertTrue(DataFileUtils.loadPlaylists().isEmpty())
        assertFalse(playlistFile.exists())
    }

    @Test
    fun `loadPlaylists 坏文件改名备份为 bad`() {
        writeRaw(playlistFile, "{broken")
        assertTrue(DataFileUtils.loadPlaylists().isEmpty())
        assertFalse(playlistFile.exists())
        assertTrue(File(appdata, "Playlist.txt.bad").isFile)

        // 元素不是对象同样判坏并留档；与旧循环一致，坏元素之前已解析出的歌单仍保留在返回值里
        writeRaw(playlistFile, """[{"id":"1","name":"x","musicList":[]},7]""")
        val partial = DataFileUtils.loadPlaylists()
        assertEquals(1, partial.size)
        assertEquals("1", partial[0].id)
        assertTrue(File(appdata, "Playlist.txt.bad").isFile)
        assertFalse(playlistFile.exists())
    }

    // ---------------------------------------------------------------- 删除名单 / 屏蔽词

    @Test
    fun `saveDeletedMusicName 是追加写且不依赖既有目录`() {
        // 这是唯一不走 AtomicFileWriter 的写入口，因此必须保留显式 mkdirs；
        // 全新存储根下 Appdata 不存在时也要能写入。
        assertFalse(appdata.exists())
        DataFileUtils.saveDeletedMusicName("歌A.mp3")
        DataFileUtils.saveDeletedMusicName("歌B.mp3")

        assertTrue(deleteFile.isFile)
        assertEquals("歌A.mp3\n歌B.mp3\n", readText(deleteFile))
        assertEquals(setOf("歌A.mp3", "歌B.mp3"), DataFileUtils.loadDeletedMusicNames())
    }

    @Test
    fun `loadDeletedMusicNames 忽略空行与首尾空白且文件缺失返回空`() {
        assertTrue(DataFileUtils.loadDeletedMusicNames().isEmpty())
        writeRaw(deleteFile, "  歌A.mp3  \n\n\t\n歌B.mp3\n")
        assertEquals(setOf("歌A.mp3", "歌B.mp3"), DataFileUtils.loadDeletedMusicNames())
    }

    @Test
    fun `saveBlockedWords 在全新存储根下自动建目录并更新缓存`() {
        assertFalse(appdata.exists())
        DataFileUtils.saveBlockedWords(listOf("词A", " 词B ", "", "   "))

        assertTrue("blocked_words.txt 应落在 Appdata 下", blockedWordsFile.isFile)
        assertEquals("词A\n词B\n", readText(blockedWordsFile))
        assertEquals(setOf("词A", "词B"), DataFileUtils.loadBlockedWords())
    }

    @Test
    fun `loadBlockedWords 返回副本 修改返回值不污染缓存`() {
        DataFileUtils.saveBlockedWords(listOf("词A"))
        val first = DataFileUtils.loadBlockedWords()
        first.add("被外部加进去的")
        first.remove("词A")
        assertEquals(setOf("词A"), DataFileUtils.loadBlockedWords())
    }

    @Test
    fun `addBlockedWord 与 removeBlockedWord 经 saveBlockedWords 同步落盘`() {
        DataFileUtils.addBlockedWord(" 词A ")
        DataFileUtils.addBlockedWord("词B")
        assertEquals(setOf("词A", "词B"), DataFileUtils.loadBlockedWords())
        // loadBlockedWords 返回 HashSet，写盘顺序不保证，按行集合比对
        assertEquals(
            setOf("词A", "词B"),
            readText(blockedWordsFile).lines().filter { it.isNotEmpty() }.toSet()
        )

        DataFileUtils.removeBlockedWord("词A")
        assertEquals(setOf("词B"), DataFileUtils.loadBlockedWords())
        assertEquals(
            setOf("词B"),
            readText(blockedWordsFile).lines().filter { it.isNotEmpty() }.toSet()
        )
    }

    @Test
    fun `invalidateBlockedWords 后重新从文件读取`() {
        DataFileUtils.saveBlockedWords(listOf("旧词"))
        writeRaw(blockedWordsFile, "手改词\n")
        // 未失效前仍读缓存
        assertEquals(setOf("旧词"), DataFileUtils.loadBlockedWords())
        DataFileUtils.invalidateBlockedWords()
        assertEquals(setOf("手改词"), DataFileUtils.loadBlockedWords())
    }

    @Test
    fun `切换存储根后屏蔽词缓存自动失效`() {
        DataFileUtils.saveBlockedWords(listOf("根一"))
        assertEquals(setOf("根一"), DataFileUtils.loadBlockedWords())

        val root2 = Files.createTempDirectory("DataFileUtilsTest-root2-").toFile()
        try {
            StoragePaths.setRoot(root2.absolutePath)
            // 没人显式 invalidate，缓存记住旧根，自动重读新根（空）
            assertTrue(DataFileUtils.loadBlockedWords().isEmpty())
            DataFileUtils.saveBlockedWords(listOf("根二"))
            assertEquals(setOf("根二"), DataFileUtils.loadBlockedWords())
        } finally {
            StoragePaths.setRoot(root.absolutePath)
            root2.deleteRecursively()
        }
        assertEquals(setOf("根一"), DataFileUtils.loadBlockedWords())
    }

    @Test
    fun `isBlocked 与 filterBlocked 按名字包含且忽略大小写`() {
        val blocked = setOf("bad")
        val bad = MusicBean("This is BAD song.mp3", "")
        val good = MusicBean("good.mp3", "")
        assertTrue(DataFileUtils.isBlocked(bad, blocked))
        assertFalse(DataFileUtils.isBlocked(good, blocked))
        assertFalse(DataFileUtils.isBlocked(good, emptySet()))
        assertEquals(listOf(good), DataFileUtils.filterBlocked(listOf(bad, good), blocked))
        // 空屏蔽词表时原样返回
        assertEquals(listOf(bad, good), DataFileUtils.filterBlocked(listOf(bad, good), emptySet()))
    }
}
