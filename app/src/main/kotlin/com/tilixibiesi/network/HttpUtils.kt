package com.tilixibiesi.network

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog

import android.content.Context

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.net.URL
import java.net.URLDecoder
import java.util.Random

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
 *
 * ## 错误模型
 * 非 2xx 一律抛 [HttpStatusException]（带状态码与响应体前若干字节），**绝不把
 * "服务端明确拒绝"和"网络断了"混成同一个异常**。调用方据此分支：
 * - 412 / -799 等 → 交给 [com.tilixibiesi.bili.BiliRateLimit] 记账，不要再打
 * - 5xx / 429     → 可重试
 * - 其它 4xx      → 不重试，通常是参数或资源本身的问题
 */
object HttpUtils {

    private const val TAG = "HttpUtils"
    const val BASE_URL = "https://www.tibao.dpdns.org/"

    /** 相对地址匹配：只要 href 值，引号形态后面再归一。 */
    private val HREF_PATTERN = Regex("href=[\"']([^\"']+\\.mp3)[\"']", RegexOption.IGNORE_CASE)

    /** 错误响应体最多读这么多字节，够判断是风控页还是 JSON 报错。 */
    private const val ERROR_BODY_LIMIT = 512

    private const val RETRY_BASE_DELAY_MS = 250L

    /** 带状态码的 HTTP 失败。[code] 为真实响应码，[body] 是 errorStream 的前若干字节。 */
    class HttpStatusException(val code: Int, val body: String) :
        IOException("HTTP $code") {
        val isRateLimited: Boolean
            get() = code == 412 || code == 403
    }

    /** 处于风控期时由 [com.tilixibiesi.bili.BiliRateLimit.guard] 抛出，调用方直接降级走缓存。 */
    class RateLimitedException :
        IOException("B 站风控中，本次请求已跳过")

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

                if (connection.responseCode in 200..299) {
                    reader = BufferedReader(InputStreamReader(connection.inputStream))
                    val html = reader.readText()
                    HREF_PATTERN.findAll(html).forEach { match ->
                        // href 可能是绝对地址、以 / 开头的根相对地址、或子目录相对地址；
                        // 直接 BASE_URL + href 只有在"根相对"这一种形态下才是对的。
                        val href = match.groupValues[1]
                        val resolved = runCatching {
                            URI(BASE_URL).resolve(href).toString()
                        }.getOrNull() ?: return@forEach
                        val fileName = URLDecoder.decode(
                            resolved.substringAfterLast('/'),
                            "UTF-8"
                        )
                        if (fileName.isEmpty()) return@forEach
                        musicList.add(MusicBean(fileName, resolved))
                    }
                    listener?.onSuccess(musicList)
                } else {
                    listener?.onFailed(
                        LanguageUtils.getString(
                            context,
                            R.string.request_failed_code,
                            connection.responseCode
                        )
                    )
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "网络请求失败: ${e.message}")
                listener?.onFailed(
                    LanguageUtils.getString(context, R.string.request_error, e.message)
                )
            } finally {
                try {
                    reader?.close()
                } catch (e: Exception) {
                    AppLog.d(TAG, "关闭响应流失败: ${e.message}")
                }
                try {
                    connection?.disconnect()
                } catch (e: Exception) {
                    AppLog.d(TAG, "断开连接失败: ${e.message}")
                }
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
            conn = openConnection(url, headers, connectTimeout, readTimeout)
            val code = conn.responseCode
            if (code !in 200..299) throw HttpStatusException(code, readErrorBody(conn))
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

    /**
     * [onConnected] 在真正读响应体之前被调用，用于把连接句柄交给取消逻辑
     * （见 [com.tilixibiesi.bili.BiliDanmakuLoader]）。取消时应由回调方自行
     * `disconnect()`，本方法在 finally 里会再 disconnect 一次（幂等）。
     */
    fun getBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeout: Int = 30000,
        readTimeout: Int = 30000,
        onConnected: ((HttpURLConnection) -> Unit)? = null
    ): ByteArray {
        var conn: HttpURLConnection? = null
        return try {
            conn = openConnection(url, headers, connectTimeout, readTimeout)
            onConnected?.invoke(conn)
            val code = conn.responseCode
            if (code !in 200..299) throw HttpStatusException(code, readErrorBody(conn))
            conn.inputStream.use { it.readBytes() }
        } finally {
            bestEffort { conn?.disconnect() }
        }
    }

    private fun openConnection(
        url: String,
        headers: Map<String, String>,
        connectTimeout: Int,
        readTimeout: Int
    ): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "GET"
        conn.connectTimeout = connectTimeout
        conn.readTimeout = readTimeout
        conn.setRequestProperty("Referer", "https://www.bilibili.com/")
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

    /** 读 errorStream 的前若干字节。失败返回空串——日志用途，不该让读取失败再抛一次。 */
    private fun readErrorBody(conn: HttpURLConnection): String = try {
        conn.errorStream?.use { stream ->
            val buf = ByteArray(ERROR_BODY_LIMIT)
            val n = stream.read(buf)
            if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
        } ?: ""
    } catch (_: Exception) {
        ""
    }

    /**
     * 带重试的 GET。
     *
     * 只重试"可能自己好起来"的失败：连接超时、主机解析失败、连接被拒、5xx、429。
     * **412/403 这类风控绝不重试**——重试只会把限流放大，而且会占死 io 线程
     * （[Thread.sleep] 期间线程是阻塞的，[AppExecutors.io] 的池子会被打满）。
     *
     * 退避是 `250ms * 2^(n-1) + 0..250ms 抖动`，避免多路请求在同一时刻齐发。
     */
    fun getWithRetry(
        url: String,
        headers: Map<String, String> = emptyMap(),
        maxRetries: Int = 3,
        connectTimeout: Int = 30000,
        readTimeout: Int = 30000
    ): String {
        val random = Random()
        var lastException: Exception? = null
        for (attempt in 1..maxRetries) {
            try {
                return get(url, headers, connectTimeout, readTimeout)
            } catch (e: Exception) {
                lastException = e
                if (e is RateLimitedException) throw e
                if (!isRetryable(e) || attempt == maxRetries) throw e
                AppLog.d(TAG, "请求失败（第 $attempt 次），准备退避重试: ${e.message}")
                val backoff = RETRY_BASE_DELAY_MS shl (attempt - 1)
                val jitter = random.nextInt(250).toLong()
                try {
                    Thread.sleep(backoff + jitter)
                } catch (interrupted: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw e
                }
            }
        }
        throw lastException ?: RuntimeException("Request failed after $maxRetries attempts")
    }

    private fun isRetryable(e: Exception): Boolean = when (e) {
        is SocketTimeoutException, is UnknownHostException, is ConnectException -> true
        is HttpStatusException -> e.code >= 500 || e.code == 429
        is IOException -> false
        else -> false
    }
}
