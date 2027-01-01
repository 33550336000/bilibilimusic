package com.tilixibiesi.bili

import com.tilixibiesi.network.HttpRequestDefaults
import com.tilixibiesi.network.HttpUtils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import java.io.IOException

/**
 * [BiliJsonApi] 的请求骨架与风控策略表：412/风控页记账、`wasCookieSent` 身份判定、
 * `markOk` 退避恢复按调用点策略分流，策略表与调用点必须一致。
 * 纯 JVM 测试，通过 [BiliJsonApi.Runtime] 假实现驱动，不发网络。
 */
class BiliJsonApiTest {

    // ---- 假 Runtime ----

    private class Recorder {
        var guarded = 0
        var guardThrows = false
        var getCalls = 0
        var retryCalls = 0
        var lastMaxRetries = -1
        var lastTimeout = -1
        var lastHeaders: Map<String, String> = emptyMap()
        var body: String = ""
        var requestError: Exception? = null
        val businessNotes = ArrayList<Int>()
        var okNotes = 0
        val httpNotes = ArrayList<Boolean?>()
        var parseCalls = 0

        fun runtime(): BiliJsonApi.Runtime = BiliJsonApi.Runtime(
            guard = {
                guarded++
                if (guardThrows) throw HttpUtils.RateLimitedException()
            },
            getOnce = { _, headers, timeoutMs ->
                getCalls++
                lastHeaders = headers
                lastTimeout = timeoutMs
                requestError?.let { throw it }
                body
            },
            getWithRetry = { _, headers, maxRetries, timeoutMs ->
                retryCalls++
                lastHeaders = headers
                lastMaxRetries = maxRetries
                lastTimeout = timeoutMs
                requestError?.let { throw it }
                body
            },
            noteBusinessCode = { code -> businessNotes.add(code) },
            markOk = { okNotes++ },
            noteHttpRateLimit = { wasCookieSent -> httpNotes.add(wasCookieSent) }
        )
    }

    private fun exec(
        policy: BiliJsonApi.Policy,
        rec: Recorder,
        cookie: String = "SESSDATA=abc; bili_jct=def",
        parse: (org.json.JSONObject) -> String = { it.optString("data") }
    ): BiliJsonApi.Outcome = BiliJsonApi.request(
        policy = policy,
        url = "https://api.bilibili.com/x/test",
        headers = BiliRequestHeaders.cookieOnly(cookie),
        cookie = cookie,
        parse = {
            rec.parseCalls++
            parse(it)
        },
        runtime = rec.runtime()
    )

    // ---- 请求骨架：顺序与结果映射 ----

    @Test
    fun `成功时 guard 一次、走重试请求、按策略 markOk 并 parse`() {
        val rec = Recorder()
        rec.body = """{"code":0,"data":"hello"}"""
        val outcome = exec(BiliJsonApi.Policies.SEARCH_VIDEOS, rec)
        assertTrue(outcome is BiliJsonApi.Outcome.Ok)
        assertEquals("hello", (outcome as BiliJsonApi.Outcome.Ok).value)
        assertEquals(1, rec.guarded)
        assertEquals(1, rec.retryCalls)
        assertEquals(0, rec.getCalls)
        assertEquals(1, rec.okNotes)
        assertTrue(rec.businessNotes.isEmpty())
        assertTrue(rec.httpNotes.isEmpty())
        assertEquals(1, rec.parseCalls)
    }

    @Test
    fun `不重试的策略走 get，重试策略走 getWithRetry 并传 maxRetries`() {
        val noRetry = Recorder().apply { body = """{"code":0,"data":"a"}""" }
        exec(BiliJsonApi.Policies.NAV, noRetry)
        assertEquals(1, noRetry.getCalls)
        assertEquals(0, noRetry.retryCalls)

        val retry = Recorder().apply { body = """{"code":0,"data":"a"}""" }
        exec(BiliJsonApi.Policies.SEARCH_VIDEOS, retry)
        assertEquals(0, retry.getCalls)
        assertEquals(1, retry.retryCalls)
        assertEquals(BiliJsonApi.Policies.SEARCH_VIDEOS.maxRetries, retry.lastMaxRetries)

        val retry2 = Recorder().apply { body = """{"code":0,"data":"a"}""" }
        exec(BiliJsonApi.Policies.MUSIC_ZONE, retry2)
        assertEquals(2, retry2.lastMaxRetries)
    }

