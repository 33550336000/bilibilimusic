package com.tilixibiesi.bili
import com.tilixibiesi.data.BiliCookieStore
import com.tilixibiesi.model.BiliVideo
import com.tilixibiesi.network.HttpUtils
import com.tilixibiesi.util.AppLog
import org.json.JSONObject

import android.text.Html
import android.util.LruCache

import java.net.URLEncoder

/**
 * B 站 Web 接口的读取封装：搜索、视频详情、播放地址。
 *
 * 接口本身是公开的 `api.bilibili.com`，但有两道坎：
 * 1. **风控**：必须带 Referer/UA，高频请求会返回 412。所有请求发出前先过
 *    [BiliRateLimit.guard]，被限流就立刻放弃（不再打请求）；失败按真实状态码
 *    或业务 code 记账。
 * 2. **地址形态不统一**：`pic`/`durl`/`baseUrl` 里可能是 `//` 开头的协议相对地址、
 *    可能是 `http://`、可能带 `@480w.webp` 缩放后缀，统一走 [BiliUrls] 规整。
 *
 * 所有方法都是同步阻塞的，必须在后台线程调用。
 * 未登录也能搜到视频，但拿不到高清晰度播放地址（只能拿到 360P）。
 *
 * ## 解析策略
 * 一律用 `opt*` 取值：服务端会把某些分支里的字段整个省掉（`data` 缺失、`result`
 * 为 null、`owner` 为 null），用 `get*` 会让"服务端少给一个字段"变成"整页搜索失败"。
 * 只有真正必需的字段（`bvid`、`cid`）做判空后 `continue`/返回 null。
 */
object BiliSearchHelper {
    private const val TAG = "BiliSearchHelper"
    private const val AUDIO_RESOLVE_TIMEOUT_MS = 8_000

    private const val CID_CACHE_CAPACITY = 512

    /** cid 一经确定就不会变，但收藏多了会无限增长，所以给了容量上限。 */
    private val cidCache = object : LruCache<String, Long>(CID_CACHE_CAPACITY) {}

    data class VideoDetail(
        val bvid: String,
        val cid: Long,
        val title: String,
        val coverUrl: String,
        val author: String,
        val duration: Int,
        val collectionTitle: String? = null
    )

    data class QualityOption(
        val quality: Int,
        val description: String,
        val videoUrl: String?,
        val audioUrl: String?
    )

    data class PlayUrlResult(
        val videoQualities: List<QualityOption>,
        val audioQualities: List<QualityOption>
    )

    data class SearchResult(
        val videos: List<BiliVideo>,
        val hasMore: Boolean,
        val errorCode: Int
    )

    private fun cleanHtml(text: String): String =
        Html.fromHtml(text, Html.FROM_HTML_MODE_LEGACY).toString()

    private fun headersOf(cookie: String): Map<String, String> =
        if (cookie.isEmpty()) emptyMap() else mapOf("Cookie" to cookie)

    fun resolveCid(bvid: String, cookie: String = ""): Long? {
        cidCache.get(bvid)?.let { return it }
        val url = "https://api.bilibili.com/x/web-interface/view?bvid=$bvid"
        return try {
            BiliRateLimit.guard()
            val json = HttpUtils.get(
                url,
                headersOf(cookie),
                connectTimeout = AUDIO_RESOLVE_TIMEOUT_MS,
                readTimeout = AUDIO_RESOLVE_TIMEOUT_MS
            )
            val obj = JSONObject(json)
            if (obj.optInt("code") != 0) return null
            val cid = obj.optJSONObject("data")?.optLong("cid", 0L) ?: 0L
            if (cid <= 0L) null else cid.also { cidCache.put(bvid, it) }
        } catch (e: HttpUtils.HttpStatusException) {
            noteHttpFailure("获取 cid", e, cookie)
            null
        } catch (e: Exception) {
            AppLog.d(TAG, "获取 cid 失败: ${e.message}")
            null
        }
    }

