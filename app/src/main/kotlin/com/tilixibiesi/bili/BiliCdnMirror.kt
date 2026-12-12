package com.tilixibiesi.bili

import com.tilixibiesi.util.AppLog

import java.net.URL

/**
 * B 站音频直链的**多节点扩展**：把一份签名地址横向铺到同族 CDN 节点上。
 *
 * ## 为什么要这么做
 * `playurl` 每次只给一个音质的 3 条地址（`baseUrl` + 2 个 `backupUrl`），
 * 而实测其中**有重复项**（同一 `host` + 同一 `path`），所以真正互不相同的候选通常只有
 * 7 条左右。这些地址又高度集中在少数几个节点上：一旦这几个节点在某个时段不可用
 * （CDN 回错误页 / 空 body），`MediaPlayer` 就只能一条条撞失败——每撞一次都要
 * `onError → recreate() → 重新 prepare`，用户侧表现为"这首要等很久才出声"。
 *
 * ## 实测依据（真机 + curl 双向验证）
 * 同一份签名参数（`deadline`/`upsig`/`uparams`…）配同一份 path，**只换 host**：
 *
 * | host | 结果 |
 * |---|---|
 * | `upos-sz-estgcos.bilivideo.com`（原始） | 200 |
 * | `upos-sz-estgoss` / `upos-sz-mirrorcos` / `mirrorcosb` / `mirrorcoso1` / `mirroralib` / `mirrorhwb` | 200 |
 * | `upos-hz-mirrorakam.akamaized.net`（跨云厂商） | 403 |
 *
 * 即签名绑定的是"**文件 + 时效**"，在同族 `upos-*` 节点间可重放；跨到 akamai 不行。
 * 所以这里只在 `upos-*` 族内铺，且**必须保留原始顺序在前**。
 *
 * ## 这是"优化"而不是"契约"——必须可失败
 * `upos-sz-*` 是 B 站内部的调度命名，随时可能增减。因此：
 * - 只**追加**候选，绝不删掉接口给的原地址；
 * - 全部失败时调用方按原逻辑走完整个列表，行为退回到"没有本优化"的今天；
 * - 节点清单不写死任何 IP，只用域名，交给 DNS 调度。
 *
 * ## 用法
 * 只在 `BiliSearchHelper.getAudioUrlsByQuality` 里对 dash 地址调用一次。
 * 结果供 [com.tilixibiesi.service.playback.BiliUrlResolver] 的失败重试使用；
 * **首次起播仍用接口返回的第一条**，所以正常歌曲零额外延迟（见该方法的注释）。
 */
internal object BiliCdnMirror {

    private const val TAG = "BiliCdnMirror"

    /**
     * 可重放同一份签名的节点族。
     *
     * 刻意只用**已经在真机响应里实际出现过**的节点名，不做任何猜测性扩充：
     * 每多一个不存在的节点，就多一次必然失败的重试。
     */
    private val MIRROR_HOSTS = listOf(
        "upos-sz-mirrorcos.bilivideo.com",
        "upos-sz-mirrorcosb.bilivideo.com",
        "upos-sz-mirrorcoso1.bilivideo.com",
        "upos-sz-mirroralib.bilivideo.com",
        "upos-sz-mirrorhw.bilivideo.com",
        "upos-sz-mirrorhwb.bilivideo.com",
        "upos-sz-estgcos.bilivideo.com",
        "upos-sz-estgoss.bilivideo.com"
    )

    /** 每个候选最多扩展出这么多条镜像，避免候选池无限膨胀。 */
    private const val MAX_MIRRORS_PER_URL = 3

    /**
     * 把 [urls] 扩展成"原地址优先 + 若干同族镜像"的列表。
     *
     * - 原有顺序**完全保留**在前，所以首次起播用的仍是接口给的那条（零延迟）。
     * - 每个原地址追加至多 [MAX_MIRRORS_PER_URL] 条镜像，且跳过它自己所在的 host。
     * - 按 `host + path` 去重：实测接口给的 9 条里有 2 条是完全重复的，
     *   直接去掉能省下两次必然失败的 `prepare`。
     *
     * @param urls 已按音质优先级排好序的地址
     * @return 扩展并去重后的列表；任何异常都原样返回 [urls]（本优化绝不能让播放变差）
     */
    fun expand(urls: List<String>): List<String> {
        if (urls.isEmpty()) return urls
        return try {
            val seen = HashSet<String>(urls.size * 2)
            val out = ArrayList<String>(urls.size * 2)
            for (url in urls) {
                if (!seen.add(identityOf(url))) continue
                out.add(url)
            }
            // 先记下"原地址集合"，镜像追加在它们之后，保证首次起播不受影响。
            val originalCount = out.size
            for (i in 0 until originalCount) {
                val url = out[i]
                val host = hostOf(url) ?: continue
                var added = 0
                for (mirror in MIRROR_HOSTS) {
                    if (added >= MAX_MIRRORS_PER_URL) break
                    if (mirror == host) continue
                    val mirrored = replaceHost(url, mirror) ?: continue
                    if (!seen.add(identityOf(mirrored))) continue
                    out.add(mirrored)
                    added++
                }
            }
            if (out.size > originalCount) {
                AppLog.d(TAG, "音频候选由 ${originalCount} 条扩展为 ${out.size} 条")
            }
            out
        } catch (e: Exception) {
            AppLog.d(TAG, "扩展镜像节点失败，按原列表处理: ${e.message}")
            urls
        }
    }

    /**
     * 去重键：`host + path`。
     *
     * **不能**用完整 URL 去重——B 站给同一文件的每个 backup 都带一份独立签名的 query，
     * 完整串不同但指向的是同一个节点上的同一个文件，重试它必然得到同样结果。
     */
    private fun identityOf(url: String): String = try {
        val u = URL(url)
        "${u.host}${u.path}"
    } catch (_: Exception) {
        url
    }

    private fun hostOf(url: String): String? = try {
        URL(url).host?.takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    /**
     * 只替换 host，**完整保留 path 与 query**（签名在 query 里，动了就失效）。
     *
     * 非 http(s) 地址（本地文件等）返回 null，调用方跳过。
     */
    private fun replaceHost(url: String, newHost: String): String? = try {
        val u = URL(url)
        if (u.protocol != "http" && u.protocol != "https") null
        else {
            val port = if (u.port > 0) ":${u.port}" else ""
            val query = u.query?.let { "?$it" } ?: ""
            "${u.protocol}://$newHost$port${u.path}$query"
        }
    } catch (_: Exception) {
        null
    }
}
