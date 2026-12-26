package com.tilixibiesi.bili

import com.tilixibiesi.util.AppLog

/**
 * 账号态查询（`/x/web-interface/nav`）的唯一实现。
 *
 * 之前这段逻辑在 [com.tilixibiesi.ui.page.MePage] 和 [BiliLoginHelper] 里各写了一遍，
 * 行为已经漂移：MePage 区分 412、登录流程不区分；两边都没带 Referer；都没给
 * [BiliRateLimit] 记账。现在统一到这里，两处共用同一份语义。
 *
 * 所有方法都是同步阻塞的，必须在后台线程调用。
 */
object BiliAuthApi {

    private const val TAG = "BiliAuthApi"

    const val NAV_API = "https://api.bilibili.com/x/web-interface/nav"

    /** 接口层返回码。-101 未登录，-412/-799 风控，其它见 B 站文档。 */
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
    ) {
        val isOk: Boolean get() = code == CODE_OK && !uname.isNullOrEmpty()
    }

    /**
     * 这个返回码是否属于"**换匿名身份可能就好了**"的失败。
     *
     * 判定依据是"失败原因指向**这个登录身份**，而不是这次网络或这个关键词"：
     * - [CODE_NOT_LOGIN]：Cookie 过期/被踢下线 → 匿名当然能用；
     * - [CODE_RATE_LIMITED] / [CODE_FORBIDDEN]：风控/拒绝 → 风控常按身份连坐，
     *   摘掉 Cookie 换成匿名往往能立刻恢复（真机实测：搜索接口带 cookie 连打 10 次
     *   约一半返回风控页，而不带 cookie 的请求通过率明显更高）。
     *
     * 反过来，网络错误（[CODE_NETWORK_ERROR]）与业务层的"关键词没结果"（0）都不该
     * 重试：前者重试还是不通，后者根本不是失败。
     *
     * 提取到这里而不是留在调用点，是因为搜索页、播放链路、歌词/字幕都会用到同一条判断；
     * 各写一遍必然会漂移（历史上 `isRateLimitCode` 与 `isAuthInvalid` 就分散过）。
     */
    fun isIdentityRelatedFailure(code: Int): Boolean =
        code == CODE_NOT_LOGIN || code == CODE_RATE_LIMITED || code == CODE_FORBIDDEN

    /**
     * 查询当前 Cookie 对应的账号。
     *
     * 限流窗口内直接返回 [CODE_RATE_LIMITED]，不发请求（[BiliRateLimit.guard]）；
     * 收到 412 / HTML 风控页时按 NAV 策略记账（`wasCookieSent = true`）并返回
     * [CODE_RATE_LIMITED]，403/5xx 等其它 HTTP 失败返回 [CODE_NETWORK_ERROR]。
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
                    // nav 一定带着 Cookie（空 Cookie 在上面就提前返回了），所以这里是
                    // 明确的"带 Cookie 被拒"⇒ 先降级匿名，而不是锁全局闸门。
                    // noteHttpRateLimit(wasCookieSent = true) 已由 BiliJsonApi 按 NAV 策略调用。
                    NavResult(CODE_RATE_LIMITED, null, null, 0L)
                } else {
                    AppLog.d(TAG, "查询账号态失败: HTTP ${outcome.statusCode}")
                    NavResult(CODE_NETWORK_ERROR, null, null, 0L)
                }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "查询账号态失败: ${outcome.cause?.message}")
                NavResult(CODE_NETWORK_ERROR, null, null, 0L)
            }
            // NAV 策略 parseOnBusinessError=true，非 0 业务码会走 Ok 分支返回原始 code。
            is BiliJsonApi.Outcome.BusinessError -> NavResult(CODE_NETWORK_ERROR, null, null, 0L)
        }
    }

    /** 只要返回码。登录流程用它判断"能否结束登录"。 */
    fun navCode(cookie: String): Int = nav(cookie).code
}
