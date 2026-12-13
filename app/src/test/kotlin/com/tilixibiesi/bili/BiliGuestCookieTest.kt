package com.tilixibiesi.bili

import com.tilixibiesi.data.BiliCookieStore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 游客 Cookie 的解析与"登录身份 / 游客身份"判定。
 *
 * ### 为什么值得测
 * 这两个判断各自决定一条回退路径的走向，判错的代价都很实际：
 *
 * - [BiliGuestCookie.parseSpi] 判错 → 要么把残缺的游客 Cookie 发给 B 站（实测只带
 *   `buvid3` 的残缺 Cookie 比不带更糟），要么白白丢掉本可以拿到的游客身份。
 * - [BiliCookieStore.isLoginIdentity] 判错 → 要么把游客请求当成"登录身份被风控"，
 *   于是 `BiliRateLimit.markLimited` 一直只摘 Cookie 不锁闸门（全局退避失效）；
 *   要么把登录请求当成游客，于是登录身份不被降级、故障无法自愈。
 */
class BiliGuestCookieTest {

    @Test
    fun `正常响应解析出 buvid3 与 buvid4`() {
        val json = """{"code":0,"data":{"b_3":"ABC-123infoc","b_4":"XYZ-456==="},"message":"ok"}"""
        assertEquals("buvid3=ABC-123infoc; buvid4=XYZ-456===", BiliGuestCookie.parseSpi(json))
    }

    @Test
    fun `缺 buvid4 不当作成功`() {
        // 只带 buvid3 的残缺 Cookie 会被风控当成缺字段，真机实测比不带更糟。
        val json = """{"code":0,"data":{"b_3":"ABC-123infoc","b_4":""}}"""
        assertNull(BiliGuestCookie.parseSpi(json))
    }

    @Test
    fun `缺 buvid3 不当作成功`() {
        val json = """{"code":0,"data":{"b_3":"","b_4":"XYZ"}}"""
        assertNull(BiliGuestCookie.parseSpi(json))
    }

    @Test
    fun `字段整个缺失也不崩`() {
        // 服务端少给字段是正常分支，必须是返回 null 而不是抛异常。
        assertNull(BiliGuestCookie.parseSpi("""{"code":0,"data":{}}"""))
        assertNull(BiliGuestCookie.parseSpi("""{"code":0}"""))
        assertNull(BiliGuestCookie.parseSpi("""{"code":-1,"message":"bad"}"""))
    }

    @Test
    fun `非零业务码不解析`() {
        val json = """{"code":-412,"data":{"b_3":"A","b_4":"B"}}"""
        assertNull(BiliGuestCookie.parseSpi(json))
    }

    @Test
    fun `空值会被 trim 掉`() {
        val json = """{"code":0,"data":{"b_3":" A ","b_4":" B "}}"""
        assertEquals("buvid3=A; buvid4=B", BiliGuestCookie.parseSpi(json))
    }

    @Test
    fun `登录 Cookie 是登录身份`() {
        // BiliLoginHelper 抽出来的登录 Cookie 形态。
        val cookie = "SESSDATA=abc%2C1790000000%2Cdef%2A11; bili_jct=xyz; DedeUserID=42"
        assertTrue(BiliCookieStore.isLoginIdentity(cookie))
    }

    @Test
    fun `游客 Cookie 不是登录身份`() {
        // 关键边界：游客身份非空，但它在风控语义上与匿名同类。
        val guest = "buvid3=ABC-123infoc; buvid4=XYZ-456==="
        assertFalse(BiliCookieStore.isLoginIdentity(guest))
    }

    @Test
    fun `空串不是登录身份`() {
        assertFalse(BiliCookieStore.isLoginIdentity(""))
    }

    @Test
    fun `带游客标识的登录 Cookie 仍算登录身份`() {
        // 真实登录 Cookie 里常同时带 buvid3；判据必须是"有没有 SESSDATA"，
        // 而不是"有没有 buvid3"，否则会把登录身份误判成游客。
        val cookie = "buvid3=ABC; SESSDATA=abc; bili_jct=xyz"
        assertTrue(BiliCookieStore.isLoginIdentity(cookie))
    }
}
