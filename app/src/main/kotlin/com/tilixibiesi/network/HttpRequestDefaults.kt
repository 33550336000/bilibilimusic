package com.tilixibiesi.network

/** 程序化 HTTP 请求共用的请求头默认值；WebView 的页面 UA 不在此列。 */
object HttpRequestDefaults {
    const val DESKTOP_CHROME_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    const val BILI_REFERER = "https://www.bilibili.com/"
}
