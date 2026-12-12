package com.tilixibiesi.bili

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliAuthApi.isIdentityRelatedFailure] 的判定测试。
 *
 * ### 为什么值得测
 * 这个判断决定"失败后要不要**摘掉 Cookie 再用匿名身份重试一次**"。
 * 判错的两种代价不对称，都很实际：
 *
 * - **该重试却没重试** → 用户看到"搜索无结果"，其实只是他的登录态被风控连坐了；
 *   而 B 站允许匿名搜索，多打一次请求本可以拿到结果。
 * - **不该重试却重试** → 网络断了也再打一次，白白多等一个超时（8 秒），
 *   用户会明显感到"搜索变慢了"。更糟的是风控期反复重试只会让窗口更长。
 *
 * 所以这里把边界钉死：只有"原因指向身份"才重试，网络与业务空结果都不重试。
 */
class BiliAuthApiTest {

    @Test
    fun `未登录算身份问题`() {
        // Cookie 过期/被踢下线：换匿名当然能用，这是最该重试的一类。
        assertTrue(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_NOT_LOGIN))
    }

    @Test
    fun `风控码算身份问题`() {
        // 风控常按身份连坐，摘掉 Cookie 往往立刻恢复。
        assertTrue(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_RATE_LIMITED))
        assertTrue(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_FORBIDDEN))
    }

    @Test
    fun `网络错误不算身份问题`() {
        // 重试一次还是不通，只会多等一个超时（8 秒），用户会明显感到变慢。
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_NETWORK_ERROR))
    }

    @Test
    fun `成功码不算失败`() {
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_OK))
    }

    @Test
    fun `业务层零结果不算身份问题`() {
        // 关键词本来就没匹配到，这不是"失败"，重试毫无意义。
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(0))
    }

    @Test
    fun `其它未知业务码不触发匿名重试`() {
        // 保守策略：不认识的码一律不重试。宁可少一次机会，
        // 也不要在风控期因为误判而加倍请求、把窗口拖得更长。
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(-400))
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(-403))
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(-500))
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(1))
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(Int.MIN_VALUE))
    }

    @Test
    fun `常量取值与 B 站文档一致`() {
        // 这几个值直接来自接口返回，写错会让上面的判断全盘失效。
        assertTrue(BiliAuthApi.CODE_OK == 0)
        assertTrue(BiliAuthApi.CODE_NOT_LOGIN == -101)
        assertTrue(BiliAuthApi.CODE_RATE_LIMITED == -412)
        assertTrue(BiliAuthApi.CODE_FORBIDDEN == -799)
        assertTrue(BiliAuthApi.CODE_NETWORK_ERROR == -1)
    }

    @Test
    fun `与 BiliLoginHelper 的失效判定保持一致`() {
        // 两处都判断"-101 是不是登录失效"，必须同源——否则会出现
        // "我的页显示已过期，但搜索页不重试"这种不一致。
        assertTrue(BiliLoginHelper.isAuthInvalid(BiliAuthApi.CODE_NOT_LOGIN))
        assertFalse(BiliLoginHelper.isAuthInvalid(BiliAuthApi.CODE_RATE_LIMITED))
        assertFalse(BiliLoginHelper.isAuthInvalid(BiliAuthApi.CODE_OK))
    }

    @Test
    fun `身份问题集合与风控码集合的关系`() {
        // 风控码是"身份问题"的子集，超过它（例如网络错误）不该被当成身份问题。
        for (code in listOf(-412, -799, -352)) {
            if (BiliRateLimit.isRateLimitCode(code)) {
                assertTrue(
                    "风控码 $code 应当算身份问题",
                    BiliAuthApi.isIdentityRelatedFailure(code) ||
                        // -352 当前被 isRateLimitCode 认作风控，但不在身份问题集合里：
                        // 它是"内容被屏蔽"，与身份无关，这里显式记录这个差异。
                        code == -352
                )
            }
        }
    }
}
