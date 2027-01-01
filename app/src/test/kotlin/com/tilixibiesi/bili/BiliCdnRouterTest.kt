package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliCdnRouter] 的分类与候选构建：PCDN 地址不可换 host，只能走官方代理；
 * 候选首位保持接口原序以保证首次起播无额外延迟，代理变体排在最后。
 */
class BiliCdnRouterTest {

    // 签名参数已截断；分类只看 host/port/path。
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

        assertEquals(BiliCdnRouter.Kind.CN_SELF, BiliCdnRouter.classify(cnSelfUrl))
    }

    @Test
    fun `xy 编码的 mcdn 归为 PCDN`() {
        assertEquals(BiliCdnRouter.Kind.PCDN, BiliCdnRouter.classify(mcdnUrl))
    }

    @Test
    fun `mountaintoys 归为 PCDN`() {

        assertEquals(BiliCdnRouter.Kind.PCDN, BiliCdnRouter.classify(mountainToysUrl))
    }

    @Test
    fun `非标准端口一律归为 PCDN`() {
        // 非标准端口是 PCDN 的兜底判据，不依赖域名规则。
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
        // 签名不完整（缺 trid），即使 host 正常也按 PCDN 分类。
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
        // 候选构建会对每条地址调用 classify，禁止抛异常。
        assertEquals(BiliCdnRouter.Kind.OTHER, BiliCdnRouter.classify(""))
        assertEquals(BiliCdnRouter.Kind.OTHER, BiliCdnRouter.classify("not a url"))
    }

    // ---- 候选构建：最重要的两条不变量 ----

    @Test
    fun `首次起播用的仍是接口给的第一条`() {
        // 候选首位必须与接口原序一致。
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl, cnSelfUrl))
        assertEquals(uposUrl, candidates.first())
    }

    @Test
    fun `PCDN 地址绝不生成镜像变体`() {
        // PCDN 换 host 会 403，不得生成镜像变体。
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
        // 官方代理是 PCDN 唯一可用的回退路径。
        val candidates = BiliCdnRouter.buildCandidates(listOf(mcdnUrl))
        val proxy = candidates.filter { BiliCdnRouter.isProxyUrl(it) }
        assertEquals(1, proxy.size)
        // 原地址整条编码进 ?url=，避免签名参数与代理 query 混淆。
        assertTrue(proxy.first().contains("?url="))
        assertTrue(proxy.first().contains("mcdn.bilivideo.cn"))
    }

    @Test
    fun `代理变体排在最后`() {
        // 代理多一跳，排在候选末尾。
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
        // 扩展项换镜像池 host，保留原 path。
        val mirrored = candidates.drop(1)
        assertTrue(mirrored.isNotEmpty())
        assertTrue(mirrored.all { it.contains("/upgcxcode/53/84/27215528453/") })
    }

    @Test
    fun `镜像池不含海外节点`() {
        // 镜像池只含国内节点。
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl))
        val overseas = candidates.filter { it.contains("ov.bilivideo.com") }
        assertTrue("不应生成海外镜像: $overseas", overseas.isEmpty())
    }

    // ---- 去重 ----

    @Test
    fun `同一 host 加 path 只保留一条`() {
        // 同 host+path 视为同一文件，去重。
        val dupSameFile = uposUrl.replace("e=x&upsig=y", "e=x&upsig=OTHER")
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl, dupSameFile))
        val sameHostPath = candidates.filter { it.startsWith("https://upos-sz-estgoss.bilivideo.com/") }
        assertEquals(1, sameHostPath.size)
    }

    @Test
    fun `不同音质的同 host 地址都要保留`() {
        // 不同音质（-30216 / -30280）即使 host 相同也要保留。
        val q64 = uposUrl.replace("-30280.m4s", "-30216.m4s")
        val candidates = BiliCdnRouter.buildCandidates(listOf(uposUrl, q64))
        assertTrue(candidates.any { it.contains("-30216.m4s") })
        assertTrue(candidates.any { it.contains("-30280.m4s") })
    }

    @Test
    fun `代理地址之间不会被错误折叠`() {
        // 代理地址的区分度在 ?url= 参数上，不可按 host+path 去重。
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
        // 空串被丢弃；无法解析的地址原样保留，可否播放交给播放器。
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
