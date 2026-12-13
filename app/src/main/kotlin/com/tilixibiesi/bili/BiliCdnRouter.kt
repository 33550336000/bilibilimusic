package com.tilixibiesi.bili

import com.tilixibiesi.util.AppLog

import java.net.URL
import java.net.URLEncoder

/**
 * B 站音频直链的**候选路由**：分类、去重、镜像扩展、代理兜底。
 *
 * ## 为什么必须按类型分派，而不能统一"换个 host 试试"
 * `playurl` 返回的地址来自三类完全不同的后端，它们对"换 host"的容忍度不一样：
 *
 * | 类型 | 换 host 会怎样 | 依据 |
 * |---|---|---|
 * | `upos-*`（官方云厂商 CDN） | ✅ 可用。签名绑 path+query，不绑 host | 实测 6/6 国内镜像 206+`ftyp` |
 * | PCDN / MCDN（`xy…mcdn…:8082`、`mountaintoys.cn`、裸 IP） | ❌ **必然 403** | `/v1/resource` 型地址 `uparams` 里声明了 `trid` 但 query 里**没有**，签名不完整 |
 * | `*.akamaized.net` | ❌ 403 | 独立 `hdnts` token |
 *
 * 所以早先"把所有地址都拿去换 host"的写法是错的：它会让最需要救的 PCDN 地址
 * 白撞一次 403。PCDN 的正确救法只有一个——走官方中继代理
 * [PROXY_HOST]，把整条原地址作为 `?url=` 参数交给它回源。
 *
 * ## 候选列表的最终形态（顺序即重试顺序）
 * ```
 * ① 接口原始地址（按音质优先级，去重，*ov 降级到本段末尾）
 * ② UPOS 供体的国内镜像扩展          ← 失败后走这里
 * ③ PCDN 地址的官方代理变体（最后）  ← 再不行才走这里
 * ```
 * **首次起播仍然取第 ① 段的第一条**，与改动前完全一致，所以正常歌曲零额外延迟。
 *
 * ## 这是"优化"而不是"契约"——必须可失败
 * 镜像清单与代理端点都是 B 站内部实现，随时可能变。因此：
 * - 只**追加**候选，绝不删掉接口给的原地址；
 * - 任何异常都原样返回入参，行为退回到"没有本优化"的今天；
 * - 全部失败时上层按原逻辑放弃本首，不会比现在更差。
 */
internal object BiliCdnRouter {

    private const val TAG = "BiliCdnRouter"

    /**
     * 国内 UPOS 镜像池。
     *
     * 与社区加速模块设置页里列出的选项一一对应（腾讯/阿里/华为三家 × 国内与混流），
     * 全部实测 `206 + ftyp`：
     *
     * | 镜像 | 实测 TTFB |
     * |---|---|
     * | `mirrorali`（阿里国内） | 0.03s |
     * | `tf-all-hw`（华为混流） | 0.08s |
     * | `mirrorcoso1`（腾讯 o1） | 0.12s |
     * | `tf-all-tx`（腾讯混流） | 0.13s |
     * | `mirrorhw`（华为国内） | 0.15s（**先 302 跳转**，探针已跟随） |
     * | `mirrorcos`（腾讯国内） | 0.27s |
     *
     * 顺序只是"起播偏好"，真实优劣由 [BiliAudioProbe] 按当前网络实测决定——
     * 不同运营商/地区的最优节点并不相同，写死任何一个都是错的。
     *
     * 刻意**不含** `*ov`（海外）镜像：国内访问 `mirroraliov` 实测 403、
     * `mirrorcosov` 虽通但要 1.38s，加进来只会浪费重试。
     */
    private val DOMESTIC_MIRRORS = listOf(
        "upos-sz-mirrorali.bilivideo.com",
        "upos-tf-all-hw.bilivideo.com",
        "upos-sz-mirrorcoso1.bilivideo.com",
        "upos-tf-all-tx.bilivideo.com",
        "upos-sz-mirrorhw.bilivideo.com",
        "upos-sz-mirrorcos.bilivideo.com"
    )

    /**
     * 官方中继代理：把原地址整条作为 `?url=` 交给它回源。
     *
     * 这是 PCDN/MCDN 地址**唯一**的救法（换 host 必 403）。官方客户端自己也用它。
     * 代价是多一跳（实测 TTFB 1.23s vs 直连 0.39s），所以只放在候选列表**最末**。
     */
    private const val PROXY_HOST = "proxy-tf-all-ws.bilivideo.com"

