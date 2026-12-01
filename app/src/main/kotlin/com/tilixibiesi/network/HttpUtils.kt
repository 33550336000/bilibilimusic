package com.tilixibiesi.network

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog

import android.content.Context

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder

/**
 * 最基础的 HTTP 工具（`HttpURLConnection`，无第三方库）。
 *
 * 两个用途截然不同，别混着用：
 * - [getMusicListAsync]：抓项目自己的音乐目录网页，用正则从 HTML 里抠 mp3 链接。
 *   这是一次性的老接口，只服务默认数据源。
 * - [get] / [getBytes] / [getWithRetry]：给 B 站等 REST 接口用，同步阻塞，
 *   调用方负责放到 [AppExecutors.io] 里执行。
 *
 * 所有请求都默认带上 B 站要求的 Referer 与桌面版 UA——不带会被风控返回 412。
 */
object HttpUtils {

    private const val TAG = "HttpUtils"
    const val BASE_URL = "https://www.tibao.dpdns.org/"
    private val MP3_PATTERN = Regex("href=\"([^\"]+\\.mp3)\"")

    fun getMusicListAsync(context: Context, listener: OnMusicListLoadListener?) {
        AppExecutors.io.execute {
            val musicList = mutableListOf<MusicBean>()
            var connection: HttpURLConnection? = null
            var reader: BufferedReader? = null
            try {
                val url = URL(BASE_URL)
                connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "GET"
                connection.connectTimeout = 10000
                connection.readTimeout = 15000
                connection.setRequestProperty("User-Agent", "Mozilla/5.0")

                if (connection.responseCode == 200) {
                    reader = BufferedReader(InputStreamReader(connection.inputStream))
                    val html = reader.readText()
                    MP3_PATTERN.findAll(html).forEach { match ->
                        val fileName = match.groupValues[1]
                        val decodedName = URLDecoder.decode(fileName, "UTF-8")
                        val fullUrl = BASE_URL + fileName
                        musicList.add(MusicBean(decodedName, fullUrl))
                    }
                    listener?.onSuccess(musicList)
                } else {
                    listener?.onFailed(LanguageUtils.getString(context, R.string.request_failed_code, connection.responseCode))
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "网络请求失败: ${e.message}")
                listener?.onFailed(LanguageUtils.getString(context, R.string.request_error, e.message))
            } finally {
                try { reader?.close() } catch (e: Exception) { AppLog.d(TAG, "关闭响应流失败: ${e.message}") }
                try { connection?.disconnect() } catch (e: Exception) { AppLog.d(TAG, "断开连接失败: ${e.message}") }
            }
        }
    }

    interface OnMusicListLoadListener {
        fun onSuccess(musicList: List<MusicBean>)
        fun onFailed(errorMsg: String)
    }

    fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeout: Int = 30000,
        readTimeout: Int = 30000
    ): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            val inputStream = conn.inputStream
            val reader = BufferedReader(InputStreamReader(inputStream, "UTF-8"))
            val sb = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                sb.append(line)
            }
            sb.toString()
        } finally {
            conn?.disconnect()
        }
    }
    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeout: Int = 30000,
        readTimeout: Int = 30000,
        onConnected: ((HttpURLConnection) -> Unit)? = null
    ): ByteArray {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = connectTimeout
            conn.readTimeout = readTimeout
            conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
            onConnected?.invoke(conn)
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * 带重试的 GET。B 站接口在短时间内多次请求会返回 412（风控），
     * 因此这里默认重试 5 次、每次间隔 1 秒，并且把每次失败都写进 AppLog，
     * 方便事后判断是网络问题还是被限流（限流另见 BiliRateLimit）。
     *
     * 全部失败时抛出最后一次的异常，由调用方决定降级策略。
     */
    fun getWithRetry(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxRetries: Int = 5,
        connectTimeout: Int = 30000,
        readTimeout: Int = 30000
    ): String {
        var lastException: Exception? = null
        for (attempt in 1..maxRetries) {
            try {
                return get(url, headers, connectTimeout, readTimeout)
            } catch (e: Exception) {
                AppLog.d(TAG, "请求失败，准备重试: ${e.message}")
                lastException = e
                if (attempt < maxRetries) {
                    Thread.sleep(1000)
                }
            }
        }
        throw lastException ?: RuntimeException("Request failed after $maxRetries attempts")
    }
}
