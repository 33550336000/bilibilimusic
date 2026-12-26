package com.tilixibiesi.bili

import com.tilixibiesi.network.HttpUtils
import com.tilixibiesi.util.AppLog

object BiliLyricHelper {
    private const val TAG = "BiliLyricHelper"

    private const val MARK_SONG_OFFSET = "[song_offset]"
    private const val MARK_END_POINT = "[end_point]"

    private const val TIMEOUT_MS = 8_000

    private const val TAIL_HOLD_SEC = 6f

    private val baseHeaders: Map<String, String> = BiliRequestHeaders.apiHeaders()

    private fun headersWithCookie(cookie: String): Map<String, String> =
        BiliRequestHeaders.apiHeaders(cookie)

    private const val CACHE_CAPACITY = 24
    private val cache = object : LinkedHashMap<String, BiliLyric?>(CACHE_CAPACITY, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, BiliLyric?>?): Boolean =
            size > CACHE_CAPACITY
    }

    private fun cached(key: String): BiliLyric? = synchronized(cache) { cache[key] }

    private fun hasCache(key: String): Boolean = synchronized(cache) { cache.containsKey(key) }

    private fun putCache(key: String, value: BiliLyric?) {
        synchronized(cache) { cache[key] = value }
    }

    fun fetch(bvid: String, cid: Long, durationSec: Int = 0, cookie: String = ""): BiliLyric? {
        if (bvid.isEmpty() || cid <= 0L) return null
        val key = "$bvid/$cid"
        if (hasCache(key)) return cached(key)

        val result = fetchFromMusicLibrary(bvid, cid, durationSec, cookie)
            ?: fetchFromSubtitle(bvid, cid, cookie)

        putCache(key, result)
        return result
    }

    private fun fetchFromSubtitle(bvid: String, cid: Long, cookie: String): BiliLyric? {
        return try {
            val tracks = BiliSubtitleHelper.fetchTracks(bvid, cid, cookie)
            if (tracks.isEmpty()) return null
            val track = tracks.firstOrNull { !it.isAi } ?: tracks.first()

            val cues = BiliSubtitleHelper.fetchCues(track, cookie)
            if (cues.isEmpty()) return null

            val lines = cues.mapNotNull { cue ->
                val text = cue.content
                    .replace("\\N", " ")
                    .replace("\\n", " ")
                    .replace("\n", " ")
                    .trim()
                if (text.isEmpty() || cue.toSec <= cue.fromSec) null
                else LyricLine(cue.fromSec, cue.toSec, text)
            }
            if (lines.isEmpty()) null else BiliLyric(lines, BiliLyric.Source.SUBTITLE)
        } catch (_: Exception) {
            AppLog.d(TAG, "从字幕接口获取歌词失败")
            null
        }
    }

    /** 仅记 HTTP 失败日志；风控记账已由 [BiliJsonApi] 按策略完成。 */
    private fun logHttpFailure(name: String, e: BiliJsonApi.Outcome.HttpError) {
        AppLog.d(TAG, "$name 失败: HTTP ${e.statusCode}")
    }

    private fun fetchFromMusicLibrary(bvid: String, cid: Long, durationSec: Int, cookie: String): BiliLyric? {
        val musicIdOutcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.LYRIC_MUSIC_ID,
            url = "https://api.bilibili.com/x/player/wbi/v2?bvid=$bvid&cid=$cid",
            headers = headersWithCookie(cookie),
            cookie = cookie,
            parse = { obj ->
                obj.optJSONObject("data")
                    ?.optJSONObject("bgm_info")
                    ?.optString("music_id", "")
                    ?.takeIf { it.isNotEmpty() }
            }
        )
        val musicId: String = when (musicIdOutcome) {
            is BiliJsonApi.Outcome.Ok ->
                musicIdOutcome.valueAs<String?>() ?: return null
            is BiliJsonApi.Outcome.BusinessError -> return null
            is BiliJsonApi.Outcome.HttpError -> {
                logHttpFailure("请求歌词 music_id", musicIdOutcome)
                return null
            }
            is BiliJsonApi.Outcome.RateLimited -> {
                AppLog.d(TAG, "歌词查询已跳过（限流中）")
                return null
            }
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "请求歌词 music_id 失败")
                return null
            }
        }

        val lyricUrlOutcome = BiliJsonApi.request(
            policy = BiliJsonApi.Policies.LYRIC_MV,
            url = "https://api.bilibili.com/x/copyright-music-publicity/bgm/detail?music_id=$musicId",
            headers = baseHeaders,
            cookie = cookie,
            parse = { obj ->
                obj.optJSONObject("data")
                    ?.optString("mv_lyric", "")
                    ?.takeIf { it.isNotEmpty() }
            }
        )
        val lyricUrl: String = when (lyricUrlOutcome) {
            is BiliJsonApi.Outcome.Ok ->
                lyricUrlOutcome.valueAs<String?>() ?: return null
            is BiliJsonApi.Outcome.BusinessError -> return null
            is BiliJsonApi.Outcome.HttpError -> {
                logHttpFailure("请求 mv_lyric", lyricUrlOutcome)
                return null
            }
            is BiliJsonApi.Outcome.RateLimited,
            is BiliJsonApi.Outcome.Failed -> {
                AppLog.d(TAG, "请求 mv_lyric 失败")
                return null
            }
        }

        val lrc = try {
            val bytes = HttpUtils.getBytes(
                normalizeUrl(lyricUrl),
                headersWithCookie(cookie),
                connectTimeout = TIMEOUT_MS,
                readTimeout = TIMEOUT_MS
            )
            BiliDanmakuLoader.decodeBody(bytes)
        } catch (e: HttpUtils.HttpStatusException) {
            AppLog.d(TAG, "解码歌词响应失败: HTTP ${e.code}")
            null
        } catch (_: Exception) {
            AppLog.d(TAG, "解码歌词响应失败")
            null
        } ?: return null

        val lines = parseLrc(lrc)
        if (lines.isEmpty()) return null
        if (!timelineLooksSane(lines, durationSec)) return null

        return BiliLyric(lines, BiliLyric.Source.MUSIC_LIBRARY)
    }

    private val timeTag = Regex("""\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?]""")

    private val metaTag = Regex("""^\[[a-zA-Z#]+:.*]$""")

    fun parseLrc(lrc: String): List<LyricLine> {
        if (lrc.isBlank()) return emptyList()

        var body = lrc
        val startIdx = body.indexOf(MARK_SONG_OFFSET)
        if (startIdx >= 0) {
            val endIdx = body.indexOf(MARK_END_POINT, startIdx)
            body = if (endIdx > startIdx) body.substring(startIdx + MARK_SONG_OFFSET.length, endIdx)
            else body.substring(startIdx + MARK_SONG_OFFSET.length)
        }

        data class Raw(val ms: Int, val text: String)
        val raw = ArrayList<Raw>(128)
        for (line in body.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || metaTag.matches(trimmed)) continue

            val matches = timeTag.findAll(trimmed).toList()
            if (matches.isEmpty()) continue

            val text = trimmed.substring(matches.last().range.last + 1).trim()
            if (text.isEmpty()) continue

            for (m in matches) {
                val min = m.groupValues[1].toIntOrNull() ?: continue
                val sec = m.groupValues[2].toIntOrNull() ?: continue
                val fracMs = when (m.groupValues[3].length) {
                    0 -> 0
                    1 -> (m.groupValues[3].toIntOrNull() ?: 0) * 100
                    2 -> (m.groupValues[3].toIntOrNull() ?: 0) * 10
                    else -> m.groupValues[3].take(3).toIntOrNull() ?: 0
                }
                raw.add(Raw(min * 60_000 + sec * 1_000 + fracMs, text))
            }
        }
        if (raw.isEmpty()) return emptyList()

        raw.sortBy { it.ms }
        val lines = ArrayList<LyricLine>(raw.size)
        for (i in raw.indices) {
            val cur = raw[i]
            val next = raw.getOrNull(i + 1)
            val toMs = when {
                next != null -> next.ms
                else -> cur.ms + (TAIL_HOLD_SEC * 1000).toInt()
            }
            lines.add(LyricLine(cur.ms / 1000f, maxOf(toMs, cur.ms) / 1000f, cur.text))
        }
        return lines
    }

    private fun timelineLooksSane(lines: List<LyricLine>, durationSec: Int): Boolean {
        if (durationSec <= 0) return true
        val last = lines.last().fromSec
        return last <= durationSec + 120f
    }

    private fun normalizeUrl(u: String): String = BiliUrls.normalize(u)
}
