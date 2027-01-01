package com.tilixibiesi.bili

/**
 * B 站请求头常量与拼装：
 * - [apiHeaders]：显式给全 Referer + [UA_DESKTOP]，用于需要固定头集合的调用点；
 * - [cookieOnly]：只附 Cookie，Referer/UA 沿用 [com.tilixibiesi.network.HttpUtils.openConnection] 的默认值
 *   （搜索、音乐区、账号态、播放信息等）。
 * 不同调用点 UA 写法并不一致（下载/封面/播放器数据源另有短 UA），不得擅自合并或替换。
 */
internal object BiliRequestHeaders {

    const val REFERER = "https://www.bilibili.com/"

    const val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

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
