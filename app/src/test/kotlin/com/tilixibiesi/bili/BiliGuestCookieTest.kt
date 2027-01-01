package com.tilixibiesi.bili

import com.tilixibiesi.data.BiliCookieStore

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliGuestCookie.parseSpi] 要求 buvid3/buvid4 齐全；[BiliCookieStore.isLoginIdentity]
 * 只以 SESSDATA 区分登录与游客身份，供 [BiliRateLimit] 决定摘 Cookie 还是锁闸门。
 */
class BiliGuestCookieTest {

    @Test
    fun `正常响应解析出 buvid3 与 buvid4`() {
        val json = """{"code":0,"data":{"b_3":"ABC-123infoc","b_4":"XYZ-456==="},"message":"ok"}"""
        assertEquals("buvid3=ABC-123infoc; buvid4=XYZ-456===", BiliGuestCookie.parseSpi(json))
    }

    @Test
    fun `缺 buvid4 不当作成功`() {
        // 残缺 Cookie 不可发给 B 站。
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

        val cookie = "SESSDATA=abc%2C1790000000%2Cdef%2A11; bili_jct=xyz; DedeUserID=42"
        assertTrue(BiliCookieStore.isLoginIdentity(cookie))
    }

    @Test
    fun `游客 Cookie 不是登录身份`() {
        // 游客 Cookie 非空，但风控语义等同匿名。
        val guest = "buvid3=ABC-123infoc; buvid4=XYZ-456==="
        assertFalse(BiliCookieStore.isLoginIdentity(guest))
    }

    @Test
    fun `空串不是登录身份`() {
        assertFalse(BiliCookieStore.isLoginIdentity(""))
    }

    @Test
    fun `带游客标识的登录 Cookie 仍算登录身份`() {
        // 判据是 SESSDATA，与是否带 buvid3 无关。
        val cookie = "buvid3=ABC; SESSDATA=abc; bili_jct=xyz"
        assertTrue(BiliCookieStore.isLoginIdentity(cookie))
    }
}
