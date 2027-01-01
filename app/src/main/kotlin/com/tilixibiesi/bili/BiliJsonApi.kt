package com.tilixibiesi.bili

import com.tilixibiesi.network.HttpUtils

import org.json.JSONObject

/**
 * B 站 JSON 接口统一请求骨架：`guard → HttpUtils → JSONObject → code 判定 → parse`（[request]）。
 * 仅统一骨架，风控记账由 [Policy] 在 [Policies] 逐调用点显式声明，不设隐式默认；
 * 结果以 [Outcome] 返回由调用点映射，[Runtime] 为 HttpUtils/BiliRateLimit 的纯 JVM 单测注入缝。
 */
internal object BiliJsonApi {

/**
 * `noteHttpRateLimit(wasCookieSent = ?)` 的实参来源（见 [resolveWasCookieSent]）：
 * [INFER] 传 null 由 [BiliRateLimit] 推断；[ALWAYS_LOGIN] 恒 true；
 * [FROM_REQUEST_COOKIE] 用 `BiliCookieStore.isLoginIdentity(cookie)`，不可用 `cookie.isNotEmpty()` 替代。
 */
    enum class CookieSent { INFER, ALWAYS_LOGIN, FROM_REQUEST_COOKIE }

/**
 * 单个调用点的完整策略，全部显式声明于 [Policies]，供 [request] 执行。
 * @param guard 请求前是否过 [BiliRateLimit.guard]
 * @param retry 用 [HttpUtils.getWithRetry] 还是 [HttpUtils.get]
 * @param defaultCode 缺 `code` 时的缺省值（各调用点 0/-1 混用，须保留）
 * @param noteBusinessCode / @param markOk 业务码非 0 / 为 0 时是否记账（[BiliRateLimit]）
 * @param parseOnBusinessError 非 0 时是否仍 parse（`BiliAuthApi.nav` 需带回 `-101` 的 data）
 * @param noteHttpRateLimit [HttpUtils.HttpStatusException.isRateLimited] 时是否调 [BiliRateLimit.noteHttpRateLimit]
 */
    data class Policy(
        val guard: Boolean = true,
        val retry: Boolean = false,
        val maxRetries: Int = 3,
        val timeoutMs: Int = 30_000,
        val defaultCode: Int = -1,
        val noteBusinessCode: Boolean = false,
        val markOk: Boolean = false,
        val parseOnBusinessError: Boolean = false,
        val noteHttpRateLimit: Boolean = false,
        val wasCookieSent: CookieSent = CookieSent.INFER
    )

    object Policies {
        val NAV = Policy(
            timeoutMs = 8_000,
            defaultCode = BiliAuthApi.CODE_NETWORK_ERROR,
            noteBusinessCode = true,
            parseOnBusinessError = true,
            noteHttpRateLimit = true,
            wasCookieSent = CookieSent.ALWAYS_LOGIN
        )

        val RESOLVE_CID = Policy(
            timeoutMs = 8_000,
            defaultCode = 0,
            noteHttpRateLimit = true,
            wasCookieSent = CookieSent.FROM_REQUEST_COOKIE
        )

        val SEARCH_VIDEOS = Policy(
            retry = true,
            noteBusinessCode = true,
            markOk = true,
            noteHttpRateLimit = true,
            wasCookieSent = CookieSent.FROM_REQUEST_COOKIE
        )

        val AUDIO_URLS_DASH = Policy(
            retry = true,
            maxRetries = 2,
            timeoutMs = 8_000,
            defaultCode = 0
        )

        val AUDIO_URLS_DURL = Policy(
            timeoutMs = 8_000,
            defaultCode = 0
        )

        val VIDEO_DETAIL = Policy(
            retry = true,
            noteHttpRateLimit = true,
            wasCookieSent = CookieSent.FROM_REQUEST_COOKIE
        )

        val PLAY_URLS = Policy(
            retry = true,
            noteHttpRateLimit = true,
            wasCookieSent = CookieSent.FROM_REQUEST_COOKIE
        )

        val LYRIC_MUSIC_ID = Policy(
            timeoutMs = 8_000,
            defaultCode = 0,
            noteHttpRateLimit = true
        )

        val LYRIC_MV = Policy(
            timeoutMs = 8_000,
            defaultCode = 0,
            noteHttpRateLimit = true
        )

        val SUBTITLE_TRACKS = Policy(
            timeoutMs = 10_000,
            defaultCode = 0,
            noteHttpRateLimit = true
        )

        val MUSIC_ZONE = Policy(
            retry = true,
            maxRetries = 2,
            timeoutMs = 10_000,
            noteBusinessCode = true,
            markOk = true,
            noteHttpRateLimit = true
        )

        val VIDEO_PLAY_INFO = Policy(
            timeoutMs = 8_000,
            defaultCode = 0,
            noteHttpRateLimit = true
        )
    }

/**
 * 请求结果，由调用点映射为返回值；[Outcome.Ok.valueAs] 取回 [parse] 结果。
 * 泛型不放 sealed 基类，便于纯 JVM 测试与调用点直接用 `is Outcome.Ok` 分支。
 */
    sealed class Outcome {
        class Ok(val value: Any?) : Outcome() {
            @Suppress("UNCHECKED_CAST")
            fun <T> valueAs(): T = value as T
        }

