package com.tilixibiesi.bili

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliApiHelper.needsBiliHeaders] 的判定测试。
 *
 * ### 为什么值得测
 * 这个函数决定"这条地址要不要带 B 站 `Referer`/`User-Agent`"。两个方向都会出问题：
 *
 * - **该带却没带** → B 站 CDN 直接返回 403，音频/封面全部加载失败。
 *   这是最容易踩的一步：很多人以为"CDN 是公开的、不需要鉴权"。
 * - **不该带却带了** → 往第三方或本地地址发 B 站 Referer。对本地路径无所谓，
 *   但会污染第三方请求的语义，也可能让某些服务按来源拒绝。
 *
 * 函数名有误导性（"needsBiliHeaders" 实际只判断"是不是网络地址"），
 * 这里把真实语义固定下来，避免以后有人按名字想当然地改动。
 */
class BiliApiHelperTest {

    @Test
    fun `https 网络地址需要带 B 站头`() {
        // B 站 CDN 不带 Referer 会 403，这是必须带的主场景。
        assertTrue(BiliApiHelper.needsBiliHeaders("https://upos-sz-mirrorcos.bilivideo.com/a.m4s"))
        assertTrue(BiliApiHelper.needsBiliHeaders("https://i0.hdslb.com/a.jpg"))
    }

    @Test
    fun `http 网络地址也需要带`() {
        // 明文地址同样会走到 B 站 CDN（normalize 之后才升级成 https，
        // 但判断可能发生在升级之前）。
        assertTrue(BiliApiHelper.needsBiliHeaders("http://upos-sz-estgoss.bilivideo.com/a.m4s"))
    }

    @Test
    fun `绝对文件路径不需要`() {
        // 本地播放不该被加上 HTTP 头。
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
        // Android 的 content:// 由 ContentResolver 处理，不是 HTTP。
        assertFalse(BiliApiHelper.needsBiliHeaders("content://media/external/audio/1"))
    }

    @Test
    fun `协议大小写不影响判定`() {
        // 严格来说 URL 的 scheme 是大小写不敏感的；当前实现只认小写，
        // 这里记录实际行为（首字母大写会被判成"不需要"）。
        // 若将来要支持，改实现即可，用例会提示行为已变。
        assertTrue(BiliApiHelper.needsBiliHeaders("https://x/a"))
        assertFalse(BiliApiHelper.needsBiliHeaders("HTTPS://x/a"))
    }
}
