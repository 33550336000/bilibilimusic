package com.tilixibiesi.bili

/**
 * B 站 Cookie 字段抽取与拼接，供 [BiliGuestCookie]、[BiliLoginHelper] 共用。
 * 字符串格式是精确契约（`BiliGuestCookieTest` 按字节断言）：
 * - 游客：`buvid3=<v>; buvid4=<v>`；
 * - 登录：`SESSDATA`、`bili_jct`、`DedeUserID`、`DedeUserID__ckMd5`、`sid` 按此顺序以 `; ` 分隔，
 *   缺 `SESSDATA` 或 `bili_jct` 视为无效；字段缺失时保留空值占位。
 * `data/BiliCookieStore` 另有 `SESSDATA=` 判断，不在本对象职责内。
 */
internal object BiliCookieCodec {

    /** 从原始 Cookie 串里取某字段值并 trim；不存在返回 null。 */
    fun extractValue(cookieString: String, key: String): String? =
        Regex("$key=([^;]*)").find(cookieString)?.groupValues?.get(1)?.trim()

    /** 游客身份 Cookie：两个字段都非空时由 [BiliGuestCookie.parseSpi] 调用。 */
    fun guestCookie(buvid3: String, buvid4: String): String = "buvid3=$buvid3; buvid4=$buvid4"

    /** 从 WebView 原始 Cookie 串拼出登录 Cookie；格式与无效判定见 [BiliCookieCodec]。 */
    fun loginCookie(raw: String): String? {
        val sessdata = extractValue(raw, "SESSDATA")
        val biliJct = extractValue(raw, "bili_jct")
        if (sessdata.isNullOrEmpty() || biliJct.isNullOrEmpty()) return null
        return buildString {
            append("SESSDATA=").append(sessdata)
            append("; bili_jct=").append(biliJct)
            append("; DedeUserID=").append(extractValue(raw, "DedeUserID") ?: "")
            append("; DedeUserID__ckMd5=").append(extractValue(raw, "DedeUserID__ckMd5") ?: "")
            append("; sid=").append(extractValue(raw, "sid") ?: "")
        }
    }
}
