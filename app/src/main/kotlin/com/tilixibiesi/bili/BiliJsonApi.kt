package com.tilixibiesi.bili

import com.tilixibiesi.network.HttpUtils

import org.json.JSONObject

/**
 * B 站 JSON 接口的统一请求骨架：`guard → HttpUtils → JSONObject → code 判定 → parse`。
 *
 * ## 为什么只统一骨架，不统一风控语义
 * 各调用点过去的风控记账**本来就不一致**（有的只在 412 记账，有的业务码也记，
 * 有的成功 `markOk`，有的不记），这些差异都是有意或已实测的现状。本类把"怎么请求、
 * 怎么判定 code"收成一份，但**是否记账、用哪种 `wasCookieSent`、是否 `markOk`、
 * 业务码缺省值**全部由 [Policy] 逐调用点在 [Policies] 显式声明，不设隐式默认行为。
 *
 * ## 结果
 * [request] 不直接返回业务对象，而是返回 [Outcome]，由调用点映射成各自原本的返回值
 * （`null` / `emptyList()` / 错误码）。这样各调用点的失败返回形状保持原样。
 *
 * ## 可测性
 * [Runtime] 是 HttpUtils / BiliRateLimit 的唯一注入缝：生产走默认实现，纯 JVM 单测
 * 用假 Runtime 断言记账参数与调用顺序，不联网、不碰 Android。
 */
internal object BiliJsonApi {

    /**
     * 失败时 `noteHttpRateLimit(wasCookieSent = ?)` 该传什么。
     *
     * - [ALWAYS_LOGIN]：调用点保证请求带的是登录身份（`BiliAuthApi.nav`，空 Cookie 已提前返回）。
     * - [FROM_REQUEST_COOKIE]：显式传 `BiliCookieStore.isLoginIdentity(cookie)`，不能拿
     *   `cookie.isNotEmpty()` 代替（降级后的游客 Cookie 非空但不是登录身份）。
     * - [INFER]：传 `null`，让 `BiliRateLimit` 按降级状态 + 登录 Cookie 推断（历史行为）。
     */
    enum class CookieSent { INFER, ALWAYS_LOGIN, FROM_REQUEST_COOKIE }

    /**
     * 单个调用点的完整策略。字段全部显式声明在 [Policies]，调用点不再各自拼参数。
     *
     * @param guard 请求前是否过 [BiliRateLimit.guard]。
     * @param retry 是否用 [HttpUtils.getWithRetry]，否则 [HttpUtils.get]。
     * @param defaultCode 响应缺 `code` 字段时的缺省值（各调用点历史上 0 与 -1 混用，保留）。
     * @param noteBusinessCode 业务码非 0 时是否调 [BiliRateLimit.noteBusinessCode]。
     * @param markOk 业务码为 0 时是否调 [BiliRateLimit.markOk]。
     * @param parseOnBusinessError 业务码非 0 时是否仍继续 parse（`BiliAuthApi.nav` 要把
     *   `-101` 等错误码连同 data 一起返回，故为 true；其余调用点非 0 直接失败）。
     * @param noteHttpRateLimit HTTP 状态异常且 [HttpUtils.HttpStatusException.isRateLimited] 时
     *   是否调 [BiliRateLimit.noteHttpRateLimit]。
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

    /** 全项目 B 站 JSON 调用点的策略清单。改动其中任何一项都等于改变风控行为，先看单测。 */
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

        /** 两段 `playurl` 历史都只捕获通用异常，**不记账**，故两个分支都不开 note。 */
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
     * 请求结果。调用点按自身历史语义映射成返回值。
     *
     * 故意不把泛型放在 sealed 基类上：纯 JVM 测试与调用点用 `is Outcome.Ok` 做分支，
     * 避免嵌套泛型在 `is` 判定中的类型参数书写问题；[Ok.value] 取回时经 [valueAs] 转型。
     */
    sealed class Outcome {
        /** 业务码为 0（或策略允许在非 0 时继续），[value] 为 parse 结果。 */
        class Ok(val value: Any?) : Outcome() {
            /** 取回 [parse] 的返回值。调用点负责传入与其 parse 一致的 T。 */
            @Suppress("UNCHECKED_CAST")
            fun <T> valueAs(): T = value as T
        }

        /** 业务码非 0 且策略不继续 parse；`noteBusinessCode` 已按策略记账。 */
        class BusinessError(val code: Int) : Outcome()

        /** 非 2xx / HTTP 200 HTML 风控页；`noteHttpRateLimit` 已按策略记账。 */
        class HttpError(val statusCode: Int, val isRateLimited: Boolean) : Outcome()

        /** [BiliRateLimit.guard] 拦下，请求未发出。 */
        object RateLimited : Outcome()

        /** 网络异常、JSON 解析失败或 parse 回调抛错。 */
        class Failed(val cause: Exception? = null) : Outcome()
    }

    /** 外部副作用注入点；生产默认实现见各默认参数。 */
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

    /** 业务码读取。缺字段时用调用点历史上的缺省值。 */
    fun readBusinessCode(json: JSONObject, default: Int): Int = json.optInt("code", default)

    /** HTTP 失败映射：风控响应取 `rateLimitedCode`，其余（403/5xx/网络页等）取 `otherCode`。 */
    fun httpFailureCode(isRateLimited: Boolean, rateLimitedCode: Int, otherCode: Int): Int =
        if (isRateLimited) rateLimitedCode else otherCode

    /**
     * 解析 `noteHttpRateLimit` 的显式实参：`null` 表示交给 BiliRateLimit 推断。
     *
     * [isLoginIdentity] 由调用方传入判据函数（默认 [com.tilixibiesi.data.BiliCookieStore.isLoginIdentity]）；
     * 测试可注入纯函数，不必触发磁盘/Android。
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
     * 执行一次 JSON API 请求。异常不外抛，全部映射为 [Outcome]。
     *
     * 顺序与各调用点原实现一致：先 guard（若启用），再请求，再解析 JSONObject 取 code，
     * 非 0 时按策略记账/返回，0 时按策略 markOk，最后 parse。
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