    /** 首个 UPOS 供体铺满整个镜像池；后续供体只补少量，避免候选列表爆炸。 */
    private val MIRRORS_FOR_FIRST_DONOR = DOMESTIC_MIRRORS.size
    private const val MIRRORS_FOR_OTHER_DONORS = 2

    /** 候选总数上限。重试是串行的，列表过长没有收益，反而拖慢"放弃并换下一首"。 */
    private const val MAX_CANDIDATES = 24

    /** 最多给几条 PCDN 地址加代理变体（它们通常只有一两条）。 */
    private const val MAX_PROXY_VARIANTS = 3

    /** 地址所属后端类型。判定顺序见 [classify]。 */
    enum class Kind {
        /** `upos-*`：官方云厂商 CDN，可换 host。 */
        UPOS,

        /** `cn-*-ct/dx/…`：B 站自建节点，可换 host。 */
        CN_SELF,

        /** PCDN / MCDN / 裸 IP / 非标端口：**禁止换 host**，只能走代理。 */
        PCDN,

        /** `*.akamaized.net`：独立 token，**禁止换 host**，也不加代理（没有实测收益）。 */
        AKAMAI,

        /** 其它（例如第三方域名）：保守处理，不换 host。 */
        OTHER
    }

    /** 是否为"官方可控、可重放签名"的供体类型。 */
    private fun Kind.canBeDonor(): Boolean = this == Kind.UPOS || this == Kind.CN_SELF

    private val IPV4 = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")

    /** `xy106x117x209x90xy.mcdn.bilivideo.cn` 这类把 IP 编码进域名的 MCDN。 */
    private val XY_MCDN = Regex("""^xy(?:\d+x){3}\d+xy\.mcdn\.bilivideo\.(?:cn|com|net)$""")

    private val MCDN = Regex("""\.mcdn\.bilivideo\.(?:cn|com|net)$""")

    /** 已知 P2P/PCDN 域名族（社区研究结论，`mountaintoys.cn` 是 2025 年后的新马甲）。 */
    private val P2P_SUFFIXES = listOf(
        ".szbdyd.com",
        ".mountaintoys.cn",
        ".nexusedgeio.com",
        ".ahdohpiechei.com"
    )

    /**
     * 判定一条地址属于哪类后端。
     *
     * PCDN 的判据来自社区实测总结，其中最可靠的是**非标准端口**：
     * 家用宽带节点不可能占用 80/443，所以 `:8082` 这类端口本身就是铁证。
     */
    fun classify(url: String): Kind {
        val u = runCatching { URL(url) }.getOrNull() ?: return Kind.OTHER
        val host = (u.host ?: return Kind.OTHER).lowercase()
        val port = u.port
        val path = u.path.orEmpty()

        if (IPV4.matches(host)) return Kind.PCDN
        if (XY_MCDN.matches(host) || MCDN.containsMatchIn(host)) return Kind.PCDN
        if (port > 0 && port != 80 && port != 443) return Kind.PCDN
        if (P2P_SUFFIXES.any { host.endsWith(it) }) return Kind.PCDN
        // `/v1/resource/` 是 PCDN 特化路径：这类地址签名里缺 trid，换 host 必 403。
        if (path.startsWith("/v1/resource")) return Kind.PCDN

        if (host.endsWith(".akamaized.net")) return Kind.AKAMAI
        if (host.startsWith("upos-")) return Kind.UPOS
        if (host.startsWith("cn-")) return Kind.CN_SELF
        return Kind.OTHER
    }

