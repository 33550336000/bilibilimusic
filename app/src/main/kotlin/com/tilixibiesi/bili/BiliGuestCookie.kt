package com.tilixibiesi.bili

import com.tilixibiesi.data.BiliCookieStore
import com.tilixibiesi.network.HttpUtils
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog

import org.json.JSONObject

import java.util.concurrent.atomic.AtomicBoolean

/**
 * 游客身份 Cookie（`buvid3` / `buvid4`）的获取。
 *
 * ## 为什么需要它
 * 本项目此前只有两种身份：**登录 Cookie** 与**空串（匿名）**。登录 Cookie 一旦不可用
 * （过期 / 被风控连坐 / 用户根本没登录），[BiliCookieStore.get] 就把请求降级成
 * "什么 Cookie 都不带"。而 B 站网页端未登录时也不是裸奔的：它先取一份游客标识
 * （`buvid3`/`buvid4`）再发请求。缺了这份标识的请求才是风控最容易拦下的那一类，
 * 搜索接口尤其明显。所以"降级"的正确终点是**游客身份**，而不是空串。
 *
 * ## 职责边界
 * 这里只负责**取**：拿到值后交给 [BiliCookieStore.saveGuest] 落盘，之后
 * [BiliCookieStore.getGuest] 从内存/磁盘直接读。"请求侧用哪个身份"的判定仍然只在
 * `BiliCookieStore.get` 一处，不在这里重复。
 *
 * ## 为什么不走 BiliRateLimit.guard
 * 这个接口只用来"拿到一个身份"，而它最该被调用的时刻恰恰可能是风控刚把登录身份挡下
 * 之后；再过一次闸门等于永远拿不到游客身份。开销也可控：装好后只取一次，之后走落盘值。
 */
object BiliGuestCookie {

    private const val TAG = "BiliGuestCookie"

    /** 未登录访客标识接口，B 站网页端用的就是它。 */
    private const val SPI_API = "https://api.bilibili.com/x/frontend/finger/spi"

    private const val TIMEOUT_MS = 8_000

    /** 同一时刻最多一个取号任务在飞，避免十几路并发请求各打一次。 */
    private val fetching = AtomicBoolean(false)

    /**
     * 启动时预热：后台取一次游客 Cookie 并落盘。
     *
     * 幂等且不阻塞调用方（[com.tilixibiesi.MyApplication] 在 `onCreate` 里调）：
     * 已有落盘值、或已有任务在飞时直接返回。失败只记日志 —— 取不到时请求退化为匿名，
     * 与改造前一致。
     */
    fun prefetch() {
        AppExecutors.io.execute { ensure() }
    }

    /**
     * 确保手上有一份游客身份并返回它；取不到返回空串。
     *
     * **会打网络并阻塞**，只能在后台线程调用（[prefetch] 与搜索页的失败重试都在 io 线程）。
     * 已落盘/已缓存时直接返回，不重复取号。取号失败**不记忆失败**：下一个调用方还会
     * 再试一次，这样一次抖动不会让本次进程永久停在匿名态。
     */
    fun ensure(): String {
        BiliCookieStore.getGuest().takeIf { it.isNotEmpty() }?.let { return it }
        if (!fetching.compareAndSet(false, true)) {
            // 已有任务在飞：等它落盘的人自然会拿到，这次不重复打请求。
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
     * 从 `/x/frontend/finger/spi` 的响应体里取出 `buvid3` / `buvid4`。
     *
     * 两个值缺一个都算失败：B 站风控同时看这两个字段，只带 `buvid3` 的残缺 Cookie
     * 会被当成缺字段（真机实测：8 次请求全部落回风控页）。返回 `null` 时调用方保持
     * "没有游客身份"，请求退化为匿名。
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
