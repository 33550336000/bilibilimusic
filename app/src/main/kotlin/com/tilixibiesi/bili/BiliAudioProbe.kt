package com.tilixibiesi.bili

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort

import java.net.HttpURLConnection
import java.net.URL

/**
 * B 站音频直链的**可用性探针**：在交给 `MediaPlayer` 之前先廉价地问一句
 * "这条地址给的字节到底是不是音频"。
 *
 * ## 它解决的问题
 * 真机日志里有一类失败长这样：
 *
 * ```
 * onError(what=1, extra=-2147483648)
 * PlaybackResolver: 换备选地址重试(播放器错误 1/-2147483648)
 * ```
 *
 * `what=1` 是 `MEDIA_ERROR_UNKNOWN`，`extra=-2147483648` 是 AOSP 的 `UNKNOWN_ERROR`
 * 兜底值 —— 两者都是"底层分类不出来"。结合 AOSP 的实现，这条路径对应的是
 * `GenericSource::initFromDataSource` 里 `cannot create extractor!`：**嗅探前几个字节
 * 认不出任何媒体格式**。也就是 CDN 回了一段根本不是 m4a 的东西（错误 HTML 页、
 * 风控页、空 body），而不是"音频播到一半断了"。
 *
 * 这类失败以前只能靠播放器自己撞上去才知道：每撞一次都要走一轮
 * `onError → recreate() → 重新 prepare`，而 `recreate()` 是 release + new 播放器，
 * 用户侧就是"点了没反应，等很久"。
 *
 * ## 为什么探针能缩短这段等待
 * 用一个 `Range: bytes=0-15` 的请求只取**前 16 字节**（实测 200/206 都支持，
 * 响应体 16 字节、耗时与一次 HEAD 相当），检查：
 * - 状态码必须是 2xx；
 * - 前若干字节要能认出容器魔数（`ftyp`/`ID3`/`OggS`/`fLaC`/ADTS）。
 *
 * 这样"这条地址给的不是音频"能在**几十毫秒**内被判定，不必等播放器 prepare 失败。
 * 一次拿到整个候选列表后逐条探、剔除坏的，通常第一条探针就能把真正能用的那几条挑出来。
 *
 * ## 为什么必须容忍失败
 * 探针本身可能因为网络抖动误判。所以它的语义是**筛选而不是否决**：
 * - 探针肯定失败（明确非音频 / 明确非 2xx）→ 剔除；
 * - 探针**拿不准**（超时、连接异常、字节不足、魔数不认识但状态码正常）→ **保留**，
 *   交回给播放器按原逻辑处理。宁可多试一次，也不能因为探针误判把能播的歌判死。
 *
 * ## 线程
 * 阻塞式网络调用，**只能在 io 线程**执行。调用点在
 * `BiliSearchHelper.getAudioUrlsByQuality` 的返回路径上（已经处于 io 线程）。
 */
internal object BiliAudioProbe {

    private const val TAG = "BiliAudioProbe"

    /** 只取前 16 字节：够覆盖 `ftyp`（offset 4..8）与所有其它容器的起始标记。 */
    private const val PROBE_BYTES = 16

    /** 探针超时。它只是筛选，慢到影响体验就该直接放行（见类注释的"拿不准就保留"）。 */
    private const val CONNECT_TIMEOUT_MS = 3_000
    private const val READ_TIMEOUT_MS = 3_000

    /** 单次批量探测的总时限：后台跑，但不能拖太久。并发交给共享 io 池自己伸缩。 */
    private const val PROBE_TOTAL_TIMEOUT_MS = 6_000L

    /**
     * 每次最多探这么多条。实测一个 bvid 扩展镜像后约 20 条，
     * 但真正需要的只是"前几条里哪条能用"，全探没有意义还会放大请求量。
     */
    private const val MAX_PROBES = 8

    /** 判定结果：只有 [NOT_AUDIO] 会导致地址被剔除。 */
    private enum class Verdict { AUDIO, NOT_AUDIO, UNKNOWN }

