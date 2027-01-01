package com.tilixibiesi.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [AppPaths.sanitizeName] 将原始文件名净化为磁盘合法名（见 AGENTS.md 命名约定）：
 * 非法字符替换下划线、去首尾空白与点、截到 100 字符并清理尾部、空名兜底 unnamed。
 */
class AppPathsTest {

    @Test
    fun `普通名字原样返回`() {
        assertEquals("歌曲名", AppPaths.sanitizeName("歌曲名"))
        assertEquals("normal_name", AppPaths.sanitizeName("normal_name"))
    }

    @Test
    fun `每种非法字符都替换成下划线`() {
        // FAT/Windows 非法字符。
        val illegal = listOf('\\', '/', ':', '*', '?', '"', '<', '>', '|')
        for (c in illegal) {
            val result = AppPaths.sanitizeName("a${c}b")
            assertEquals("字符 '$c' 未被替换", "a_b", result)
        }
    }

    @Test
    fun `多个连续非法字符合并成多个下划线`() {
        // 不折叠连续非法字符，避免 `a//b` 与 `a/b` 撞名。
        assertEquals("a___b", AppPaths.sanitizeName("a\\/:b"))
    }

    @Test
    fun `首尾空白被去掉`() {
        assertEquals("abc", AppPaths.sanitizeName("  abc  "))
        assertEquals("abc", AppPaths.sanitizeName("\tabc\n"))
    }

    @Test
    fun `结尾的点被去掉`() {
        // 文件名不以点结尾。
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
        // 尾部清理必须发生在截断之后。
        val name = "a".repeat(99) + ".  " + "b".repeat(50)
        val result = AppPaths.sanitizeName(name)
        assertFalse("截断后不应以点结尾", result.endsWith("."))
        assertFalse("截断后不应以空格结尾", result.endsWith(" "))
    }

    @Test
    fun `空名字兜底为 unnamed`() {

        assertEquals("unnamed", AppPaths.sanitizeName(""))
        assertEquals("unnamed", AppPaths.sanitizeName("   "))
        assertEquals("unnamed", AppPaths.sanitizeName("..."))
        assertEquals("unnamed", AppPaths.sanitizeName("."))
    }

    @Test
    fun `只有非法字符时得到下划线而非兜底`() {

        assertEquals("_", AppPaths.sanitizeName("/"))
        assertEquals("___", AppPaths.sanitizeName("///"))
    }

    @Test
    fun `replaceIllegalFileChars 只替换非法字符`() {
        assertEquals("a_b", AppPaths.replaceIllegalFileChars("a/b"))
        assertEquals("  abc  ", AppPaths.replaceIllegalFileChars("  abc  "))
        assertEquals("abc.", AppPaths.replaceIllegalFileChars("abc."))
        assertEquals("", AppPaths.replaceIllegalFileChars(""))
        val long = "a".repeat(300)
        assertEquals(long, AppPaths.replaceIllegalFileChars(long))
    }

    @Test
    fun `默认存储根在外部存储且缓存目录不与系统 cache 冲突`() {
        // 默认根是外部存储；运行期可由 ADB storage_root extra 切换。
        assertEquals("/sdcard/.Path/system/axeron/long/Android", StoragePaths.MAIN_ROOT)
        // 应用缓存用 caches，避开系统 context.cacheDir。
        assertEquals("caches", AppPaths.CACHE_REL)
        assertTrue(AppPaths.BILI_CACHE_REL.startsWith("caches/"))
        assertTrue(AppPaths.COVER_CACHE_REL.startsWith("caches/"))
        assertTrue(AppPaths.LYRIC_CACHE_REL.startsWith("caches/"))
        assertFalse(AppPaths.CACHE_REL == "cache")
    }

    @Test
    fun `默认存储根下的文件名拼接结果符合预期`() {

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

        assertEquals("初音ミク", AppPaths.sanitizeName("初音ミク"))
        assertEquals("死别", AppPaths.sanitizeName("死别"))
        assertTrue(AppPaths.sanitizeName("🎵歌🎵").contains("歌"))
    }

    @Test
    fun `幂等`() {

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
