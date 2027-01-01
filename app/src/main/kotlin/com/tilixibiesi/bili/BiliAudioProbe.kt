package com.tilixibiesi.bili

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort

import java.net.HttpURLConnection
import java.net.URL

/**
 * 音频直链可用性探针：交给 `MediaPlayer` 前用 `Range: bytes=0-15` 校验前 16 字节
 * 是否为已知音频魔数或声明的音频类型，避免等播放器 prepare 失败。
 * 筛选而非否决：明确非 2xx/空响应/字节够多却无音频特征（[Verdict.NOT_AUDIO]）才剔除；
 * 超时、连接异常、字节不足等拿不准的情况交回播放器按原逻辑处理。
 * 阻塞网络调用，只能在 io 线程；调用点在 `BiliSearchHelper.getAudioUrlsByQuality` 的 io 路径上。
 */
internal object BiliAudioProbe {

    private const val TAG = "BiliAudioProbe"

    private const val PROBE_BYTES = 16

    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 3_000

    private const val PROBE_TOTAL_TIMEOUT_MS = 6_000L

    private const val MAX_PROBES = 8

    private enum class Verdict { AUDIO, NOT_AUDIO, UNKNOWN }

/**
 * 并行探测 [urls]，返回**确认可用**的地址（保持原顺序）；排除代理变体（[BiliCdnRouter.isProxyUrl]）。
 * 仅返回 [Verdict.AUDIO]，未返回的地址仍留在候选列表重试，故误判不会使能播的歌播不了（见类注释）。
 * 复用 [AppExecutors.io] 并发，受 [PROBE_TOTAL_TIMEOUT_MS] 总时限约束。
 * @param urls 已按音质优先级排好序的候选地址
 * @param maxProbes 从头最多探测条数
 */
    fun probeAvailable(urls: List<String>, maxProbes: Int = MAX_PROBES): List<String> {
        val targets = urls
            // 代理变体不参与探针，避免兜底被认证提前（见 [BiliCdnRouter.isProxyUrl]）。
            .filterNot { BiliCdnRouter.isProxyUrl(it) }
            .take(maxProbes.coerceAtLeast(1))
        if (targets.isEmpty()) return emptyList()
        val results = arrayOfNulls<Verdict>(targets.size)
        val latch = java.util.concurrent.CountDownLatch(targets.size)
        targets.forEachIndexed { i, url ->
            AppExecutors.io.execute {
                try {
                    results[i] = probe(url)
                } finally {
                    latch.countDown()
                }
            }
        }
        bestEffort { latch.await(PROBE_TOTAL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
        val available = targets.filterIndexed { i, _ -> results[i] == Verdict.AUDIO }
        if (available.isNotEmpty()) {
            AppLog.d(TAG, "探针：${targets.size} 条中 ${available.size} 条确认可用")
        }
        return available
    }

    private fun probe(url: String): Verdict {
        if (!url.startsWith("http")) return Verdict.UNKNOWN
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = READ_TIMEOUT_MS
            // 跟随重定向：镜像节点可能 302 到另一可用节点，不跟会误判为不可用。
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            conn.setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
            conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            )
            val code = conn.responseCode
            if (code !in 200..299) {
                AppLog.d(TAG, "探针 HTTP $code: ${hostOf(url)}")
                return Verdict.NOT_AUDIO
            }
            val bytes = conn.inputStream.use { input ->
                val buf = ByteArray(PROBE_BYTES)
                var read = 0
                while (read < buf.size) {
                    val n = input.read(buf, read, buf.size - read)
                    if (n <= 0) break
                    read += n
                }
                buf.copyOf(read)
            }
            if (bytes.isEmpty()) return Verdict.NOT_AUDIO
            when {
                looksLikeAudio(bytes) -> Verdict.AUDIO
                isDeclaredAudio(conn.contentType) -> Verdict.AUDIO
                bytes.size >= 8 -> Verdict.NOT_AUDIO
                else -> Verdict.UNKNOWN
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "探针未得出结论(${hostOf(url)}): ${e.message}")
            Verdict.UNKNOWN
        } finally {
            bestEffort { conn?.disconnect() }
        }
    }

    /** 已知音频容器魔数：`ftyp`(m4s)、`ID3`、`OggS`、`fLaC`、ADTS、RIFF/WAVE。 */
    private fun looksLikeAudio(b: ByteArray): Boolean {
        if (b.size >= 12 && b[4] == 'f'.code.toByte() && b[5] == 't'.code.toByte() &&
            b[6] == 'y'.code.toByte() && b[7] == 'p'.code.toByte()
        ) {
            return true
        }
        if (b.size >= 3 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() &&
            b[2] == '3'.code.toByte()
        ) {
            return true
        }
        if (b.size >= 4 && b[0] == 'O'.code.toByte() && b[1] == 'g'.code.toByte() &&
            b[2] == 'g'.code.toByte() && b[3] == 'S'.code.toByte()
        ) {
            return true
        }
        if (b.size >= 4 && b[0] == 'f'.code.toByte() && b[1] == 'L'.code.toByte() &&
            b[2] == 'a'.code.toByte() && b[3] == 'C'.code.toByte()
        ) {
            return true
        }
        if (b.size >= 2 && b[0] == 0xFF.toByte() && (b[1].toInt() and 0xF6) == 0xF0) {
            return true
        }
        if (b.size >= 12 && b[0] == 'R'.code.toByte() && b[1] == 'I'.code.toByte() &&
            b[2] == 'F'.code.toByte() && b[3] == 'F'.code.toByte()
        ) {
            return true
        }
        return false
    }

    private fun isDeclaredAudio(contentType: String?): Boolean {
        val type = contentType?.lowercase() ?: return false
        return type.startsWith("audio/") || type.startsWith("video/") ||
            type.startsWith("application/octet-stream")
    }

    /** 日志只打 host：完整 URL 带签名参数，长且敏感。 */
    private fun hostOf(url: String): String =
        runCatching { URL(url).host ?: url }.getOrDefault(url)
}
