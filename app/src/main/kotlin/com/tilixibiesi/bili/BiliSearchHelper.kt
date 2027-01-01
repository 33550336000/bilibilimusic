package com.tilixibiesi.bili
import com.tilixibiesi.model.BiliVideo
import com.tilixibiesi.util.AppLog

import android.os.Build
import android.text.Html
import android.util.LruCache

import java.net.URLEncoder

/**
 * B 站 Web 接口的读取封装：搜索、视频详情、播放地址。
 * 所有方法同步阻塞，必须在后台线程调用；请求统一走 [BiliJsonApi]（限流闸门与风控记账见 [BiliJsonApi.Policies]），
 * 本对象只把 [BiliJsonApi.Outcome] 映射回返回值。
 * 地址形态不统一（`//`、http、`@480w.webp` 等），统一由 [BiliUrls] 规整。
 * 一律用 `opt*` 取值容忍服务端省略字段，仅 `bvid`/`cid` 为必需；未登录可搜索，但播放地址仅 360P。
 */
object BiliSearchHelper {
    private const val TAG = "BiliSearchHelper"
    private const val CID_CACHE_CAPACITY = 512

    /** cid 一经确定就不会变，用有界 LruCache 控制内存增长。 */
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
        if (Build.VERSION.SDK_INT >= 24) {
            Html.fromHtml(text, Html.FROM_HTML_MODE_LEGACY).toString()
        } else {
            @Suppress("DEPRECATION")
            Html.fromHtml(text).toString()
        }

