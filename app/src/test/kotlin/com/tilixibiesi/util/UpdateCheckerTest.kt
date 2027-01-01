package com.tilixibiesi.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * [UpdateChecker] 版本比对与资产挑选：定长时间戳字典序即时序；
 * 只认 `app_Releases-` 前缀（开启接受预发布后加入 `app_Pre-release-`），
 * 按时间戳取最大而非列表首个；不可比的非时间戳 versionName 按更低版本处理。
 */
class UpdateCheckerTest {

    private fun release(vararg assets: Pair<String, String>): String {
        val arr = assets.joinToString(",") { (name, url) ->
            """{"name":"$name","browser_download_url":"$url","size":100}"""
        }
        return """{"tag_name":"V16","assets":[$arr]}"""
    }

    @Test
    fun `更新版本判定：时间戳更大即更新`() {
        assertTrue(UpdateChecker.isNewer("20261213-232325", "20261213-225916"))
        assertFalse(UpdateChecker.isNewer("20261213-225916", "20261213-232325"))
        assertFalse(UpdateChecker.isNewer("20261213-225916", "20261213-225916"))
    }

    @Test
    fun `更新版本判定：跨日、跨时也要正确`() {
        // 定长格式下字典序与时序一致。
        assertTrue(UpdateChecker.isNewer("20261214-000001", "20261213-235959"))
        assertTrue(UpdateChecker.isNewer("20261213-090000", "20261212-235959"))
        assertFalse(UpdateChecker.isNewer("20261212-235959", "20261213-090000"))
    }

    @Test
    fun `旧版本名与时间戳不可比时，保守认为有更新`() {

        assertTrue(UpdateChecker.isNewer("20261213-232325", "33550336"))

        assertFalse(UpdateChecker.isNewer("33550336", "20261213-232325"))
    }

    @Test
    fun `空版本名不产生更新`() {
        assertFalse(UpdateChecker.isNewer("", "20261213-225916"))

        assertTrue(UpdateChecker.isNewer("20261213-232325", ""))
    }

    @Test
    fun `从多个资产里挑时间戳最大的，而不是第一个`() {
        val json = release(
            "app_Releases-20261213-093603.apk" to "https://example.com/a.apk",
            "app_Releases-20261213-232325.apk" to "https://example.com/c.apk",
            "app_Releases-20261213-225916.apk" to "https://example.com/b.apk"
        )
        val picked = UpdateChecker.pickLatest(json, "20261213-000000")
        assertEquals("20261213-232325", picked?.stamp)
        assertEquals("https://example.com/c.apk", picked?.url)
    }

    @Test
    fun `预发布包不参与更新判定`() {
        // 默认排除预发布包，避免推给用户未验证的测试包。
        val json = release(
            "app_Releases-20261213-232325.apk" to "https://example.com/release.apk",
            "app_Pre-release-20261214-010000.apk" to "https://example.com/pre.apk"
        )
        val picked = UpdateChecker.pickLatest(json, "20261213-000000")
        assertEquals("20261213-232325", picked?.stamp)
        assertEquals("https://example.com/release.apk", picked?.url)
    }

    @Test
    fun `只有预发布包时视为没有可用更新`() {
        val json = release(
            "app_Pre-release-20261214-010000.apk" to "https://example.com/pre.apk"
        )
        assertNull(UpdateChecker.pickLatest(json, "20261213-000000"))
    }

    @Test
    fun `开启接受预发布版后，预发布包参与更新判定`() {
        // 开启接受预发布后，两类包一起比时间戳。
        val json = release(
            "app_Releases-20261213-232325.apk" to "https://example.com/release.apk",
            "app_Pre-release-20261214-010000.apk" to "https://example.com/pre.apk"
        )
        val picked = UpdateChecker.pickLatest(json, "20261213-000000", includePreRelease = true)
        assertEquals("20261214-010000", picked?.stamp)
        assertEquals("https://example.com/pre.apk", picked?.url)
    }

    @Test
    fun `开启接受预发布版后，正式包更新时仍选正式包`() {
        // 只比时间戳，不优先预发布。
        val json = release(
            "app_Releases-20261215-000000.apk" to "https://example.com/release.apk",
            "app_Pre-release-20261214-010000.apk" to "https://example.com/pre.apk"
        )
        val picked = UpdateChecker.pickLatest(json, "20261213-000000", includePreRelease = true)
        assertEquals("20261215-000000", picked?.stamp)
        assertEquals("https://example.com/release.apk", picked?.url)
    }

    @Test
    fun `开启接受预发布版后，只有预发布包时也能更新`() {
        val json = release(
            "app_Pre-release-20261215-010000.apk" to "https://example.com/pre.apk"
        )
        assertNull(UpdateChecker.pickLatest(json, "20261213-000000"))
        assertEquals(
            "20261215-010000",
            UpdateChecker.pickLatest(json, "20261213-000000", includePreRelease = true)?.stamp
        )
    }

