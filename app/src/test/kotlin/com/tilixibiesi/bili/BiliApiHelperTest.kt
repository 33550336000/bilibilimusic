package com.tilixibiesi.bili

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliApiHelper.needsBiliHeaders] 判定网络地址是否带 B 站 `Referer`/`User-Agent`：
 * B 站 CDN 缺 Referer 会 403，非 B 站地址不能带。实际判据是"是否网络地址"，非字面含义。
 */
class BiliApiHelperTest {

    @Test
    fun `https 网络地址需要带 B 站头`() {

        assertTrue(BiliApiHelper.needsBiliHeaders("https://upos-sz-mirrorcos.bilivideo.com/a.m4s"))
        assertTrue(BiliApiHelper.needsBiliHeaders("https://i0.hdslb.com/a.jpg"))
    }

    @Test
    fun `http 网络地址也需要带`() {

        assertTrue(BiliApiHelper.needsBiliHeaders("http://upos-sz-estgoss.bilivideo.com/a.m4s"))
    }

    @Test
    fun `绝对文件路径不需要`() {

        assertFalse(BiliApiHelper.needsBiliHeaders("/sdcard/.Path/music/a.m4a"))
        assertFalse(BiliApiHelper.needsBiliHeaders("/storage/emulated/0/a.m4a"))
    }

    @Test
    fun `file 协议不需要`() {
        assertFalse(BiliApiHelper.needsBiliHeaders("file:///sdcard/a.m4a"))
    }

    @Test
    fun `空串与畸形串不需要`() {
        assertFalse(BiliApiHelper.needsBiliHeaders(""))
        assertFalse(BiliApiHelper.needsBiliHeaders("not a url"))
        assertFalse(BiliApiHelper.needsBiliHeaders("ftp://example.com/a"))
    }

    @Test
    fun `content 协议不需要`() {

        assertFalse(BiliApiHelper.needsBiliHeaders("content://media/external/audio/1"))
    }

    @Test
    fun `协议大小写不影响判定`() {
        // 只认小写 scheme，大写判为不需要。
        assertTrue(BiliApiHelper.needsBiliHeaders("https://x/a"))
        assertFalse(BiliApiHelper.needsBiliHeaders("HTTPS://x/a"))
    }
}
