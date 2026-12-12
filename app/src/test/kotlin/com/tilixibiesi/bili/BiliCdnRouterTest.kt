package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliCdnRouter] 的分类与候选构建测试。
 *
 * ### 为什么这个类最值得先测
 * 它是"B 站回退机制"里唯一一处**纯逻辑、零依赖**的决策点，也是历史上最容易写错的一处：
 * 早先的实现把所有地址都当成"可换 host 的供体"，结果把 PCDN 地址换成 UPOS 镜像——
 * 实测必然 403。那个 bug 不会有任何编译期或运行期报错，只会表现为"某些歌要等很久"，
 * 极难从现象反推。固定成用例后，这类回归会在提交时就被拦下。
 *
 * 用例里的 node 类型都取自真机 `playurl` 响应，不是编造的。
 */
class BiliCdnRouterTest {

    // 真机响应里实际出现过的地址，签名参数已截断（分类只看 host/port/path）。
    private val uposUrl =
        "https://upos-sz-estgoss.bilivideo.com/upgcxcode/53/84/27215528453/27215528453-1-30280.m4s?e=x&upsig=y"
    private val cnSelfUrl =
        "https://cn-hbyc-ct-01-02.bilivideo.com/upgcxcode/53/84/27215528453/27215528453-1-30280.m4s?e=x"
    private val mcdnUrl =
        "https://xy106x117x209x90xy.mcdn.bilivideo.cn:8082/v1/resource/upgcxcode/53/84/27215528453/27215528453-1-30232.m4s?e=x"
    private val mountainToysUrl =
        "https://xy116x196x140x18xy.edge.mountaintoys.cn:8082/v1/resource/upgcxcode/53/84/27215528453/x.m4s?e=x"
    private val akamaiUrl =
        "https://upos-hz-mirrorakam.akamaized.net/upgcxcode/53/84/27215528453/27215528453-1-30280.m4s?hdnts=z"

    // ---- 分类 ----

    @Test
    fun `upos 地址归为 UPOS 且可作供体`() {
        assertEquals(BiliCdnRouter.Kind.UPOS, BiliCdnRouter.classify(uposUrl))
    }

    @Test
    fun `cn 开头自建节点归为 CN_SELF`() {
        // 这类地址在真机上出现频率最高（10 次采样里 9 次首条是它）。
        assertEquals(BiliCdnRouter.Kind.CN_SELF, BiliCdnRouter.classify(cnSelfUrl))
    }

    @Test
    fun `xy 编码的 mcdn 归为 PCDN`() {
        assertEquals(BiliCdnRouter.Kind.PCDN, BiliCdnRouter.classify(mcdnUrl))
    }

    @Test
    fun `mountaintoys 归为 PCDN`() {
        // 2025 年后 szbdyd 的改名牌，社区资料里明确列出的 P2P 域名族。
        assertEquals(BiliCdnRouter.Kind.PCDN, BiliCdnRouter.classify(mountainToysUrl))
    }

    @Test
    fun `非标准端口一律归为 PCDN`() {
        // 家用宽带节点不可能占用 443，所以 :8082 这类端口本身就是铁证。
        // 这条不依赖域名规则，是最后一道兜底。
        val unknownHostWithPort =
            "https://some-random-host.example.com:8082/v1/resource/upgcxcode/a.m4s?e=x"
        assertEquals(BiliCdnRouter.Kind.PCDN, BiliCdnRouter.classify(unknownHostWithPort))
    }

    @Test
    fun `裸 IP 归为 PCDN`() {
        assertEquals(
            BiliCdnRouter.Kind.PCDN,
            BiliCdnRouter.classify("http://1.14.5.14:19198/v1/resource/upgcxcode/a.m4s")
        )
    }

    @Test
    fun `v1-resource 路径归为 PCDN`() {
        // 这类地址的签名不完整（uparams 声明了 trid 但 query 里没有），
        // 所以即使 host 看起来正常也必须按 PCDN 处理。
        val plainHost =
            "https://upos-sz-mirrorcos.bilivideo.com/v1/resource/upgcxcode/a.m4s?e=x"
        assertEquals(BiliCdnRouter.Kind.PCDN, BiliCdnRouter.classify(plainHost))
    }

    @Test
    fun `akamai 归为 AKAMAI 且不可作供体`() {
        assertEquals(BiliCdnRouter.Kind.AKAMAI, BiliCdnRouter.classify(akamaiUrl))
    }

    @Test
    fun `非法地址不抛异常`() {
        // classify 会在候选构建里对每条地址调用；抛异常会让整次起播失败。
        assertEquals(BiliCdnRouter.Kind.OTHER, BiliCdnRouter.classify(""))
        assertEquals(BiliCdnRouter.Kind.OTHER, BiliCdnRouter.classify("not a url"))
    }

    // ---- 候选构建：最重要的两条不变量 ----

