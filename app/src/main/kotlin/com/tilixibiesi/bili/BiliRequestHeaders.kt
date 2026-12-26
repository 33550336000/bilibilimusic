package com.tilixibiesi.bili

/**
 * B 站请求头常量与拼装。
 *
 * 历史上 B 站请求的 UA 有三种写法，分别对应不同调用点，**不要擅自合并**：
 * - [UA_DESKTOP]：桌面完整 UA。歌词/字幕/弹幕/封面/音频探测等显式带头时使用；
 *   也是 [com.tilixibiesi.network.HttpUtils] 的默认 UA（本批只统一确实相同的这几处）。
 * - `Mozilla/5.0 (Windows NT 10.0; Win64; x64)`：`CacheManager` 的部分请求。
 * - `Mozilla/5.0`：`MediaPlayer.setDataSource`、下载、网格封面等历史短 UA。
 *   后两种不在本批范围；需要时请按调用点原值单列常量，不要拿 [UA_DESKTOP] 顶替。
 *
 * [com.tilixibiesi.network.HttpUtils.openConnection] 本身会先写入 Referer 与
 * [UA_DESKTOP]，再覆盖自定义头。因此：
 * - 原先**显式**写了 Referer/UA 的调用点，用 [apiHeaders] 保持完全等价的头集合；
 * - 原先只写 Cookie、Referer/UA 交给 HttpUtils 默认值的调用点（搜索、音乐区、
 *   账号态、播放信息等），用 [cookieOnly]，避免改变它们的显式头集合。
 */
internal object BiliRequestHeaders {

    const val REFERER = "https://www.bilibili.com/"

    const val UA_DESKTOP =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"

    /** Referer + 桌面 UA；cookie 非空时附 Cookie。 */
    fun apiHeaders(cookie: String = ""): Map<String, String> {
        val headers = LinkedHashMap<String, String>(3)
        headers["Referer"] = REFERER
        headers["User-Agent"] = UA_DESKTOP
        if (cookie.isNotEmpty()) headers["Cookie"] = cookie
        return headers
    }

    /** 只附 Cookie（空串不带）；Referer/UA 沿用 HttpUtils 的默认头。 */
    fun cookieOnly(cookie: String): Map<String, String> =
        if (cookie.isEmpty()) emptyMap() else mapOf("Cookie" to cookie)
}