    fun resolveCid(bvid: String, cookie: String = ""): Long? {
        cidCache.get(bvid)?.let { return it }
        val url = "https://api.bilibili.com/x/web-interface/view?bvid=$bvid"
        val outcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.RESOLVE_CID,
            url = url,
            headers = BiliRequestHeaders.cookieOnly(cookie),
            cookie = cookie,
            parse = { obj ->
                val cid = obj.optJSONObject("data")?.optLong("cid", 0L) ?: 0L
                if (cid <= 0L) null else cid.also { cidCache.put(bvid, it) }
            }
        )
        return when (outcome) {
            is BiliJsonApi.Outcome.Ok -> outcome.valueAs<Long?>()
            is BiliJsonApi.Outcome.BusinessError -> null
            is BiliJsonApi.Outcome.HttpError -> {
                logHttpFailure("获取 cid", outcome)
                null
            }
            is BiliJsonApi.Outcome.RateLimited -> {
                AppLog.d(TAG, "获取 cid 失败: B 站风控中，本次请求已跳过")
                null
            }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "获取 cid 失败: ${outcome.cause?.message}")
                null
            }
        }
    }

    fun getAudioUrlsByQuality(
        bvid: String,
        cookie: String = "",
        preferredId: Int = BiliAudioQuality.DEFAULT.id
    ): List<String> {
        val cid = resolveCid(bvid, cookie) ?: return emptyList()
        val headers = BiliRequestHeaders.cookieOnly(cookie)
        // AUDIO_URLS_* 策略不记风控账，仅记日志，见 [BiliJsonApi.Policies]
        val dashOutcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.AUDIO_URLS_DASH,
            url = "https://api.bilibili.com/x/player/playurl" +
                "?bvid=$bvid&cid=$cid&qn=16&fnval=16&fnver=0&fourk=0&otype=json",
            headers = headers,
            cookie = cookie,
            parse = { obj ->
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
        )
        val dashUrls: List<String> = when (dashOutcome) {
            is BiliJsonApi.Outcome.Ok -> dashOutcome.valueAs<List<String>>()
            is BiliJsonApi.Outcome.BusinessError -> emptyList()
            is BiliJsonApi.Outcome.HttpError -> {
                AppLog.d(TAG, "解析 dash 播放地址失败: HTTP ${dashOutcome.statusCode}")
                emptyList()
            }
            is BiliJsonApi.Outcome.RateLimited -> {
                AppLog.d(TAG, "解析 dash 播放地址失败: B 站风控中，本次请求已跳过")
                emptyList()
            }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "解析 dash 播放地址失败: ${dashOutcome.cause?.message}")
                emptyList()
            }
        }
        // 按后端类型分派：原始地址（去重、*ov 降级）→ UPOS 国内镜像 → PCDN 官方代理；
        // 首条用于起播，顺序不得改变，扩展项只用于失败重试。见 [BiliCdnRouter]。
        if (dashUrls.isNotEmpty()) return BiliCdnRouter.buildCandidates(dashUrls)

        val durlOutcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.AUDIO_URLS_DURL,
            url = "https://api.bilibili.com/x/player/playurl" +
                "?bvid=$bvid&cid=$cid&qn=16&fnval=1&fnver=0&fourk=0&otype=json",
            headers = headers,
            cookie = cookie,
            parse = { obj ->
                val durl = obj.optJSONObject("data")?.optJSONArray("durl")
                if (durl == null || durl.length() <= 0) emptyList()
                else listOf(normalizeUrl(durl.optJSONObject(0)?.optString("url", "").orEmpty()))
                    .filter { it.isNotEmpty() }
            }
        )
        return when (durlOutcome) {
            is BiliJsonApi.Outcome.Ok -> durlOutcome.valueAs<List<String>>()
            is BiliJsonApi.Outcome.BusinessError -> emptyList()
            is BiliJsonApi.Outcome.HttpError -> {
                AppLog.d(TAG, "解析 durl 播放地址失败: HTTP ${durlOutcome.statusCode}")
                emptyList()
            }
            is BiliJsonApi.Outcome.RateLimited -> {
                AppLog.d(TAG, "解析 durl 播放地址失败: B 站风控中，本次请求已跳过")
                emptyList()
            }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "解析 durl 播放地址失败: ${durlOutcome.cause?.message}")
                emptyList()
            }
        }
    }

    private fun normalizeUrl(u: String): String = BiliUrls.normalize(u)

    private fun logHttpFailure(name: String, e: BiliJsonApi.Outcome.HttpError) {
        if (e.isRateLimited) {
            AppLog.d(TAG, "$name 被风控（HTTP ${e.statusCode}）")
        } else {
            AppLog.d(TAG, "$name 失败: HTTP ${e.statusCode}")
        }
    }

    fun searchVideosPage(
        keyword: String,
        page: Int = 1,
        cookie: String = ""
    ): SearchResult {
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val url = "https://api.bilibili.com/x/web-interface/search/type" +
            "?search_type=video&keyword=$encoded&page=$page&page_size=20"
        val headers = BiliRequestHeaders.cookieOnly(cookie)
        val outcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.SEARCH_VIDEOS,
            url = url,
            headers = headers,
            cookie = cookie,
            parse = { obj ->
                val data = obj.optJSONObject("data")
                    ?: return@request SearchResult(emptyList(), false, 0)
                val numPages = data.optInt("numPages", 0)
                val result = data.optJSONArray("result")
                    ?: return@request SearchResult(emptyList(), false, 0)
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
            }
        )
        return when (outcome) {
            is BiliJsonApi.Outcome.Ok -> outcome.valueAs<SearchResult>()
            is BiliJsonApi.Outcome.BusinessError ->
                SearchResult(emptyList(), false, outcome.code)
            is BiliJsonApi.Outcome.HttpError -> {
                logHttpFailure("搜索", outcome)
                SearchResult(
                    emptyList(),
                    false,
                    BiliJsonApi.httpFailureCode(
                        outcome.isRateLimited,
                        BiliAuthApi.CODE_RATE_LIMITED,
                        -1
                    )
                )
            }
            is BiliJsonApi.Outcome.RateLimited ->
                SearchResult(emptyList(), false, BiliAuthApi.CODE_RATE_LIMITED)
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "搜索请求失败: ${outcome.cause?.message}")
                SearchResult(emptyList(), false, -1)
            }
        }
    }

    fun getVideoDetail(bvid: String, cookie: String = ""): VideoDetail? {
        val url = "https://api.bilibili.com/x/web-interface/view?bvid=$bvid"
        val outcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.VIDEO_DETAIL,
            url = url,
            headers = BiliRequestHeaders.cookieOnly(cookie),
            cookie = cookie,
            parse = { obj ->
                val data = obj.optJSONObject("data") ?: return@request null
                val cid = data.optLong("cid", 0L)
                if (cid <= 0L) return@request null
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
            }
        )
        return when (outcome) {
            is BiliJsonApi.Outcome.Ok -> outcome.valueAs<VideoDetail?>()
            is BiliJsonApi.Outcome.BusinessError -> null
            is BiliJsonApi.Outcome.HttpError -> {
                logHttpFailure("视频详情", outcome)
                null
            }
            is BiliJsonApi.Outcome.RateLimited -> {
                AppLog.d(TAG, "解析视频详情失败: B 站风控中，本次请求已跳过")
                null
            }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "解析视频详情失败: ${outcome.cause?.message}")
                null
            }
        }
    }

    fun getPlayUrls(bvid: String, cid: Long, cookie: String = ""): PlayUrlResult? {
        val url = "https://api.bilibili.com/x/player/playurl" +
            "?bvid=$bvid&cid=$cid&qn=127&fnval=4048&fnver=0&fourk=1&otype=json"
        val outcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.PLAY_URLS,
            url = url,
            headers = BiliRequestHeaders.cookieOnly(cookie),
            cookie = cookie,
            parse = { obj ->
                val data = obj.optJSONObject("data") ?: return@request null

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
            }
        )
        return when (outcome) {
            is BiliJsonApi.Outcome.Ok -> outcome.valueAs<PlayUrlResult?>()
            is BiliJsonApi.Outcome.BusinessError -> null
            is BiliJsonApi.Outcome.HttpError -> {
                logHttpFailure("播放地址", outcome)
                null
            }
            is BiliJsonApi.Outcome.RateLimited -> {
                AppLog.d(TAG, "解析播放地址失败: B 站风控中，本次请求已跳过")
                null
            }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "解析播放地址失败: ${outcome.cause?.message}")
                null
            }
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
