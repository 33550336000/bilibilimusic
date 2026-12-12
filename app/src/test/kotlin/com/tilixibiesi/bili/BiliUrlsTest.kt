package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliUrls] 的地址规整测试。
 *
 * ### 为什么值得测
 * 这些规则以前在 6 个文件里各写了一遍，改一处漏五处。它们有两个"错了不报错、
 * 只表现为功能异常"的典型：
 *
 * 1. **协议补全**漏了 → Android 9+ 明文策略直接拦掉请求，封面/音频全失败；
 * 2. **缩放后缀**误判 → 给已经带 `@480w.webp` 的地址再拼一次，CDN 返回 404，
 *    封面永远出不来（注释里记录了这个真实踩坑）。
 *
 * 尤其 [BiliUrls.stripScaleSuffix] 的难点是**区分"`@` 是缩放后缀"还是"`@` 是路径
 * 的一部分"**——用户名、邮箱式路径里都可能出现 `@`，判错就会把 URL 截断成废地址。
 */
class BiliUrlsTest {

    // ---- normalize：协议补全与升级 ----

    @Test
    fun `协议相对地址补上 https`() {
        // 封面接口最常见的形态，不补协议在 Android 上直接无法加载。
        assertEquals(
            "https://i0.hdslb.com/bfs/archive/a.jpg",
            BiliUrls.normalize("//i0.hdslb.com/bfs/archive/a.jpg")
        )
    }

    @Test
    fun `http 地址升级为 https`() {
        // Android 9+ 默认禁明文流量，不升级就是"封面/音频永远加载失败"。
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
        // normalize 的约定是"空进空出"，便于调用方直接用返回值。
        assertEquals("", BiliUrls.normalize(""))
    }

    @Test
    fun `本地路径不受影响`() {
        // 文件模式播的是磁盘路径，不能被改成 https。
        assertEquals("/sdcard/music/a.m4a", BiliUrls.normalize("/sdcard/music/a.m4a"))
        assertEquals("file:///sdcard/a.m4a", BiliUrls.normalize("file:///sdcard/a.m4a"))
    }

    @Test
    fun `normalizeOrNull 把空串转成 null`() {
        // 模型里的 coverUrl 是 String?，用空串会让"有没有封面"的判断变复杂。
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
        // 这是封面接口的真实形态，也是当初踩坑的那一个。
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
        // 关键边界：`@` 出现在最后一个 `/` 之前，说明它是路径的一部分（例如
        // `.../user@example.com/a.jpg`），截断它会把地址变成废的。
        val url = "https://i0.hdslb.com/user@example.com/a.jpg"
        assertEquals(url, BiliUrls.stripScaleSuffix(url))
        assertFalse(BiliUrls.hasScaleSuffix(url))
    }

    @Test
    fun `开头就是 at 符号时不当后缀`() {
        // at <= 0 的保护：`@480w` 这种畸形串不该被切成空串。
        assertEquals("@480w", BiliUrls.stripScaleSuffix("@480w"))
    }

    @Test
    fun `无法识别的后缀不剥`() {
        // 宽松匹配的前提是"不认识的就不动"：宁可走原图，也不能截出坏地址。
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
        // 实际地址可能带 `?` 之后的内容；后缀判定只看 `@` 之后到结尾，
        // 这里确认它不会被 query 干扰而误判。
        val url = "https://i0.hdslb.com/a.jpg@480w.webp?x=1"
        // `480w.webp?x=1` 不匹配后缀规则 → 不剥（保守，避免截出坏地址）。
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
            // 两者必须同源：只有 has 为 false 时 strip 才应原样返回。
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
        // 这是封面接口真实返回的形态之一：既要补协议，又要剥后缀。
        val raw = "//i0.hdslb.com/bfs/archive/abc.jpg@320w.webp"
        assertEquals(
            "https://i0.hdslb.com/bfs/archive/abc.jpg",
            BiliUrls.stripScaleSuffix(BiliUrls.normalize(raw))
        )
    }

    @Test
    fun `多次剥离是幂等的`() {
        // 调用方可能在一条链路上重复调用；第二次必须不再变化。
        val once = BiliUrls.stripScaleSuffix("https://i0.hdslb.com/a.jpg@480w")
        assertEquals(once, BiliUrls.stripScaleSuffix(once))
        assertTrue(BiliUrls.hasScaleSuffix("https://i0.hdslb.com/a.jpg@480w"))
        assertFalse(BiliUrls.hasScaleSuffix(once))
    }
}