    fun getAudioUrlsByQuality(
        bvid: String,
        cookie: String = "",
        preferredId: Int = BiliAudioQuality.DEFAULT.id
    ): List<String> {
        val cid = resolveCid(bvid, cookie) ?: return emptyList()
        val headers = headersOf(cookie)
        val dashUrls = try {
            BiliRateLimit.guard()
            val json = HttpUtils.getWithRetry(
                "https://api.bilibili.com/x/player/playurl" +
                    "?bvid=$bvid&cid=$cid&qn=16&fnval=16&fnver=0&fourk=0&otype=json",
                headers = headers,
                maxRetries = 2,
                connectTimeout = AUDIO_RESOLVE_TIMEOUT_MS,
                readTimeout = AUDIO_RESOLVE_TIMEOUT_MS
            )
            val obj = JSONObject(json)
            if (obj.optInt("code") != 0) emptyList()
            else {
                val audios = obj.optJSONObject("data")
                    ?.optJSONObject("dash")
                    ?.optJSONArray("audio")
                if (audios == null) emptyList()
                else {
                    val byId = LinkedHashMap<Int, MutableList<String>>()
                    for (i in 0 until audios.length()) {
                        val a = audios.optJSONObject(i) ?: continue
                        val id = a.optInt("id", 0)
                        val base = a.optString("baseUrl", "")
                        if (id == 0 || base.isEmpty() || byId.containsKey(id)) continue

                        val urls = mutableListOf(normalizeUrl(base))
                        val backup = a.optJSONArray("backupUrl")
                        if (backup != null) {
                            for (j in 0 until backup.length()) {
                                val u = backup.optString(j, "")
                                if (u.isNotEmpty()) urls.add(normalizeUrl(u))
                            }
                        }
                        byId[id] = urls
                    }
                    BiliAudioQuality.fallbackOrder(byId.keys.toList(), preferredId)
                        .flatMap { byId[it] ?: emptyList() }
                        .distinct()
                }
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "解析 dash 播放地址失败: ${e.message}")
            emptyList()
        }
        // 按后端类型分派：原始地址（去重、*ov 降级）→ UPOS 国内镜像 → PCDN 官方代理。
        // 首次起播仍用列表第一条（顺序不变），扩展项只服务失败后的重试。
        // 见 BiliCdnRouter 的类型判据与"可失败"约束。
        if (dashUrls.isNotEmpty()) return BiliCdnRouter.buildCandidates(dashUrls)

        return try {
            BiliRateLimit.guard()
            val json = HttpUtils.get(
                "https://api.bilibili.com/x/player/playurl" +
                    "?bvid=$bvid&cid=$cid&qn=16&fnval=1&fnver=0&fourk=0&otype=json",
                headers,
                connectTimeout = AUDIO_RESOLVE_TIMEOUT_MS,
                readTimeout = AUDIO_RESOLVE_TIMEOUT_MS
            )
            val obj = JSONObject(json)
            val durl = obj.optJSONObject("data")?.optJSONArray("durl")
            if (obj.optInt("code") == 0 && durl != null && durl.length() > 0) {
                listOf(normalizeUrl(durl.optJSONObject(0)?.optString("url", "").orEmpty()))
                    .filter { it.isNotEmpty() }
            } else emptyList()
        } catch (e: Exception) {
            AppLog.d(TAG, "解析 durl 播放地址失败: ${e.message}")
            emptyList()
        }
    }

    private fun normalizeUrl(u: String): String = BiliUrls.normalize(u)

    /**
     * @param cookie 这次请求实际带出去的 Cookie。判据必须是
     *   [com.tilixibiesi.data.BiliCookieStore.isLoginIdentity]：降级之后带的是**游客**身份，
     *   拿 `cookie.isNotEmpty()` 当"带了登录 Cookie"会让每次失败都继续走"先降级"分支，
     *   全局闸门永远不生效。
     */
    private fun noteHttpFailure(
        name: String,
        e: HttpUtils.HttpStatusException,
        cookie: String
    ): Boolean {
        if (e.isRateLimited) {
            BiliRateLimit.noteHttpRateLimit(
                wasCookieSent = BiliCookieStore.isLoginIdentity(cookie)
            )
            AppLog.d(TAG, "$name 被风控（HTTP ${e.code}）")
            return true
        }
        AppLog.d(TAG, "$name 失败: HTTP ${e.code}")
        return false
    }

    fun searchVideosPage(
        keyword: String,
        page: Int = 1,
        cookie: String = ""
    ): SearchResult {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val url = "https://api.bilibili.com/x/web-interface/search/type" +
            "?search_type=video&keyword=$encoded&page=$page&page_size=20"
        val headers = headersOf(cookie)
        try {
            BiliRateLimit.guard()
        } catch (_: HttpUtils.RateLimitedException) {
            return SearchResult(emptyList(), false, BiliAuthApi.CODE_RATE_LIMITED)
        }
        return try {
            val json = HttpUtils.getWithRetry(url, headers)
            val obj = JSONObject(json)
            val code = obj.optInt("code", -1)
            if (code != 0) {
                BiliRateLimit.noteBusinessCode(code)
                return SearchResult(emptyList(), false, code)
            }
            BiliRateLimit.markOk()
            // data / result 缺失是正常分支（例如被降级过滤），不是异常
            val data = obj.optJSONObject("data")
                ?: return SearchResult(emptyList(), false, 0)
            val numPages = data.optInt("numPages", 0)
            val result = data.optJSONArray("result")
                ?: return SearchResult(emptyList(), false, 0)
            val list = mutableListOf<BiliVideo>()
            for (i in 0 until result.length()) {
                val item = result.optJSONObject(i) ?: continue
                if (item.optString("type") != "video") continue
                val bvid = item.optString("bvid", "")
                if (bvid.isEmpty()) continue
                list.add(
                    BiliVideo(
                        bvid = bvid,
                        title = cleanHtml(item.optString("title", "")),
                        author = item.optString("author", ""),
                        coverUrl = item.optString("pic", ""),
                        duration = item.optString("duration", "")
                    )
                )
            }
            SearchResult(list, page < numPages, 0)
        } catch (e: HttpUtils.HttpStatusException) {
            noteHttpFailure("搜索", e, cookie)
            SearchResult(emptyList(), false, if (e.isRateLimited) BiliAuthApi.CODE_RATE_LIMITED else -1)
        } catch (e: Exception) {
            AppLog.d(TAG, "搜索请求失败: ${e.message}")
            SearchResult(emptyList(), false, -1)
        }
    }

