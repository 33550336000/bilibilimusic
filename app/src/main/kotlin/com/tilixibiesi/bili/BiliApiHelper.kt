package com.tilixibiesi.bili

object BiliApiHelper {

    fun needsBiliHeaders(url: String): Boolean =
        url.startsWith("http://") || url.startsWith("https://")
}