    @Test
    fun `开启接受预发布版后，未知前缀仍被忽略`() {

        val json = release(
            "something-20261215-010000.apk" to "https://example.com/x.apk",
            "app_Releases-20261213-232325.apk" to "https://example.com/ok.apk"
        )
        val picked = UpdateChecker.pickLatest(json, "20261213-000000", includePreRelease = true)
        assertEquals("https://example.com/ok.apk", picked?.url)
    }

    @Test
    fun `未知前缀的 apk 同样忽略`() {
        val json = release(
            "something-20261214-010000.apk" to "https://example.com/x.apk",
            "app_Releases-20261213-232325.apk" to "https://example.com/ok.apk"
        )
        val picked = UpdateChecker.pickLatest(json, "20261213-000000")
        assertEquals("https://example.com/ok.apk", picked?.url)
    }

    @Test
    fun `已是最新时返回 null`() {
        val json = release(
            "app_Releases-20261213-225916.apk" to "https://example.com/a.apk"
        )
        assertNull(UpdateChecker.pickLatest(json, "20261213-232325"))
    }

    @Test
    fun `忽略非 apk 资产与缺少下载地址的条目`() {
        val json = """{"assets":[
            {"name":"notes.txt","browser_download_url":"https://example.com/n.txt"},
            {"name":"app_Releases-20261213-232325.apk","browser_download_url":""},
            {"name":"app_Releases-20261213-232325.apk","browser_download_url":"https://example.com/ok.apk"}
        ]}"""
        val picked = UpdateChecker.pickLatest(json, "20261213-000000")
        assertEquals("https://example.com/ok.apk", picked?.url)
    }

    @Test
    fun `没有 assets 字段或为空时返回 null`() {
        assertNull(UpdateChecker.pickLatest("""{"tag_name":"V16"}""", "20261213-000000"))
        assertNull(UpdateChecker.pickLatest("""{"assets":[]}""", "20261213-000000"))
    }

    @Test
    fun `镜像地址拼接幂等`() {
        val raw = "https://github.com/x/y/releases/download/V16/a.apk"
        val mirrored = UpdateChecker.mirrorUrl(raw)
        assertEquals(UpdateChecker.MIRROR_PREFIX + raw, mirrored)

        assertEquals(mirrored, UpdateChecker.mirrorUrl(mirrored))
    }

    @Test
    fun `链接池包含原站和多个镜像且原站排第一`() {
        val raw = "https://github.com/x/y/releases/download/V16/a.apk"
        val urls = UpdateChecker.candidateUrls(raw)
        assertTrue(urls.size > 1)
        assertEquals(raw, urls.first())
        assertEquals(UpdateChecker.MIRROR_PREFIXES.size, urls.size)

        assertEquals(urls.toSet().size, urls.size)
        UpdateChecker.MIRROR_PREFIXES.drop(1).forEach { prefix ->
            assertTrue(prefix + raw in urls)
        }
    }

    @Test
    fun `已带镜像前缀的地址不重复叠加`() {
        val raw = "https://github.com/x/y/releases/download/V16/a.apk"
        val mirrored = UpdateChecker.MIRROR_PREFIX + raw
        val urls = UpdateChecker.candidateUrls(mirrored)
        assertEquals(UpdateChecker.candidateUrls(raw), urls)
        assertEquals(raw, urls.first())
        assertEquals(mirrored, urls[1])
    }

    @Test
    fun `测速按耗时升序选出最短链接并淘汰失败项`() {
        val raw = "https://github.com/x/y/releases/download/V16/a.apk"
        val urls = UpdateChecker.candidateUrls(raw)
        val latency = mapOf(
            urls[0] to 1200L,
            urls[1] to 300L,
            urls[2] to null,
            urls[3] to 800L,
            urls[4] to null,
            urls[5] to 500L
        )
        val ranked = UpdateChecker.rankByLatency(urls) { latency[it] }
        assertEquals(
            listOf(urls[1], urls[5], urls[3], urls[0]),
            ranked
        )
    }

    @Test
    fun `测速全部失败时返回空列表以便回退原顺序`() {
        val urls = listOf("https://a/1.apk", "https://b/1.apk")
        assertTrue(UpdateChecker.rankByLatency(urls) { null }.isEmpty())
    }

    @Test
    fun `同耗时保持链接池原有顺序`() {
        val urls = listOf("https://a/1.apk", "https://b/1.apk", "https://c/1.apk")
        assertEquals(urls, UpdateChecker.rankByLatency(urls) { 100L })
    }

    @Test
    fun `检查间隔是三小时`() {
        assertEquals(3L * 60 * 60 * 1000, UpdateChecker.CHECK_INTERVAL_MS)
    }
}
