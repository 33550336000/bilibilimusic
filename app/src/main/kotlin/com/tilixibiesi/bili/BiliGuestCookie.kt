package com.tilixibiesi.bili

import com.tilixibiesi.data.BiliCookieStore
import com.tilixibiesi.network.HttpUtils
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog

import org.json.JSONObject

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 游客身份 Cookie（`buvid3` / `buvid4`）的获取。
 * 登录 Cookie 过期/被风控拒绝时，[BiliCookieStore.get] 的降级终点是游客身份而非空串；
 * 身份选用判定只在 [BiliCookieStore.get]，本对象只负责取号并交给 [BiliCookieStore.saveGuest] 落盘。
 * 取号有意绕过 [BiliRateLimit.guard]：登录身份刚被风控挡下时仍需能取到游客身份。
 * 格式契约见 [BiliCookieCodec]。
 */
object BiliGuestCookie {

    private const val TAG = "BiliGuestCookie"

    /** 未登录访客标识接口，B 站网页端用的就是它。 */
    private const val SPI_API = "https://api.bilibili.com/x/frontend/finger/spi"

    private const val TIMEOUT_MS = 8_000

    /** 同一时刻最多一个取号任务在飞，避免并发请求重复打接口。 */
    private val fetching = AtomicBoolean(false)

    /**
     * 启动时后台预热并落盘（[com.tilixibiesi.MyApplication.onCreate] 调用）；
     * 幂等不阻塞，失败只记日志，请求退化为匿名。
     */
    fun prefetch() {
        AppExecutors.io.execute { ensure() }
    }

    /**
     * 确保有一份游客身份并返回它；取不到返回空串。
     * **会打网络并阻塞**，只能在后台线程调用（[prefetch] 与搜索页失败重试均走 io 线程）。
     * 不记忆失败：下次调用仍会重试。
     */
    fun ensure(): String {
        BiliCookieStore.getGuest().takeIf { it.isNotEmpty() }?.let { return it }
        if (!fetching.compareAndSet(false, true)) {
            return BiliCookieStore.getGuest()
        }
        return try {
            val cookie = fetchCookie() ?: return ""
            BiliCookieStore.saveGuest(cookie)
            cookie
        } finally {
            fetching.set(false)
        }
    }

    private fun fetchCookie(): String? = try {
        parseSpi(HttpUtils.get(SPI_API, connectTimeout = TIMEOUT_MS, readTimeout = TIMEOUT_MS))
    } catch (e: Exception) {
        AppLog.d(TAG, "获取游客 Cookie 失败: ${e.message}")
        null
    }

    /**
     * 从 `/x/frontend/finger/spi` 响应里取 `buvid3` / `buvid4`，拼装规则见 [BiliCookieCodec.guestCookie]。
     * 两字段缺一即失败（B 站风控同时校验两者），返回 null 时调用方退化为匿名。
     */
    fun parseSpi(json: String): String? {
        val obj = JSONObject(json)
        if (obj.optInt("code", -1) != 0) return null
        val data = obj.optJSONObject("data") ?: return null
        val b3 = data.optString("b_3", "").trim()
        val b4 = data.optString("b_4", "").trim()
        if (b3.isEmpty() || b4.isEmpty()) return null
        return BiliCookieCodec.guestCookie(b3, b4)
    }
}