    @Test
    fun `超时按策略传入`() {
        val rec = Recorder().apply { body = """{"code":0,"data":"a"}""" }
        exec(BiliJsonApi.Policies.VIDEO_PLAY_INFO, rec)
        assertEquals(8_000, rec.lastTimeout)

        val rec2 = Recorder().apply { body = """{"code":0,"data":"a"}""" }
        exec(BiliJsonApi.Policies.SUBTITLE_TRACKS, rec2)
        assertEquals(10_000, rec2.lastTimeout)
    }

    @Test
    fun `guard 拦截时请求不发出、返回 RateLimited`() {
        val rec = Recorder().apply {
            guardThrows = true
            body = """{"code":0}"""
        }
        val outcome = exec(BiliJsonApi.Policies.SEARCH_VIDEOS, rec)
        assertTrue(outcome is BiliJsonApi.Outcome.RateLimited)
        assertEquals(1, rec.guarded)
        assertEquals(0, rec.getCalls)
        assertEquals(0, rec.retryCalls)
        assertEquals(0, rec.parseCalls)
        assertTrue(rec.businessNotes.isEmpty())
        assertEquals(0, rec.okNotes)
        assertTrue(rec.httpNotes.isEmpty())
    }

    @Test
    fun `业务码非 0 默认不 parse，按策略 noteBusinessCode`() {
        val rec = Recorder()
        rec.body = """{"code":-412,"data":"ignored"}"""
        val outcome = exec(BiliJsonApi.Policies.SEARCH_VIDEOS, rec)
        assertTrue(outcome is BiliJsonApi.Outcome.BusinessError)
        assertEquals(-412, (outcome as BiliJsonApi.Outcome.BusinessError).code)
        assertEquals(listOf(-412), rec.businessNotes)
        assertEquals(0, rec.parseCalls)
        assertEquals(0, rec.okNotes)
    }

    @Test
    fun `不记业务码的策略即使非 0 也不 noteBusinessCode`() {
        val rec = Recorder()
        rec.body = """{"code":-412,"data":null}"""
        val outcome = exec(BiliJsonApi.Policies.VIDEO_DETAIL, rec)
        assertTrue(outcome is BiliJsonApi.Outcome.BusinessError)
        assertTrue(rec.businessNotes.isEmpty())
        assertEquals(0, rec.okNotes)
    }

    @Test
    fun `NAV 业务码非 0 仍 parse 并返回原始 code`() {
        // BiliAuthApi.nav 需把 -101 等错误码连同 data 交给 MePage。
        val rec = Recorder()
        rec.body = """{"code":-101,"data":{"uname":"","face":"","mid":0}}"""
        val outcome = exec(BiliJsonApi.Policies.NAV, rec) { obj ->
            "code=${obj.optInt("code")}"
        }
        assertTrue(outcome is BiliJsonApi.Outcome.Ok)
        assertEquals("code=-101", (outcome as BiliJsonApi.Outcome.Ok).value)
        assertEquals(listOf(-101), rec.businessNotes)
        assertEquals(1, rec.parseCalls)
        assertEquals(0, rec.okNotes)
    }