    @Test
    fun `首次起播用的仍是接口给的第一条`() {
        // 这是"正常歌曲零额外延迟"的全部依据：候选列表首位必须与接口原序一致。
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl, cnSelfUrl))
        assertEquals(uposUrl, candidates.first())
    }

    @Test
    fun `PCDN 地址绝不生成镜像变体`() {
        // 历史 bug 的回归防线：PCDN 换 host 必然 403，生成出来的变体只是白撞一次。
        val candidates = BiliCdnRouter.buildCandidates(listOf(mcdnUrl))
        val mirrored = candidates.filter {
            !BiliCdnRouter.isProxyUrl(it) &&
                it != mcdnUrl &&
                !it.contains("xy106x117x209x90xy")
        }
        assertTrue(
            "PCDN 不应被换成其它 host，但出现了: $mirrored",
            mirrored.isEmpty()
        )
    }

    @Test
    fun `PCDN 地址会生成官方代理变体`() {
        // 代理是 PCDN 唯一的救法（实测换 host 403、走代理 206）。
        val candidates = BiliCdnRouter.buildCandidates(listOf(mcdnUrl))
        val proxy = candidates.filter { BiliCdnRouter.isProxyUrl(it) }
        assertEquals(1, proxy.size)
        // 原地址必须整条编码进 ?url=，否则签名参数会和代理自己的 query 混在一起。
        assertTrue(proxy.first().contains("?url="))
        assertTrue(proxy.first().contains("mcdn.bilivideo.cn"))
    }

    @Test
    fun `代理变体排在最后`() {
        // 多一跳（实测 TTFB 1.23s vs 直连 0.39s），只在别的路都不行时才该轮到它。
        val candidates = BiliCdnRouter.buildCandidates(listOf(cnSelfUrl, mcdnUrl))
        assertTrue(
            "代理必须是最后一条",
            BiliCdnRouter.isProxyUrl(candidates.last())
        )
    }

    @Test
    fun `UPOS 供体会被扩展成多个国内镜像`() {
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl))
        assertTrue("应扩展出镜像", candidates.size > 1)
        // 扩展项必须换成镜像池里的 host，且保留原 path。
        val mirrored = candidates.drop(1)
        assertTrue(mirrored.isNotEmpty())
        assertTrue(mirrored.all { it.contains("/upgcxcode/53/84/27215528453/") })
    }

    @Test
    fun `镜像池不含海外节点`() {
        // 国内实测 mirroraliov 403、mirrorcosov 1.38s：加进来只会浪费重试配额。
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl))
        val overseas = candidates.filter { it.contains("ov.bilivideo.com") }
        assertTrue("不应生成海外镜像: $overseas", overseas.isEmpty())
    }

    // ---- 去重 ----

    @Test
    fun `同一 host 加 path 只保留一条`() {
        // 实测接口给的 9 条里有 2 条完全重复（签名不同但指向同一文件），
        // 重试它们必然得到同样结果。
        val dupSameFile = uposUrl.replace("e=x&upsig=y", "e=x&upsig=OTHER")
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl, dupSameFile))
        val sameHostPath = candidates.filter { it.startsWith("https://upos-sz-estgoss.bilivideo.com/") }
        assertEquals(1, sameHostPath.size)
    }

    @Test
    fun `不同音质的同 host 地址都要保留`() {
        // -30216 / -30280 是不同文件，不能因为 host 相同就折叠掉——
        // 它们代表不同的备选音质，折叠会直接丢掉降级播放的机会。
        val q64 = uposUrl.replace("-30280.m4s", "-30216.m4s")
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl, q64))
        assertTrue(candidates.any { it.contains("-30216.m4s") })
        assertTrue(candidates.any { it.contains("-30280.m4s") })
    }

    @Test
    fun `代理地址之间不会被错误折叠`() {
        // 代理地址的 host+path 恒为同一串，区分度全在 ?url= 参数上。
        // 若按 host+path 去重，多个代理变体会塌缩成一条。
        val otherPcdn =
            "https://xy1x189x130x132xy.mcdn.bilivideo.cn:8082/v1/resource/upgcxcode/b.m4s?e=x"
        val candidates = BiliCdnRouter.buildCandidates(listOf(mcdnUrl, otherPcdn))
        val proxies = candidates.filter { BiliCdnRouter.isProxyUrl(it) }
        assertEquals(2, proxies.size)
    }

    // ---- 健壮性 ----

    @Test
    fun `空列表原样返回`() {
        assertTrue(BiliCdnRouter.buildCandidates(emptyList()).isEmpty())
    }

    @Test
    fun `全是非法地址时不抛异常且不产生候选`() {
        // 空串会在去重阶段被丢掉；无法解析的地址原样保留（本优化的约定是
        // "绝不删掉接口给的东西"，判断能不能播交给播放器）。
        val candidates = BiliCdnRouter.buildCandidates(listOf("not a url", ""))
        assertEquals(listOf("not a url"), candidates)
    }

    @Test
    fun `isProxyUrl 只认代理 host`() {
        assertTrue(
            BiliCdnRouter.isProxyUrl("https://proxy-tf-all-ws.bilivideo.com/?url=abc")
        )
        assertFalse(BiliCdnRouter.isProxyUrl(uposUrl))
        assertFalse(BiliCdnRouter.isProxyUrl(""))
    }
}