    /**
     * 并行探测 [urls]，返回**确认可用**的地址（按原顺序）。
     *
     * 只返回 [Verdict.AUDIO] 的；"拿不准"的不返回——因为这个结果用于"把可信的提前"，
     * 而不是"把不可信的删掉"。未被返回的地址仍留在候选列表里按原顺序重试，
     * 所以探针误判只会让优化失效，不会让能播的歌播不了。
     *
     * ### 为什么并行
     * 单条探针约 0.1~0.3s，串行探 10 条就是 1~3s——那正是要消除的"等待"。
     * 这里用固定上限的并发，在已起播之后的后台线程跑，用户完全无感。
     *
     * @param urls 候选地址（已按音质优先级排好序）
     * @param maxProbes 最多探这么多条（从前往后），避免候选池大时打太多请求
     */
    fun probeAvailable(urls: List<String>, maxProbes: Int = MAX_PROBES): List<String> {
        val targets = urls
            // 代理变体不参与探针：它是多一跳的最后手段，排在候选末尾就是为了"别的都不行
            // 才用它"。让探针把它认证成"已验证"并提前，等于把兜底变成了首选。
            .filterNot { BiliCdnRouter.isProxyUrl(it) }
            .take(maxProbes.coerceAtLeast(1))
        if (targets.isEmpty()) return emptyList()
        // 只探前几条：真正需要的是"第一条不行时下一条能用"，不是给全池做体检。
        val results = arrayOfNulls<Verdict>(targets.size)
        // 直接复用 [AppExecutors.io]：它本身就会按核数扩容（SynchronousQueue + 上限 24），
        // 再自己 new 一个线程池只会在"探针正在跑"时和业务任务抢线程，纯属重复建设。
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
        // 有总时限：个别请求卡住时不能把这次优化变成新的等待来源。
        runCatching { latch.await(PROBE_TOTAL_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS) }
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
            // 必须跟随重定向：实测 `upos-sz-mirrorhw.bilivideo.com` 会 302 跳到另一个
            // 可用节点（`zz12.yirujs.com`），内容仍是合法 m4a。不跟就会把能用的地址
            // 误判成"非音频"，反而砍掉一个本来可用的候选。
            conn.instanceFollowRedirects = true
            conn.requestMethod = "GET"
            // 只要前 16 字节：完整下载一首歌是几 MB，探针绝不能那样做。
            conn.setRequestProperty("Range", "bytes=0-${PROBE_BYTES - 1}")
            conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            )
            val code = conn.responseCode
            // 明确的服务端拒绝：这条地址就是不可用。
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
            // 一个字节都没给：空响应对播放器同样是"建不出 extractor"。
            if (bytes.isEmpty()) return Verdict.NOT_AUDIO
            when {
                looksLikeAudio(bytes) -> Verdict.AUDIO
                // 服务端声明了音频类型、只是我们没认出魔数（例如特殊封装）→ 保留。
                isDeclaredAudio(conn.contentType) -> Verdict.AUDIO
                // 字节够多但毫无音频特征 → 基本可以确定不是音频（常是 HTML/JSON 错误页）。
                bytes.size >= 8 -> Verdict.NOT_AUDIO
                else -> Verdict.UNKNOWN
            }
        } catch (e: Exception) {
            // 超时 / 连接被拒 / TLS 失败：探针没拿到结论，交给播放器。
            AppLog.d(TAG, "探针未得出结论(${hostOf(url)}): ${e.message}")
            Verdict.UNKNOWN
        } finally {
            bestEffort { conn?.disconnect() }
        }
    }

    /**
     * 容器魔数。B 站音频是 `m4s`（ISO-BMFF，前 4 字节是 box 长度、紧接着 `ftyp`），
     * 但历史上也出现过裸 `mp3`/`flac`，所以都要认。
     */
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
        // ADTS（AAC）：同步字 0xFFF 且 layer 位为 00，即 b[1] & 0xF6 == 0xF0。
        if (b.size >= 2 && b[0] == 0xFF.toByte() && (b[1].toInt() and 0xF6) == 0xF0) {
            return true
        }
        // RIFF/WAVE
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

    /** 只取 host 用于日志：完整 URL 带签名参数，长且敏感，不该进日志。 */
    private fun hostOf(url: String): String =
        runCatching { URL(url).host ?: url }.getOrDefault(url)
}