    @Test
    fun `缺 code 字段时使用调用点历史缺省值`() {
        val nav = Recorder().apply { body = """{"data":{}}""" }
        val navOutcome = exec(BiliJsonApi.Policies.NAV, nav)
        assertTrue(navOutcome is BiliJsonApi.Outcome.Ok)
        // NAV 缺 code 按缺省 -1 记账，对 BiliRateLimit 无副作用。
        assertEquals(listOf(-1), nav.businessNotes)

        val detail = Recorder().apply { body = """{"data":{}}""" }
        val detailOutcome = exec(BiliJsonApi.Policies.VIDEO_DETAIL, detail)
        assertTrue(detailOutcome is BiliJsonApi.Outcome.BusinessError)
        // defaultCode=-1 且未开业务码记账：非 0 直接失败。
        assertEquals(-1, (detailOutcome as BiliJsonApi.Outcome.BusinessError).code)
        assertTrue(detail.businessNotes.isEmpty())
    }

    @Test
    fun `JSON 解析失败与 parse 抛错都归为 Failed 不记账`() {
        val badJson = Recorder().apply { body = "<html>not json</html>" }
        val badOutcome = exec(BiliJsonApi.Policies.NAV, badJson)
        assertTrue(badOutcome is BiliJsonApi.Outcome.Failed)
        assertTrue(badJson.businessNotes.isEmpty())
        assertTrue(badJson.httpNotes.isEmpty())

        val parseThrows = Recorder().apply { body = """{"code":0,"data":1}""" }
        val parseOutcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.NAV,
            url = "https://api.bilibili.com/x/test",
            headers = emptyMap(),
            cookie = "SESSDATA=abc",
            parse = { throw IllegalStateException("boom") },
            runtime = parseThrows.runtime()
        )
        assertTrue(parseOutcome is BiliJsonApi.Outcome.Failed)
        assertEquals("boom", (parseOutcome as BiliJsonApi.Outcome.Failed).cause?.message)
    }

    // ---- HTTP 失败映射 ----

    @Test
    fun `HTTP 412 按策略 noteHttpRateLimit，NAV 显式传 true`() {
        val rec = Recorder().apply { requestError = HttpUtils.HttpStatusException(412, "") }
        val outcome = exec(BiliJsonApi.Policies.NAV, rec)
        assertTrue(outcome is BiliJsonApi.Outcome.HttpError)
        val err = outcome as BiliJsonApi.Outcome.HttpError
        assertEquals(412, err.statusCode)
        assertTrue(err.isRateLimited)
        assertEquals(listOf<Boolean?>(true), rec.httpNotes)
        assertEquals(0, rec.parseCalls)
        assertEquals(0, rec.okNotes)
    }

    @Test
    fun `HTTP 412 搜索按 cookie 身份显式传 wasCookieSent`() {

        val login = Recorder().apply { requestError = HttpUtils.HttpStatusException(412, "") }
        exec(
            BiliJsonApi.Policies.SEARCH_VIDEOS,
            login,
            cookie = "SESSDATA=abc; bili_jct=def; DedeUserID=42"
        )
        assertEquals(listOf<Boolean?>(true), login.httpNotes)

        // 游客 Cookie 非空但非登录身份 → false。
        val guest = Recorder().apply { requestError = HttpUtils.HttpStatusException(412, "") }
        exec(
            BiliJsonApi.Policies.SEARCH_VIDEOS,
            guest,
            cookie = "buvid3=ABC; buvid4=XYZ"
        )
        assertEquals(listOf<Boolean?>(false), guest.httpNotes)


        val anon = Recorder().apply { requestError = HttpUtils.HttpStatusException(412, "") }
        exec(BiliJsonApi.Policies.SEARCH_VIDEOS, anon, cookie = "")
        assertEquals(listOf<Boolean?>(false), anon.httpNotes)
    }

    @Test
    fun `历史推断策略传 null 交给 BiliRateLimit 推断`() {
        val rec = Recorder().apply { requestError = HttpUtils.HttpStatusException(412, "") }
        exec(BiliJsonApi.Policies.LYRIC_MUSIC_ID, rec)
        assertEquals(listOf<Boolean?>(null), rec.httpNotes)

        val rec2 = Recorder().apply { requestError = HttpUtils.HttpStatusException(412, "") }
        exec(BiliJsonApi.Policies.VIDEO_PLAY_INFO, rec2)
        assertEquals(listOf<Boolean?>(null), rec2.httpNotes)
    }

    @Test
    fun `HTTP 403 与 5xx 不算风控、不记账`() {
        for (status in listOf(403, 500, 503, 429)) {
            val rec = Recorder().apply { requestError = HttpUtils.HttpStatusException(status, "") }
            val outcome = exec(BiliJsonApi.Policies.SEARCH_VIDEOS, rec)
            assertTrue(outcome is BiliJsonApi.Outcome.HttpError)
            val err = outcome as BiliJsonApi.Outcome.HttpError
            assertEquals(status, err.statusCode)
            assertFalse(err.isRateLimited)
            assertTrue("HTTP $status 不应触发 noteHttpRateLimit", rec.httpNotes.isEmpty())
        }
    }

    @Test
    fun `HTTP 200 HTML 风控页按风控记账`() {
        val rec = Recorder().apply {
            requestError = HttpUtils.RateLimitPageException("<!DOCTYPE html>")
        }
        val outcome = exec(BiliJsonApi.Policies.NAV, rec)
        assertTrue(outcome is BiliJsonApi.Outcome.HttpError)
        val err = outcome as BiliJsonApi.Outcome.HttpError
        assertEquals(200, err.statusCode)
        assertTrue(err.isRateLimited)
        assertEquals(listOf<Boolean?>(true), rec.httpNotes)
        assertEquals(0, rec.parseCalls)
    }

    @Test
    fun `playurl 两段历史不记账的策略保持不 noteHttpRateLimit`() {
        val dash = Recorder().apply { requestError = HttpUtils.HttpStatusException(412, "") }
        val dashOutcome = exec(BiliJsonApi.Policies.AUDIO_URLS_DASH, dash)
        assertTrue(dashOutcome is BiliJsonApi.Outcome.HttpError)
        assertTrue("dash playurl 历史上不记风控账", dash.httpNotes.isEmpty())
        assertEquals(0, dash.okNotes)

        val durl = Recorder().apply { requestError = HttpUtils.HttpStatusException(412, "") }
        val durlOutcome = exec(BiliJsonApi.Policies.AUDIO_URLS_DURL, durl)
        assertTrue(durlOutcome is BiliJsonApi.Outcome.HttpError)
        assertTrue("durl playurl 历史上不记风控账", durl.httpNotes.isEmpty())
    }

    @Test
    fun `网络异常不记账并归为 Failed`() {
        val rec = Recorder().apply { requestError = java.net.SocketTimeoutException("timeout") }
        val outcome = exec(BiliJsonApi.Policies.SEARCH_VIDEOS, rec)
        assertTrue(outcome is BiliJsonApi.Outcome.Failed)
        assertTrue(rec.httpNotes.isEmpty())
        assertTrue(rec.businessNotes.isEmpty())
        assertEquals(0, rec.okNotes)
    }

    @Test
    fun `请求头原样传给 HttpUtils`() {
        val rec = Recorder().apply { body = """{"code":0,"data":"a"}""" }
        BiliJsonApi.request(
            policy = BiliJsonApi.Policies.SEARCH_VIDEOS,
            url = "https://api.bilibili.com/x/test",
            headers = BiliRequestHeaders.cookieOnly("SESSDATA=abc"),
            cookie = "SESSDATA=abc",
            parse = { it.optString("data") },
            runtime = rec.runtime()
        )
        assertEquals(mapOf("Cookie" to "SESSDATA=abc"), rec.lastHeaders)

        // Referer/UA 由 HttpUtils 默认头补上，调用点不重复写。
        val rec2 = Recorder().apply { body = """{"code":0,"data":"a"}""" }
        BiliJsonApi.request(
            policy = BiliJsonApi.Policies.SEARCH_VIDEOS,
            url = "https://api.bilibili.com/x/test",
            headers = BiliRequestHeaders.cookieOnly(""),
            cookie = "",
            parse = { it.optString("data") },
            runtime = rec2.runtime()
        )
        assertTrue(rec2.lastHeaders.isEmpty())
    }

    // ---- 纯函数 ----

    @Test
    fun `httpFailureCode 风控与非风控取不同错误码`() {
        assertEquals(
            BiliAuthApi.CODE_RATE_LIMITED,
            BiliJsonApi.httpFailureCode(true, BiliAuthApi.CODE_RATE_LIMITED, -1)
        )
        assertEquals(-1, BiliJsonApi.httpFailureCode(false, BiliAuthApi.CODE_RATE_LIMITED, -1))
    }

    @Test
    fun `readBusinessCode 缺字段返回传入缺省值`() {
        assertEquals(0, BiliJsonApi.readBusinessCode(org.json.JSONObject("{}"), 0))
        assertEquals(-1, BiliJsonApi.readBusinessCode(org.json.JSONObject("{}"), -1))
        assertEquals(-412, BiliJsonApi.readBusinessCode(org.json.JSONObject("""{"code":-412}"""), 0))
        assertEquals(0, BiliJsonApi.readBusinessCode(org.json.JSONObject("""{"code":0}"""), -1))
    }

    @Test
    fun `resolveWasCookieSent 按策略解析`() {
        val loginOnly: (String) -> Boolean = { it.contains("SESSDATA=") }
        assertEquals(
            true,
            BiliJsonApi.resolveWasCookieSent(BiliJsonApi.Policies.NAV, "anything", loginOnly)
        )
        assertEquals(
            true,
            BiliJsonApi.resolveWasCookieSent(
                BiliJsonApi.Policies.SEARCH_VIDEOS,
                "SESSDATA=abc",
                loginOnly
            )
        )
        assertEquals(
            false,
            BiliJsonApi.resolveWasCookieSent(
                BiliJsonApi.Policies.SEARCH_VIDEOS,
                "buvid3=abc; buvid4=def",
                loginOnly
            )
        )
        assertNull(
            BiliJsonApi.resolveWasCookieSent(
                BiliJsonApi.Policies.LYRIC_MUSIC_ID,
                "SESSDATA=abc",
                loginOnly
            )
        )
    }

    // ---- 策略表：与调用点风控契约一致 ----

    @Test
    fun `策略表 guard 与记账开关符合各调用点现状`() {

        val all = listOf(
            BiliJsonApi.Policies.NAV,
            BiliJsonApi.Policies.RESOLVE_CID,
            BiliJsonApi.Policies.SEARCH_VIDEOS,
            BiliJsonApi.Policies.AUDIO_URLS_DASH,
            BiliJsonApi.Policies.AUDIO_URLS_DURL,
            BiliJsonApi.Policies.VIDEO_DETAIL,
            BiliJsonApi.Policies.PLAY_URLS,
            BiliJsonApi.Policies.LYRIC_MUSIC_ID,
            BiliJsonApi.Policies.LYRIC_MV,
            BiliJsonApi.Policies.SUBTITLE_TRACKS,
            BiliJsonApi.Policies.MUSIC_ZONE,
            BiliJsonApi.Policies.VIDEO_PLAY_INFO
        )
        assertTrue(all.all { it.guard })

        // 业务码记账仅 NAV、搜索、音乐区。
        assertEquals(3, all.count { it.noteBusinessCode })
        assertTrue(BiliJsonApi.Policies.NAV.noteBusinessCode)
        assertTrue(BiliJsonApi.Policies.SEARCH_VIDEOS.noteBusinessCode)
        assertTrue(BiliJsonApi.Policies.MUSIC_ZONE.noteBusinessCode)

        assertEquals(2, all.count { it.markOk })
        assertTrue(BiliJsonApi.Policies.SEARCH_VIDEOS.markOk)
        assertTrue(BiliJsonApi.Policies.MUSIC_ZONE.markOk)
        assertFalse(BiliJsonApi.Policies.NAV.markOk)
        assertFalse(BiliJsonApi.Policies.VIDEO_DETAIL.markOk)
    }

    @Test
    fun `策略表 noteHttpRateLimit 与 wasCookieSent 对照`() {
        // 两段 playurl 不开 HTTP 风控记账。
        assertFalse(BiliJsonApi.Policies.AUDIO_URLS_DASH.noteHttpRateLimit)
        assertFalse(BiliJsonApi.Policies.AUDIO_URLS_DURL.noteHttpRateLimit)


        assertTrue(BiliJsonApi.Policies.NAV.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.RESOLVE_CID.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.SEARCH_VIDEOS.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.VIDEO_DETAIL.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.PLAY_URLS.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.LYRIC_MUSIC_ID.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.LYRIC_MV.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.SUBTITLE_TRACKS.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.MUSIC_ZONE.noteHttpRateLimit)
        assertTrue(BiliJsonApi.Policies.VIDEO_PLAY_INFO.noteHttpRateLimit)


        assertEquals(BiliJsonApi.CookieSent.ALWAYS_LOGIN, BiliJsonApi.Policies.NAV.wasCookieSent)
        assertEquals(
            BiliJsonApi.CookieSent.FROM_REQUEST_COOKIE,
            BiliJsonApi.Policies.SEARCH_VIDEOS.wasCookieSent
        )
        assertEquals(
            BiliJsonApi.CookieSent.FROM_REQUEST_COOKIE,
            BiliJsonApi.Policies.RESOLVE_CID.wasCookieSent
        )
        assertEquals(
            BiliJsonApi.CookieSent.FROM_REQUEST_COOKIE,
            BiliJsonApi.Policies.VIDEO_DETAIL.wasCookieSent
        )
        assertEquals(
            BiliJsonApi.CookieSent.FROM_REQUEST_COOKIE,
            BiliJsonApi.Policies.PLAY_URLS.wasCookieSent
        )
        assertEquals(BiliJsonApi.CookieSent.INFER, BiliJsonApi.Policies.MUSIC_ZONE.wasCookieSent)
        assertEquals(
            BiliJsonApi.CookieSent.INFER,
            BiliJsonApi.Policies.LYRIC_MUSIC_ID.wasCookieSent
        )
        assertEquals(
            BiliJsonApi.CookieSent.INFER,
            BiliJsonApi.Policies.VIDEO_PLAY_INFO.wasCookieSent
        )
        assertEquals(
            BiliJsonApi.CookieSent.INFER,
            BiliJsonApi.Policies.SUBTITLE_TRACKS.wasCookieSent
        )


        assertFalse(BiliJsonApi.Policies.RESOLVE_CID.noteBusinessCode)
        assertFalse(BiliJsonApi.Policies.RESOLVE_CID.markOk)
    }

    // ---- 请求头 ----

    @Test
    fun `apiHeaders 带 Referer、桌面 UA 与非空 Cookie`() {
        val withCookie = BiliRequestHeaders.apiHeaders("SESSDATA=abc")
        assertEquals("https://www.bilibili.com/", withCookie["Referer"])
        assertEquals(HttpRequestDefaults.DESKTOP_CHROME_UA, withCookie["User-Agent"])
        assertEquals("SESSDATA=abc", withCookie["Cookie"])
        assertEquals(3, withCookie.size)

        val withoutCookie = BiliRequestHeaders.apiHeaders("")
        assertFalse(withoutCookie.containsKey("Cookie"))
        assertEquals(2, withoutCookie.size)
    }

    @Test
    fun `cookieOnly 空串不带 Cookie，非空只带 Cookie`() {
        assertTrue(BiliRequestHeaders.cookieOnly("").isEmpty())
        assertEquals(mapOf("Cookie" to "buvid3=A"), BiliRequestHeaders.cookieOnly("buvid3=A"))
    }

    // ---- Cookie codec：精确字符串是契约 ----

    @Test
    fun `游客 Cookie 拼接格式不变`() {
        assertEquals(
            "buvid3=ABC-123infoc; buvid4=XYZ-456===",
            BiliCookieCodec.guestCookie("ABC-123infoc", "XYZ-456===")
        )
    }

    @Test
    fun `登录 Cookie 字段顺序与空值占位保持不变`() {
        val raw = "SESSDATA=abc%2C123; bili_jct=jct; DedeUserID=42; DedeUserID__ckMd5=md5; sid=s1"
        assertEquals(
            "SESSDATA=abc%2C123; bili_jct=jct; DedeUserID=42; DedeUserID__ckMd5=md5; sid=s1",
            BiliCookieCodec.loginCookie(raw)
        )
        // 可选字段缺失保留空占位。
        val minimal = "bili_jct=jct; SESSDATA=abc"
        assertEquals(
            "SESSDATA=abc; bili_jct=jct; DedeUserID=; DedeUserID__ckMd5=; sid=",
            BiliCookieCodec.loginCookie(minimal)
        )

        assertNull(BiliCookieCodec.loginCookie("SESSDATA=abc; DedeUserID=42"))
        assertNull(BiliCookieCodec.loginCookie("bili_jct=jct; DedeUserID=42"))
        assertNull(BiliCookieCodec.loginCookie(""))
        assertNull(BiliCookieCodec.loginCookie("SESSDATA=; bili_jct=;"))
    }

    @Test
    fun `extractValue 取字段并 trim`() {
        assertEquals("abc", BiliCookieCodec.extractValue("SESSDATA= abc ; bili_jct=j", "SESSDATA"))
        assertEquals("x", BiliCookieCodec.extractValue("bili_jct=x", "bili_jct"))
        assertNull(BiliCookieCodec.extractValue("bili_jct=x", "SESSDATA"))
        assertNull(BiliCookieCodec.extractValue("", "SESSDATA"))
    }

    // ---- 调用点入参短路：不联网的分支保持原返回值 ----

    @Test
    fun `空 Cookie 的 nav 直接返回未登录、不发请求`() {
        val nav = BiliAuthApi.nav("")
        assertEquals(BiliAuthApi.CODE_NOT_LOGIN, nav.code)
        assertNull(nav.uname)
        assertNull(nav.face)
        assertEquals(0L, nav.mid)
        assertEquals(BiliAuthApi.CODE_NOT_LOGIN, BiliAuthApi.navCode(""))
    }

    @Test
    fun `字幕与音乐区对非法入参直接返回空、不发请求`() {
        assertTrue(BiliSubtitleHelper.fetchTracks("", 123L).isEmpty())
        assertTrue(BiliSubtitleHelper.fetchTracks("BV1xx", 0L).isEmpty())
        assertTrue(BiliMusicZone.fetchPage(0).isEmpty())
        assertTrue(BiliMusicZone.fetchPage(-5).isEmpty())
        assertTrue(BiliMusicZone.fetchPage(Int.MAX_VALUE).isEmpty())
        assertNull(BiliLyricHelper.fetch("", 0L))
        assertNull(BiliLyricHelper.fetch("BV1xx", 0L))
    }

    @Test
    fun `fold 默认映射失败分支到回退值、成功分支取 value`() {
        val ok: BiliJsonApi.Outcome = BiliJsonApi.Outcome.Ok("ok")
        val business: BiliJsonApi.Outcome = BiliJsonApi.Outcome.BusinessError(-1)
        val http: BiliJsonApi.Outcome = BiliJsonApi.Outcome.HttpError(500, false)
        val rateLimited: BiliJsonApi.Outcome = BiliJsonApi.Outcome.RateLimited
        val failed: BiliJsonApi.Outcome = BiliJsonApi.Outcome.Failed(IOException("boom"))

        assertEquals("ok", ok.fold<String?>(fallback = null))
        assertNull(business.fold<String?>(fallback = null))
        assertNull(http.fold<String?>(fallback = null))
        assertNull(rateLimited.fold<String?>(fallback = null))
        assertNull(failed.fold<String?>(fallback = null))
    }
}
