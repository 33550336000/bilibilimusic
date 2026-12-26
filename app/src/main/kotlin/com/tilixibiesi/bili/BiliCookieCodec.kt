package com.tilixibiesi.bili

/**
 * B 站 Cookie 字段抽取与拼接。
 *
 * **字符串格式是精确契约**，`BiliGuestCookieTest` 等用例按字节断言：
 * - 游客 Cookie：`buvid3=<v>; buvid4=<v>`
 * - 登录 Cookie：`SESSDATA`、`bili_jct`、`DedeUserID`、`DedeUserID__ckMd5`、`sid`
 *   按该顺序以 `; ` 分隔；缺 `SESSDATA` 或 `bili_jct` 视为无效登录 Cookie。
 *
 * 目前 `data/BiliCookieStore` 仍在别处做 `SESSDATA=` 前缀判断（data 层不在本批范围），
 * 这里只收敛 `bili/` 内 [BiliGuestCookie] 与 [BiliLoginHelper] 的重复实现，不改格式。
 */
internal object BiliCookieCodec {

    /** 从原始 Cookie 串里取某字段值并 trim；不存在返回 null。行为与 BiliLoginHelper 旧实现一致。 */
    fun extractValue(cookieString: String, key: String): String? =
        Regex("$key=([^;]*)").find(cookieString)?.groupValues?.get(1)?.trim()

    /** 游客身份 Cookie：两个字段都非空时调用方才会走到这里。 */
    fun guestCookie(buvid3: String, buvid4: String): String = "buvid3=$buvid3; buvid4=$buvid4"

    /**
     * 从 WebView 原始 Cookie 串拼出登录 Cookie；缺 `SESSDATA` 或 `bili_jct` 返回 null。
     * 字段缺失时保留空值占位（与旧实现一致）。
     */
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