    /**
     * 构建最终候选列表。**顺序即重试顺序**，第一项会被用于首次起播。
     *
     * @param urls 已按音质优先级排好序的接口原始地址
     * @return 原始地址（去重）→ UPOS 镜像扩展 → PCDN 代理变体；
     *   任何异常都原样返回 [urls]，保证本优化绝不让播放变差。
     */
    fun buildCandidates(urls: List<String>): List<String> {
        if (urls.isEmpty()) return urls
        return try {
            val seen = HashSet<String>(urls.size * 3)
            val originals = ArrayList<String>(urls.size)
            val demoted = ArrayList<String>(urls.size)

            for (url in urls) {
                if (url.isEmpty()) continue
                if (!seen.add(identityOf(url))) continue
                // `*ov` 海外镜像在国内又慢又容易 403：不丢弃（用户可能在海外），
                // 但降级到本段末尾，避免它在最优位置浪费一次尝试。
                if (isOverseasMirror(url)) demoted.add(url) else originals.add(url)
            }
            originals.addAll(demoted)
            if (originals.isEmpty()) return urls

            val out = ArrayList<String>(MAX_CANDIDATES)
            out.addAll(originals)

            // ③ 先把 PCDN 的代理变体算出来（数量很少），并**为它们预留名额**：
            // 它们是 PCDN 唯一的救法，被镜像扩展挤掉就等于这条兜底不存在。
            val proxyVariants = ArrayList<String>(MAX_PROXY_VARIANTS)
            for (url in originals) {
                if (proxyVariants.size >= MAX_PROXY_VARIANTS) break
                if (classify(url) != Kind.PCDN) continue
                val proxied = proxyUrl(url) ?: continue
                if (!seen.add(identityOf(proxied))) continue
                proxyVariants.add(proxied)
            }
            val mirrorBudget = (MAX_CANDIDATES - out.size - proxyVariants.size)
                .coerceAtLeast(0)

            // ② UPOS / 自建供体 → 国内镜像
            var donorIndex = 0
            var mirrorsAdded = 0
            for (url in originals) {
                if (mirrorsAdded >= mirrorBudget) break
                if (!classify(url).canBeDonor()) continue
                val host = hostOf(url) ?: continue
                val limit = if (donorIndex == 0) MIRRORS_FOR_FIRST_DONOR
                else MIRRORS_FOR_OTHER_DONORS
                donorIndex++
                var added = 0
                for (mirror in DOMESTIC_MIRRORS) {
                    if (added >= limit || mirrorsAdded >= mirrorBudget) break
                    if (mirror == host) continue
                    val swapped = replaceHost(url, mirror) ?: continue
                    if (!seen.add(identityOf(swapped))) continue
                    out.add(swapped)
                    added++
                    mirrorsAdded++
                }
            }

            // ④ PCDN → 官方代理，**排在最末**（多一跳，只在直连与镜像都不行时才轮到它）
            out.addAll(proxyVariants)

            if (out.size > originals.size) {
                AppLog.d(TAG, "候选由 ${originals.size} 条扩展为 ${out.size} 条")
            }
            out
        } catch (e: Exception) {
            AppLog.d(TAG, "构建候选失败，按原列表处理: ${e.message}")
            urls
        }
    }

    /**
     * 是否为官方代理地址（[PROXY_HOST]）。
     *
     * 探针用它排除代理变体：代理是"多一跳的最后手段"，排在候选末尾就是为了
     * "别的都不行才用它"；若被探针认证为"已验证"并提前，兜底就变成了首选。
     */
    fun isProxyUrl(url: String): Boolean = hostOf(url) == PROXY_HOST

    /**
     * 去重键：`host + path`。
     *
     * **不能**用完整 URL——B 站给同一文件的每个 backup 都带一份独立签名的 query，
     * 完整串不同但指向同一个节点上的同一个文件，重试它必然得到同样结果。
     * 实测接口给的 9 条里有 2 条属于这种情况。
     */
    private fun identityOf(url: String): String = try {
        val u = URL(url)
        // 代理地址的区分度全在 `?url=` 参数上，host+path 恒为同一串；
        // 只按 host+path 去重会把所有代理变体折叠成一条。
        if (u.host == PROXY_HOST) url else "${u.host}${u.path}"
    } catch (_: Exception) {
        url
    }

    private fun isOverseasMirror(url: String): Boolean =
        hostOf(url)?.contains("ov.bilivideo.com") == true

    private fun hostOf(url: String): String? = try {
        URL(url).host?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    /**
     * 只替换 host，**完整保留 path 与 query**（签名在 query 里，动了就失效）。
     *
     * 端口一并清掉：PCDN 的 `:8082` 在官方镜像上没有意义，留着会连错端口。
     * 非 http(s) 地址（本地文件等）返回 null，调用方跳过。
     */
    private fun replaceHost(url: String, newHost: String): String? = try {
        val u = URL(url)
        if (u.protocol != "http" && u.protocol != "https") null
        else {
            val query = u.query?.let { "?$it" } ?: ""
            "${u.protocol}://$newHost${u.path}$query"
        }
    } catch (_: Exception) {
        null
    }

    /**
     * 把原地址包成官方代理请求：`https://<proxy>/?url=<urlencoded 原地址>`。
     *
     * 原地址必须**整条编码**：它的 query 里带着签名参数，原样拼会与代理自己的
     * query 混在一起。编码只影响传输形态，B 站侧解码后仍按原签名校验。
     */
    private fun proxyUrl(url: String): String? = try {
        if (!url.startsWith("http")) null
        else "https://$PROXY_HOST/?url=" + URLEncoder.encode(url, "UTF-8")
    } catch (_: Exception) {
        null
    }
}
