package com.tilixibiesi.bili

import com.tilixibiesi.util.AppLog

/**
 * 账号态查询（`/x/web-interface/nav`）的唯一实现，供 [com.tilixibiesi.ui.page.MePage]、
 * [BiliLoginHelper] 及登录流程共用；限流/记账走 [BiliJsonApi.Policies.NAV]。
 * 所有方法同步阻塞，必须在后台线程调用。
 */
object BiliAuthApi {

    private const val TAG = "BiliAuthApi"

    const val NAV_API = "https://api.bilibili.com/x/web-interface/nav"

    /** 接口层返回码：-101 未登录，-412/-799 风控，其它见 B 站文档。 */
    const val CODE_OK = 0
    const val CODE_NOT_LOGIN = -101
    const val CODE_RATE_LIMITED = -412
    const val CODE_FORBIDDEN = -799

    /** 本地失败码：网络不通 / 被闸门拦下 / 解析失败，与 B 站业务码区分开。 */
    const val CODE_NETWORK_ERROR = -1

    data class NavResult(
        val code: Int,
        val uname: String?,
        val face: String?,
        val mid: Long
    )

    /** 业务码是否为登录失效。 */
    fun isAuthInvalid(code: Int): Boolean = code == CODE_NOT_LOGIN

    /**
     * 换匿名身份可能恢复的失败码（[CODE_NOT_LOGIN] / [CODE_RATE_LIMITED] / [CODE_FORBIDDEN]），
     * 供搜索页、播放链路、歌词/字幕共用；[CODE_NETWORK_ERROR] 与业务码 0（无结果）不重试。
     */
    fun isIdentityRelatedFailure(code: Int): Boolean =
        code == CODE_NOT_LOGIN || code == CODE_RATE_LIMITED || code == CODE_FORBIDDEN

    /**
     * 查询当前 Cookie 对应的账号。限流窗口直接返回 [CODE_RATE_LIMITED]（[BiliJsonApi.Policies.NAV]）；
     * 带 Cookie 被风控拒绝记入 NAV 策略并返回 [CODE_RATE_LIMITED]，其它 HTTP 失败返回 [CODE_NETWORK_ERROR]。
     */
    fun nav(cookie: String): NavResult {
        if (cookie.isEmpty()) return NavResult(CODE_NOT_LOGIN, null, null, 0L)
        val outcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.NAV,
            url = NAV_API,
            headers = BiliRequestHeaders.cookieOnly(cookie),
            cookie = cookie,
            parse = { obj ->
                val code = BiliJsonApi.readBusinessCode(obj, BiliJsonApi.Policies.NAV.defaultCode)
                val data = obj.optJSONObject("data")
                NavResult(
                    code = code,
                    uname = data?.optString("uname", "")?.takeIf { it.isNotEmpty() },
                    face = data?.optString("face", "")?.takeIf { it.isNotEmpty() },
                    mid = data?.optLong("mid", 0L) ?: 0L
                )
            }
        )
        return when (outcome) {
            is BiliJsonApi.Outcome.Ok -> outcome.valueAs<NavResult>()
            is BiliJsonApi.Outcome.RateLimited -> NavResult(CODE_RATE_LIMITED, null, null, 0L)
            is BiliJsonApi.Outcome.HttpError ->
                if (outcome.isRateLimited) {
                    NavResult(CODE_RATE_LIMITED, null, null, 0L)
                } else {
                    AppLog.d(TAG, "查询账号态失败: HTTP ${outcome.statusCode}")
                    NavResult(CODE_NETWORK_ERROR, null, null, 0L)
                }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "查询账号态失败: ${outcome.cause?.message}")
                NavResult(CODE_NETWORK_ERROR, null, null, 0L)
            }
            is BiliJsonApi.Outcome.BusinessError -> NavResult(CODE_NETWORK_ERROR, null, null, 0L)
        }
    }

    /** 只要返回码。登录流程用它判断"能否结束登录"。 */
    fun navCode(cookie: String): Int = nav(cookie).code
}
