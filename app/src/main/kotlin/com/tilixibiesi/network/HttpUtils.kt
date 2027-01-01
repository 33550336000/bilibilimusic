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
 * 基础 HTTP 工具（`HttpURLConnection`，无第三方库）。两类用途不可混用：
 * [getMusicListAsync] 抓默认数据源目录页正则抠 mp3；[get]/[getBytes]/[getWithRetry] 同步阻塞供 REST 接口，
 * 调用方负责放进 [AppExecutors.io]。所有请求默认带 B 站 Referer 与桌面版 UA（缺失会被 412）。
 * 错误模型：非 2xx 抛 [HttpStatusException]，与网络断连异常区分；412 交 [com.tilixibiesi.bili.BiliRateLimit] 记账，
 * 5xx/429 可重试，403 不算风控（单接口鉴权/参数问题），其它 4xx 不重试。
 * [get] 只服务 JSON：HTTP 200 + HTML 风控页抛 [RateLimitPageException]（[isRateLimited] 为 true），
 * 避免 HTML 被 `JSONObject` 解析成普通网络异常；[getBytes] 服务二进制下载，不做 HTML 检测。
 * 异常继承关系与调用方联动见 [RateLimitPageException]。
 */
object HttpUtils {

    private const val TAG = "HttpUtils"
    const val BASE_URL = "https://www.tibao.dpdns.org/"

    private val HREF_PATTERN = Regex("href=[\"']([^\"']+\\.mp3)[\"']", RegexOption.IGNORE_CASE)

    private const val ERROR_BODY_LIMIT = 512

    private const val RETRY_BASE_DELAY_MS = 250L

    /** B 站风控唯一认可的状态码；403 不算（见类注释）。 */
    private const val CODE_RATE_LIMIT = 412

    private const val HTTP_OK = 200

    open class HttpStatusException(val code: Int, val body: String) :
        IOException("HTTP $code") {
        /**
         * 是否为 B 站风控（只认 412，见类注释）；
         * 业务码 -412/-799/-352 由 [com.tilixibiesi.bili.BiliRateLimit.isRateLimitCode] 单独判断。
         */
        open val isRateLimited: Boolean
            get() = code == CODE_RATE_LIMIT
    }

/**
 * HTTP 200 + HTML 风控页，继承 [HttpStatusException] → [IOException]：
 * 使 `catch (HttpStatusException)` 按 [isRateLimited] 交 [com.tilixibiesi.bili.BiliRateLimit] 记账、
 * `catch (Exception)` 也能接住；[isRetryable] 判 200 不可重试，不会被 [getWithRetry] 反复打。
 * [code] 保留真实 200，[body] 为响应体开头仅用于日志。
 */
    class RateLimitPageException(preview: String) :
        HttpStatusException(HTTP_OK, preview) {
        override val isRateLimited: Boolean
            get() = true

        override val message: String
            get() = "HTTP 200 + HTML 风控页（B 站软风控）"
    }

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
                connection.setRequestProperty("User-Agent", HttpRequestDefaults.DESKTOP_CHROME_UA)

                if (connection.responseCode in 200..299) {
                    reader = BufferedReader(InputStreamReader(connection.inputStream))
                    val html = reader.readText()
                    HREF_PATTERN.findAll(html).forEach { match ->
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

/**
 * 同步 GET 字符串响应体，只用于 JSON 接口（HTML 检测见类注释）；二进制请用 [getBytes]。
 * @throws HttpStatusException 非 2xx
 * @throws RateLimitPageException 2xx 但响应体为 HTML 风控页
 */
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
            val body = sb.toString()
            if (isHtmlPage(body)) {
                val preview = body.take(ERROR_BODY_LIMIT)
                AppLog.d(TAG, "响应体是 HTML 风控页（HTTP 200，已按风控处理）: $url")
                throw RateLimitPageException(preview)
            }
            body
        } finally {
            conn?.disconnect()
        }
    }

/**
 * 忽略前导空白与 BOM，判断是否以 `<!DOCTYPE` 或 `<html` 开头（大小写不敏感）；
 * 用 `startsWith` 的 `startIndex` 重载避免复制整个响应体。
 */
    private fun isHtmlPage(body: String): Boolean {
        var i = 0
        while (i < body.length) {
            val c = body[i]
            if (c == '\uFEFF' || c.isWhitespace()) {
                i++
                continue
            }
            break
        }
        return body.startsWith("<!doctype", i, ignoreCase = true) ||
            body.startsWith("<html", i, ignoreCase = true)
    }

/**
 * [onConnected] 在读响应体前把连接句柄交给取消逻辑（[com.tilixibiesi.bili.BiliDanmakuLoader]）：
 * 回调方 `disconnect()`，finally 再断一次（幂等）；不做 HTML 检测（见类注释）。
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
        conn.setRequestProperty("Referer", HttpRequestDefaults.BILI_REFERER)
        conn.setRequestProperty("User-Agent", HttpRequestDefaults.DESKTOP_CHROME_UA)
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        return conn
    }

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
 * 带重试的 GET：仅重试超时、解析失败、连接被拒、5xx、429（[isRetryable]）；
 * 412、HTTP 200 + HTML 页与 [RateLimitedException] 绝不重试，避免放大限流并占死 io 线程。
 * 退避 `250ms * 2^(n-1) + 0..250ms 抖动`（[Thread.sleep] 阻塞调用方线程）。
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
