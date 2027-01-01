package com.tilixibiesi.bili

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliAuthApi.isIdentityRelatedFailure] 决定失败后是否摘 Cookie 用匿名身份重试：
 * 仅身份相关错误重试，网络错误与业务空结果不重试。
 */
class BiliAuthApiTest {

    @Test
    fun `未登录算身份问题`() {

        assertTrue(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_NOT_LOGIN))
    }

    @Test
    fun `风控码算身份问题`() {

        assertTrue(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_RATE_LIMITED))
        assertTrue(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_FORBIDDEN))
    }

    @Test
    fun `网络错误不算身份问题`() {

        assertFalse(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_NETWORK_ERROR))
    }

    @Test
    fun `成功码不算失败`() {
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(BiliAuthApi.CODE_OK))
    }

    @Test
    fun `业务层零结果不算身份问题`() {

        assertFalse(BiliAuthApi.isIdentityRelatedFailure(0))
    }

    @Test
    fun `其它未知业务码不触发匿名重试`() {
        // 未知码一律不重试。
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(-400))
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(-403))
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(-500))
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(1))
        assertFalse(BiliAuthApi.isIdentityRelatedFailure(Int.MIN_VALUE))
    }

    @Test
    fun `常量取值与 B 站文档一致`() {

        assertTrue(BiliAuthApi.CODE_OK == 0)
        assertTrue(BiliAuthApi.CODE_NOT_LOGIN == -101)
        assertTrue(BiliAuthApi.CODE_RATE_LIMITED == -412)
        assertTrue(BiliAuthApi.CODE_FORBIDDEN == -799)
        assertTrue(BiliAuthApi.CODE_NETWORK_ERROR == -1)
    }

    @Test
    fun `与 BiliLoginHelper 的失效判定保持一致`() {
        // 与 BiliLoginHelper.isAuthInvalid 对 -101 的判定必须同源。
        assertTrue(BiliLoginHelper.isAuthInvalid(BiliAuthApi.CODE_NOT_LOGIN))
        assertFalse(BiliLoginHelper.isAuthInvalid(BiliAuthApi.CODE_RATE_LIMITED))
        assertFalse(BiliLoginHelper.isAuthInvalid(BiliAuthApi.CODE_OK))
    }

    @Test
    fun `身份问题集合与风控码集合的关系`() {

        for (code in listOf(-412, -799, -352)) {
            if (BiliRateLimit.isRateLimitCode(code)) {
                assertTrue(
                    "风控码 $code 应当算身份问题",
                    BiliAuthApi.isIdentityRelatedFailure(code) ||
                        // -352 属内容屏蔽，不在身份问题集合内。
                        code == -352
                )
            }
        }
    }
}