    fun getVideoDetail(bvid: String, cookie: String = ""): VideoDetail? {
        val url = "https://api.bilibili.com/x/web-interface/view?bvid=$bvid"
        return try {
            BiliRateLimit.guard()
            val json = HttpUtils.getWithRetry(url, headersOf(cookie))
            val obj = JSONObject(json)
            if (obj.optInt("code", -1) != 0) return null
            // 缺 data 时返回 null，而不是抛异常让整条详情消失
            val data = obj.optJSONObject("data") ?: return null
            val cid = data.optLong("cid", 0L)
            if (cid <= 0L) return null
            VideoDetail(
                bvid = data.optString("bvid", bvid),
                cid = cid,
                title = cleanHtml(data.optString("title", "")),
                coverUrl = data.optString("pic", ""),
                author = data.optJSONObject("owner")?.optString("name", "").orEmpty(),
                duration = data.optInt("duration", 0),
                collectionTitle = data.optJSONObject("ugc_season")
                    ?.optString("title", "")
                    ?.takeIf { it.isNotEmpty() }
            )
        } catch (e: HttpUtils.HttpStatusException) {
            noteHttpFailure("视频详情", e, cookie)
            null
        } catch (e: Exception) {
            AppLog.d(TAG, "解析视频详情失败: ${e.message}")
            null
        }
    }

    fun getPlayUrls(bvid: String, cid: Long, cookie: String = ""): PlayUrlResult? {
        val url = "https://api.bilibili.com/x/player/playurl" +
            "?bvid=$bvid&cid=$cid&qn=127&fnval=4048&fnver=0&fourk=1&otype=json"
        return try {
            BiliRateLimit.guard()
            val json = HttpUtils.getWithRetry(url, headersOf(cookie))
            val obj = JSONObject(json)
            if (obj.optInt("code", -1) != 0) return null
            val data = obj.optJSONObject("data") ?: return null

            val videoQualities = mutableListOf<QualityOption>()
            val audioQualities = mutableListOf<QualityOption>()

            val dash = data.optJSONObject("dash")
            if (dash != null) {
                val videos = dash.optJSONArray("video")
                if (videos != null) {
                    for (i in 0 until videos.length()) {
                        val v = videos.optJSONObject(i) ?: continue
                        val base = v.optString("baseUrl", "")
                        if (base.isEmpty()) continue
                        videoQualities.add(
                            QualityOption(
                                quality = v.optInt("id", 0),
                                description = v.optString("codecs", "") + " " +
                                    formatResolution(v.optInt("width", 0), v.optInt("height", 0)),
                                videoUrl = normalizeUrl(base),
                                audioUrl = null
                            )
                        )
                    }
                }
                val audios = dash.optJSONArray("audio")
                if (audios != null) {
                    for (i in 0 until audios.length()) {
                        val a = audios.optJSONObject(i) ?: continue
                        val base = a.optString("baseUrl", "")
                        if (base.isEmpty()) continue
                        audioQualities.add(
                            QualityOption(
                                quality = a.optInt("id", 0),
                                description = a.optString("codecs", "") +
                                    " " + (a.optInt("bandwidth", 0) / 1000).toString() + "kbps",
                                videoUrl = null,
                                audioUrl = normalizeUrl(base)
                            )
                        )
                    }
                }
            }
            PlayUrlResult(videoQualities, audioQualities)
        } catch (e: HttpUtils.HttpStatusException) {
            noteHttpFailure("播放地址", e, cookie)
            null
        } catch (e: Exception) {
            AppLog.d(TAG, "解析播放地址失败: ${e.message}")
            null
        }
    }

    private fun formatResolution(w: Int, h: Int): String = when {
        h >= 2160 -> "4K"
        h >= 1080 -> "1080P"
        h >= 720 -> "720P"
        h >= 480 -> "480P"
        h >= 360 -> "360P"
        else -> "${h}P"
    }
}
