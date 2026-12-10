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
 * - 412 → 交给 [com.tilixibiesi.bili.BiliRateLimit] 记账，不要再打
 * - 5xx / 429     → 可重试
 * - 其它 4xx      → 不重试，通常是参数或资源本身的问题
 *
 * ## 为什么 403 不再算风控
 * B 站风控的标准状态码是 412；403 在 `api.bilibili.com` 上更多是**单个接口**的
 * 鉴权/参数问题（例如某接口要求登录、wbi 签名不对）。旧实现把 403 也算成风控，
 * 一个接口的 403 就会触发全局 [com.tilixibiesi.bili.BiliRateLimit] 锁定，
 * 把本来完全正常的其它请求一起挡掉——这是"风控被应用自己放大"的一条路径。
 *
 * ## 为什么还要看响应体（HTTP 200 + HTML）
 * 真机实测：cookie 有效时同一搜索请求连打 10 次，5 次正常 JSON、5 次返回
 * **HTML 风控页且状态码是 200**。只看状态码的话，这段 HTML 会被交给 `JSONObject`
 * 解析，抛出的 `JSONException` 在调用方 `catch (Exception)` 里被当成"网络异常"，
 * 既不记账也不退避。因此 [get]（只服务 JSON 接口）会检查响应体形态，
 * 命中 HTML 页时抛 [RateLimitPageException]——它**是** [HttpStatusException] 的子类，
 * 所以现有 `catch (e: HttpStatusException)` 与 `if (e.isRateLimited) markLimited()`
 * 的调用点一行不改就能正确识别并记账。
 *
 * 注意：[getBytes] 服务的是二进制下载（封面、音频、弹幕 xml、歌词），
 * **绝不能**在里面做 HTML 检测，否则会误伤正常二进制。
 */
object HttpUtils {

    private const val TAG = "HttpUtils"
    const val BASE_URL = "https://www.tibao.dpdns.org/"

    /** 相对地址匹配：只要 href 值，引号形态后面再归一。 */
    private val HREF_PATTERN = Regex("href=[\"']([^\"']+\\.mp3)[\"']", RegexOption.IGNORE_CASE)

    /** 错误响应体最多读这么多字节，够判断是风控页还是 JSON 报错。 */
    private const val ERROR_BODY_LIMIT = 512

    private const val RETRY_BASE_DELAY_MS = 250L

    /** B 站风控唯一认可的标准 HTTP 状态码（403 不算，见类注释）。 */
    private const val CODE_RATE_LIMIT = 412

    private const val HTTP_OK = 200

    /** 带状态码的 HTTP 失败。[code] 为真实响应码，[body] 是 errorStream 的前若干字节。 */
    open class HttpStatusException(val code: Int, val body: String) :
        IOException("HTTP $code") {
        /**
         * 是否为 B 站风控。
         *
         * 只认 412——403 在 B 站常是单个接口的鉴权/参数问题，误判会白白触发全局限流锁定。
         * 业务层风控码（-412/-799/-352）由调用方用
         * [com.tilixibiesi.bili.BiliRateLimit.isRateLimitCode] 单独判断。
         */
        open val isRateLimited: Boolean
            get() = code == CODE_RATE_LIMIT
    }

    /**
     * HTTP 200 但响应体是 HTML 页面——B 站风控页的典型形态（真机实测确认）。
     *
     * 继承 [HttpStatusException]（进而继承 [IOException]）而不是另起一个基类，
     * 是为了让调用方现有的两种 catch 都能接住、且行为正确：
     * - `catch (e: HttpStatusException)` 会命中，且 [isRateLimited] 为 true，
     *   于是 `if (e.isRateLimited) BiliRateLimit.markLimited()` 不用改一行就能记账；
     * - `catch (e: Exception)` 也能接住（不会被当成 Error 冲出线程）；
     * - [isRetryable] 里 `HttpStatusException` 分支按 `code >= 500 || code == 429`
     *   判定，200 恒为 false，所以风控页**不会**被 [getWithRetry] 反复重试——
     *   风控下重试只会更糟。
     *
     * [code] 保留 200（这是真实响应码），[preview] 是响应体开头一小段，仅用于日志。
     */
    class RateLimitPageException(preview: String) :
        HttpStatusException(HTTP_OK, preview) {
        override val isRateLimited: Boolean
            get() = true

        /** 覆盖父类默认的 `"HTTP $code"`，否则日志里会看到误导性的"HTTP 200"。 */
        override val message: String
            get() = "HTTP 200 + HTML 风控页（B 站软风控）"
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

    /**
     * 同步 GET，返回**字符串**响应体。
     *
     * 只用于 JSON 接口——因此这里会额外做一次"响应体是不是 HTML"的检查：
     * B 站风控页是 HTTP 200 + HTML，若不识别就会被当成"网络异常"（见类注释）。
     * 二进制下载请用 [getBytes]。
     *
     * @throws HttpStatusException 非 2xx
     * @throws RateLimitPageException 2xx 但响应体是 HTML 风控页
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
            // 必须在交给 JSONObject 之前识别：否则抛出的 JSONException 会被调用方
            // 的 catch (Exception) 当成"网络异常"，既不记风控账也不退避。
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
     * 响应体（忽略前导空白与 BOM）是否以 `<!DOCTYPE` 或 `<html` 开头，大小写不敏感。
     *
     * 用 [CharSequence.startsWith] 的 `startIndex` 重载，避免为判断前几个字符
     * 而复制整个响应体。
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
     * **风控类失败（412、HTTP 200 + HTML 风控页）绝不重试**——重试只会把限流放大，
     * 而且会占死 io 线程（[Thread.sleep] 期间线程是阻塞的，[AppExecutors.io] 的池子会被打满）。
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
