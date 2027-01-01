package com.tilixibiesi.bili

import com.tilixibiesi.network.HttpRequestDefaults

/**
 * B 站请求头常量与拼装：
 * - [apiHeaders]：显式给全 Referer + [UA_DESKTOP]，用于需要固定头集合的调用点；
 * - [cookieOnly]：只附 Cookie，Referer/UA 沿用 [com.tilixibiesi.network.HttpUtils.openConnection] 的默认值
 *   （搜索、音乐区、账号态、播放信息等）。
 * 程序化 HTTP 请求统一使用 [HttpRequestDefaults.DESKTOP_CHROME_UA]；WebView 登录页 UA 单独维护。
 */
internal object BiliRequestHeaders {

    const val REFERER = HttpRequestDefaults.BILI_REFERER

    const val UA_DESKTOP = HttpRequestDefaults.DESKTOP_CHROME_UA

    fun apiHeaders(cookie: String = ""): Map<String, String> {
        val headers = LinkedHashMap<String, String>(3)
        headers["Referer"] = REFERER
        headers["User-Agent"] = UA_DESKTOP
        if (cookie.isNotEmpty()) headers["Cookie"] = cookie
        return headers
    }

    fun cookieOnly(cookie: String): Map<String, String> =
        if (cookie.isEmpty()) emptyMap() else mapOf("Cookie" to cookie)
}
