package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliUrls] 地址规整：normalize 补全/升级 https 且空进空出；
 * [BiliUrls.stripScaleSuffix] 只剥最后一个 `/` 之后的已知缩放后缀，
 * 不认识的保守不动；[BiliUrls.hasScaleSuffix] 与 strip 判定同源。
 */
class BiliUrlsTest {

    // ---- normalize：协议补全与升级 ----

    @Test
    fun `协议相对地址补上 https`() {

        assertEquals(
            "https://i0.hdslb.com/bfs/archive/a.jpg",
            BiliUrls.normalize("//i0.hdslb.com/bfs/archive/a.jpg")
        )
    }

    @Test
    fun `http 地址升级为 https`() {

        assertEquals(
            "https://upos-sz-mirrorcos.bilivideo.com/a.m4s",
            BiliUrls.normalize("http://upos-sz-mirrorcos.bilivideo.com/a.m4s")
        )
    }

    @Test
    fun `已是 https 的原样返回`() {
        val url = "https://i0.hdslb.com/a.jpg"
        assertEquals(url, BiliUrls.normalize(url))
    }

    @Test
    fun `空串原样返回`() {

        assertEquals("", BiliUrls.normalize(""))
    }

    @Test
    fun `本地路径不受影响`() {

        assertEquals("/sdcard/music/a.m4a", BiliUrls.normalize("/sdcard/music/a.m4a"))
        assertEquals("file:///sdcard/a.m4a", BiliUrls.normalize("file:///sdcard/a.m4a"))
    }

    @Test
    fun `normalizeOrNull 把空串转成 null`() {

        assertNull(BiliUrls.normalizeOrNull(""))
        assertNull(BiliUrls.normalizeOrNull(null))
        assertEquals("https://i0.hdslb.com/a.jpg", BiliUrls.normalizeOrNull("//i0.hdslb.com/a.jpg"))
    }

    // ---- stripScaleSuffix：去掉缩放后缀 ----

    @Test
    fun `剥掉只限宽的后缀`() {
        assertEquals(
            "https://i0.hdslb.com/a.jpg",
            BiliUrls.stripScaleSuffix("https://i0.hdslb.com/a.jpg@480w")
        )
    }

    @Test
    fun `剥掉限宽限高后缀`() {
        assertEquals(
            "https://i0.hdslb.com/a.jpg",
            BiliUrls.stripScaleSuffix("https://i0.hdslb.com/a.jpg@480w_480h")
        )
    }

    @Test
    fun `剥掉封面接口最常见的复合后缀`() {

        assertEquals(
            "https://i0.hdslb.com/bfs/archive/abc.jpg",
            BiliUrls.stripScaleSuffix("https://i0.hdslb.com/bfs/archive/abc.jpg@976w_976h_1e_1c.webp")
        )
    }

    @Test
    fun `剥掉只换格式的后缀`() {
        assertEquals(
            "https://i0.hdslb.com/a.png",
            BiliUrls.stripScaleSuffix("https://i0.hdslb.com/a.png@.webp")
        )
    }

    @Test
    fun `剥掉只有质量裁剪段的后缀`() {
        assertEquals(
            "https://i0.hdslb.com/a.jpg",
            BiliUrls.stripScaleSuffix("https://i0.hdslb.com/a.jpg@1e_1c")
        )
    }

    @Test
    fun `没有后缀时原样返回`() {
        val url = "https://i0.hdslb.com/a.jpg"
        assertEquals(url, BiliUrls.stripScaleSuffix(url))
    }

    @Test
    fun `路径里的 at 符号不被当成后缀`() {
        // `@` 在最后一个 `/` 之前属路径（如 user@example.com），不可剥。
        val url = "https://i0.hdslb.com/user@example.com/a.jpg"
        assertEquals(url, BiliUrls.stripScaleSuffix(url))
        assertFalse(BiliUrls.hasScaleSuffix(url))
    }

    @Test
    fun `开头就是 at 符号时不当后缀`() {

        assertEquals("@480w", BiliUrls.stripScaleSuffix("@480w"))
    }

    @Test
    fun `无法识别的后缀不剥`() {
        // 不认识的后缀保守不动。
        val url = "https://i0.hdslb.com/a.jpg@unknown-param"
        assertEquals(url, BiliUrls.stripScaleSuffix(url))
        assertFalse(BiliUrls.hasScaleSuffix(url))
    }

    @Test
    fun `空的后缀段不剥`() {
        val url = "https://i0.hdslb.com/a.jpg@"
        assertEquals(url, BiliUrls.stripScaleSuffix(url))
        assertFalse(BiliUrls.hasScaleSuffix(url))
    }

    @Test
    fun `带 query 的后缀形态`() {
        // 后缀判定含 query，不匹配时不剥。
        val url = "https://i0.hdslb.com/a.jpg@480w.webp?x=1"

        assertEquals(url, BiliUrls.stripScaleSuffix(url))
    }

    // ---- hasScaleSuffix：与 strip 保持一致 ----

    @Test
    fun `hasScaleSuffix 与 strip 判定一致`() {
        val cases = listOf(
            "https://i0.hdslb.com/a.jpg@480w" to true,
            "https://i0.hdslb.com/a.jpg@976w_976h_1e_1c.webp" to true,
            "https://i0.hdslb.com/a.jpg@.webp" to true,
            "https://i0.hdslb.com/a.jpg" to false,
            "https://i0.hdslb.com/user@example.com/a.jpg" to false,
            "https://i0.hdslb.com/a.jpg@unknown" to false
        )
        for ((url, expected) in cases) {
            assertEquals("hasScaleSuffix($url)", expected, BiliUrls.hasScaleSuffix(url))
            // has 与 strip 判定须同源。
            assertEquals(
                "strip 与 has 不一致: $url",
                !expected,
                BiliUrls.stripScaleSuffix(url) == url
            )
        }
    }

    // ---- 组合：先剥后缀再规整 ----

    @Test
    fun `协议相对加缩放后缀的组合形态`() {

        val raw = "//i0.hdslb.com/bfs/archive/abc.jpg@320w.webp"
        assertEquals(
            "https://i0.hdslb.com/bfs/archive/abc.jpg",
            BiliUrls.stripScaleSuffix(BiliUrls.normalize(raw))
        )
    }

    @Test
    fun `多次剥离是幂等的`() {
        // 剥离幂等。
        val once = BiliUrls.stripScaleSuffix("https://i0.hdslb.com/a.jpg@480w")
        assertEquals(once, BiliUrls.stripScaleSuffix(once))
        assertTrue(BiliUrls.hasScaleSuffix("https://i0.hdslb.com/a.jpg@480w"))
        assertFalse(BiliUrls.hasScaleSuffix(once))
    }
}
