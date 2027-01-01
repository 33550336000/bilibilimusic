package com.tilixibiesi.bili

import com.tilixibiesi.util.AppLog

import java.net.URL
import java.net.URLEncoder

/**
 * B 站音频直链候选路由：分类、去重、镜像扩展、代理兜底。
 * 按 [Kind] 分派：UPOS/CN_SELF 可换 host（签名绑 path+query）；PCDN/裸 IP/非标端口换 host 必 403，
 * 只能经 [PROXY_HOST] 整条 `?url=` 回源；AKAMAI/OTHER 不换 host。
 * 候选顺序即重试顺序：原始地址（音质优先、去重、*ov 末尾）→ 国内镜像 → PCDN 代理变体（最末）；
 * 首次起播取第一段第一条。只追加不删原地址，异常原样返回入参（[buildCandidates]）。
 */
internal object BiliCdnRouter {

    private const val TAG = "BiliCdnRouter"

/**
 * 国内 UPOS 镜像池，与社区加速设置页选项一一对应；顺序仅表起播偏好，
 * 实际优劣由 [BiliAudioProbe] 按当前网络筛选。刻意不含 `*ov` 海外镜像。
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
 * PCDN/MCDN 唯一的代理兜底（整条原地址作 `?url=` 回源）；多一跳，
 * 其变体排在候选最末（[buildCandidates]、[isProxyUrl]）。
 */
    private const val PROXY_HOST = "proxy-tf-all-ws.bilivideo.com"

    private val MIRRORS_FOR_FIRST_DONOR = DOMESTIC_MIRRORS.size
    private const val MIRRORS_FOR_OTHER_DONORS = 2

    private const val MAX_CANDIDATES = 24

    private const val MAX_PROXY_VARIANTS = 3

    enum class Kind {
        UPOS,

        CN_SELF,

        PCDN,

        AKAMAI,

        OTHER
    }

    private fun Kind.canBeDonor(): Boolean = this == Kind.UPOS || this == Kind.CN_SELF

    private val IPV4 = Regex("""^(?:\d{1,3}\.){3}\d{1,3}$""")

    private val XY_MCDN = Regex("""^xy(?:\d+x){3}\d+xy\.mcdn\.bilivideo\.(?:cn|com|net)$""")

    private val MCDN = Regex("""\.mcdn\.bilivideo\.(?:cn|com|net)$""")

    private val P2P_SUFFIXES = listOf(
        ".szbdyd.com",
        ".mountaintoys.cn",
        ".nexusedgeio.com",
        ".ahdohpiechei.com"
    )

/**
 * 判定地址所属后端类型；非标准端口、裸 IP、MCDN、`/v1/resource` 路径优先判为 [Kind.PCDN]。
 * 结果决定 [buildCandidates] 能否换 host 或加代理。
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
        if (path.startsWith("/v1/resource")) return Kind.PCDN

        if (host.endsWith(".akamaized.net")) return Kind.AKAMAI
        if (host.startsWith("upos-")) return Kind.UPOS
        if (host.startsWith("cn-")) return Kind.CN_SELF
        return Kind.OTHER
    }

/**
 * 构建最终候选列表，顺序即重试顺序（契约见类注释）。
 * @param urls 已按音质优先级排好序的原始地址
 * @return 原始地址（去重）→ 镜像扩展 → 代理变体；异常原样返回 [urls]。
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
                // `*ov` 海外镜像不丢弃（用户可能在海外），但降级到本段末尾。
                if (isOverseasMirror(url)) demoted.add(url) else originals.add(url)
            }
            originals.addAll(demoted)
            if (originals.isEmpty()) return urls

            val out = ArrayList<String>(MAX_CANDIDATES)
            out.addAll(originals)

            // 先算代理变体并预留名额，避免被镜像扩展挤掉。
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
 * 是否为官方代理地址（[PROXY_HOST]）；[BiliAudioProbe] 据此排除代理变体，
 * 避免兜底被探针认证提前成首选。
 */
    fun isProxyUrl(url: String): Boolean = hostOf(url) == PROXY_HOST

/**
 * 去重键：`host + path`（代理地址用完整 URL，区分度在 `?url=`）。
 * 普通地址不能用完整 URL：同文件各 backup 带独立签名 query，重试结果相同。
 */
    private fun identityOf(url: String): String = try {
        val u = URL(url)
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
 * 只替换 host 并清端口，完整保留 path 与 query（签名在 query 中）；
 * 非 http(s) 返回 null，由 [buildCandidates] 跳过。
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
 * 原地址整条 URL 编码后包成 `https://<proxy>/?url=<encoded>`；
 * 不编码会与代理 query 混合破坏签名，B 站侧解码后仍按原签名校验。
 */
    private fun proxyUrl(url: String): String? = try {
        if (!url.startsWith("http")) null
        else "https://$PROXY_HOST/?url=" + URLEncoder.encode(url, "UTF-8")
    } catch (_: Exception) {
        null
    }
}
