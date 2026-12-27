package com.tilixibiesi.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AppPaths.sanitizeName] 的文件名净化测试。
 *
 * ### 为什么值得测
 * 这个函数决定"磁盘上的音频/封面文件叫什么"。它的输出会被用作真实文件名，所以：
 * - 漏掉非法字符 → 写文件直接抛 `IOException`（`/`、`\`、`:` 在 FAT/exFAT 上是硬错误），
 *   表现为"下载永远失败"或"缓存永远不命中"；
 * - 截断不当 → 不同歌曲可能映射到同一个文件名，互相覆盖；
 * - 没做兜底 → 空名生成 `.m4a` 这种隐藏文件，用户在文件管理器里看不到。
 *
 * 按 AGENTS.md 的约定，磁盘文件一律用**原始文件名**（不是重命名后的展示名），
 * 本函数是这条约定的最后一道落地保障。
 */
class AppPathsTest {

    @Test
    fun `普通名字原样返回`() {
        assertEquals("歌曲名", AppPaths.sanitizeName("歌曲名"))
        assertEquals("normal_name", AppPaths.sanitizeName("normal_name"))
    }

    @Test
    fun `每种非法字符都替换成下划线`() {
        // 这些字符在 Windows/FAT 上非法，也是跨平台同步时的雷区。
        val illegal = listOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')
        for (c in illegal) {
            val result = AppPaths.sanitizeName("a${c}b")
            assertEquals("字符 '$c' 未被替换", "a_b", result)
        }
    }

    @Test
    fun `多个连续非法字符合并成多个下划线`() {
        // 不做折叠是有意的：折叠会让 `a//b` 与 `a/b` 撞名。
        assertEquals("a___b", AppPaths.sanitizeName("a\\/:b"))
    }

    @Test
    fun `首尾空白被去掉`() {
        assertEquals("abc", AppPaths.sanitizeName("  abc  "))
        assertEquals("abc", AppPaths.sanitizeName("\tabc\n"))
    }

    @Test
    fun `结尾的点被去掉`() {
        // Windows 不允许文件名以点结尾，FAT 会静默截掉，导致"写进去的文件名对不上"。
        assertEquals("abc", AppPaths.sanitizeName("abc..."))
        assertEquals("abc", AppPaths.sanitizeName("abc."))
    }

    @Test
    fun `超长名字被截断到 100 字符`() {
        val long = "a".repeat(300)
        val result = AppPaths.sanitizeName(long)
        assertEquals(100, result.length)
    }

    @Test
    fun `截断后结尾的点空格也被清理`() {
        // 截断可能正好落在点/空格上；清理必须发生在截断**之后**，
        // 否则会留下以点结尾的非法文件名。
        val name = "a".repeat(99) + ".  " + "b".repeat(50)
        val result = AppPaths.sanitizeName(name)
        assertFalse("截断后不应以点结尾", result.endsWith("."))
        assertFalse("截断后不应以空格结尾", result.endsWith(" "))
    }

    @Test
    fun `空名字兜底为 unnamed`() {
        // 没有兜底会生成 `.m4a` 这种隐藏文件，用户完全看不到。
        assertEquals("unnamed", AppPaths.sanitizeName(""))
        assertEquals("unnamed", AppPaths.sanitizeName("   "))
        assertEquals("unnamed", AppPaths.sanitizeName("..."))
        assertEquals("unnamed", AppPaths.sanitizeName("."))
    }

    @Test
    fun `只有非法字符时得到下划线而非兜底`() {
        // 全是非法字符会被替换成下划线，属于"有内容"，不该落到 unnamed。
        assertEquals("_", AppPaths.sanitizeName("/"))
        assertEquals("___", AppPaths.sanitizeName("///"))
    }

    @Test
    fun `默认存储根在外部存储且缓存目录不与系统 cache 冲突`() {
        // 默认根是历史沿用的外部存储目录；运行期可用 ADB 的 storage_root extra 切到私有目录。
        assertEquals("/sdcard/.Path/system/axeron/long/Android", StoragePaths.MAIN_ROOT)
        // 存储根切到应用私有目录时，系统 context.cacheDir 就是 <dataDir>/cache；
        // 应用自己的缓存用 caches，避免被系统清缓存一并删掉。
        assertEquals("caches", AppPaths.CACHE_REL)
        assertTrue(AppPaths.BILI_CACHE_REL.startsWith("caches/"))
        assertTrue(AppPaths.COVER_CACHE_REL.startsWith("caches/"))
        assertTrue(AppPaths.LYRIC_CACHE_REL.startsWith("caches/"))
        assertFalse(AppPaths.CACHE_REL == "cache")
    }

    @Test
    fun `默认存储根下的文件名拼接结果符合预期`() {
        // 存储根不做内置路径改写，默认根 + 相对目录就是外部根下的绝对路径。
        val previous = StoragePaths.root()
        try {
            StoragePaths.setRoot(StoragePaths.MAIN_ROOT)
            assertEquals(
                "/sdcard/.Path/system/axeron/long/Android/caches/bilibili",
                AppPaths.biliAudioCacheDir().absolutePath
            )
            assertEquals(
                "/sdcard/.Path/system/axeron/long/Android/Appdata/update",
                AppPaths.updateDir().absolutePath
            )
            assertEquals(
                "/sdcard/.Path/system/axeron/long/Android/system/AppConfig.json",
                java.io.File(StoragePaths.root(), PrefsManager.CONFIG_REL_PATH).absolutePath
            )
        } finally {
            StoragePaths.setRoot(previous)
        }
    }

    @Test
    fun `中文与 emoji 不被破坏`() {
        // B 站标题里大量存在这类字符，净化不能把它们当非法字符。
        assertEquals("初音ミク", AppPaths.sanitizeName("初音ミク"))
        assertEquals("死别", AppPaths.sanitizeName("死别"))
        assertTrue(AppPaths.sanitizeName("🎵歌🎵").contains("歌"))
    }

    @Test
    fun `幂等`() {
        // 调用方可能对同一名字净化两次（例如重试路径）。
        val cases = listOf(
            "abc", "a/b:c", "abc...", "  空格  ", "", "初音ミク",
            "a".repeat(300)
        )
        for (raw in cases) {
            val once = AppPaths.sanitizeName(raw)
            assertEquals("sanitizeName 非幂等: '$raw'", once, AppPaths.sanitizeName(once))
        }
    }

    @Test
    fun `净化结果不含任何非法字符`() {
        // 最后一道总闸：任意输入都不能产出带非法字符的名字。
        val nasty = listOf(
            "a/b\\c:d*e?f\"g<h>i|j",
            "///\\\\\\",
            "歌/曲:名",
            "a".repeat(50) + "/" + "b".repeat(80)
        )
        val illegal = Regex("[\\\\/:*?\"<>|]")
        for (raw in nasty) {
            val result = AppPaths.sanitizeName(raw)
            assertFalse(
                "结果仍含非法字符: '$result'（来自 '$raw'）",
                illegal.containsMatchIn(result)
            )
        }
    }
}