        class BusinessError(val code: Int) : Outcome()

        class HttpError(val statusCode: Int, val isRateLimited: Boolean) : Outcome()

        object RateLimited : Outcome()

        class Failed(val cause: Exception? = null) : Outcome()
    }

    class Runtime(
        val guard: () -> Unit = { BiliRateLimit.guard() },
        val getOnce: (url: String, headers: Map<String, String>, timeoutMs: Int) -> String =
            { url, headers, timeoutMs ->
                HttpUtils.get(
                    url,
                    headers,
                    connectTimeout = timeoutMs,
                    readTimeout = timeoutMs
                )
            },
        val getWithRetry: (url: String, headers: Map<String, String>, maxRetries: Int, timeoutMs: Int) -> String =
            { url, headers, maxRetries, timeoutMs ->
                HttpUtils.getWithRetry(
                    url,
                    headers,
                    maxRetries,
                    connectTimeout = timeoutMs,
                    readTimeout = timeoutMs
                )
            },
        val noteBusinessCode: (Int) -> Unit = { BiliRateLimit.noteBusinessCode(it) },
        val markOk: () -> Unit = { BiliRateLimit.markOk() },
        val noteHttpRateLimit: (Boolean?) -> Unit = { BiliRateLimit.noteHttpRateLimit(wasCookieSent = it) }
    )

    fun readBusinessCode(json: JSONObject, default: Int): Int = json.optInt("code", default)

    fun httpFailureCode(isRateLimited: Boolean, rateLimitedCode: Int, otherCode: Int): Int =
        if (isRateLimited) rateLimitedCode else otherCode

/**
 * 解析 `noteHttpRateLimit` 显式实参；`null` 表示交 [BiliRateLimit] 推断。
 * [isLoginIdentity] 可注入纯函数，供测试避免触发磁盘/Android。
 */
    fun resolveWasCookieSent(
        policy: Policy,
        cookie: String,
        isLoginIdentity: (String) -> Boolean = { com.tilixibiesi.data.BiliCookieStore.isLoginIdentity(it) }
    ): Boolean? = when (policy.wasCookieSent) {
        CookieSent.INFER -> null
        CookieSent.ALWAYS_LOGIN -> true
        CookieSent.FROM_REQUEST_COOKIE -> isLoginIdentity(cookie)
    }

/**
 * 执行一次 JSON API 请求，异常全映射为 [Outcome]；顺序：guard → 请求 → code 判定 → 记账 → parse（[Policy]）。
 */
    fun <T> request(
        policy: Policy,
        url: String,
        headers: Map<String, String>,
        cookie: String,
        parse: (JSONObject) -> T,
        runtime: Runtime = Runtime()
    ): Outcome {
        if (policy.guard) {
            try {
                runtime.guard()
            } catch (_: HttpUtils.RateLimitedException) {
                return Outcome.RateLimited
            }
        }
        return try {
            val body = if (policy.retry) {
                runtime.getWithRetry(url, headers, policy.maxRetries, policy.timeoutMs)
            } else {
                runtime.getOnce(url, headers, policy.timeoutMs)
            }
            val json = JSONObject(body)
            val code = readBusinessCode(json, policy.defaultCode)
            if (code != 0) {
                if (policy.noteBusinessCode) runtime.noteBusinessCode(code)
                if (!policy.parseOnBusinessError) return Outcome.BusinessError(code)
            } else if (policy.markOk) {
                runtime.markOk()
            }
            Outcome.Ok(parse(json))
        } catch (e: HttpUtils.HttpStatusException) {
            if (policy.noteHttpRateLimit && e.isRateLimited) {
                runtime.noteHttpRateLimit(resolveWasCookieSent(policy, cookie))
            }
            Outcome.HttpError(e.code, e.isRateLimited)
        } catch (e: Exception) {
            Outcome.Failed(e)
        }
    }
}

/**
 * 将 [BiliJsonApi.Outcome] 映射为调用点返回值：仅 [BiliJsonApi.Outcome.Ok] 交给 [onOk]，
 * 其余失败分支默认返回 [fallback]；调用点只覆盖需要日志或定制返回值的分支。
 */
internal fun <T> BiliJsonApi.Outcome.fold(
    fallback: T,
    onOk: (BiliJsonApi.Outcome.Ok) -> T = { it.valueAs<T>() },
    onHttpError: (BiliJsonApi.Outcome.HttpError) -> T = { fallback },
    onBusinessError: (BiliJsonApi.Outcome.BusinessError) -> T = { fallback },
    onRateLimited: () -> T = { fallback },
    onFailed: (BiliJsonApi.Outcome.Failed) -> T = { fallback }
): T = when (this) {
    is BiliJsonApi.Outcome.Ok -> onOk(this)
    is BiliJsonApi.Outcome.BusinessError -> onBusinessError(this)
    is BiliJsonApi.Outcome.HttpError -> onHttpError(this)
    is BiliJsonApi.Outcome.RateLimited -> onRateLimited()
    is BiliJsonApi.Outcome.Failed -> onFailed(this)
}
