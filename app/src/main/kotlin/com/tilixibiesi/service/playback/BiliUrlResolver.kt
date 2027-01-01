package com.tilixibiesi.service.playback

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog

import android.os.Handler

/**
 * B 站音频地址的解析状态与异步解析入口。
 * 线程约定：所有状态只能在主线程写，io 线程只算结果、`mainHandler.post` 回主线程落地。
 * [resolve] 把 [PlaybackSession.generation] 带到回调并校验代际号，过期结果一律丢弃。
 */
class BiliUrlResolver(private val mainHandler: Handler) {

    private companion object {
        const val TAG = "BiliUrlResolver"
    }

    private val urlsByBvid = HashMap<String, List<String>>()
    private val retryIndexByBvid = HashMap<String, Int>()
    private val qualityByBvid = HashMap<String, Int>()

    /** 当前正在播放的 B 站曲目 id（`BV...` 或 `av...`）。 */
    var currentBvid: String? = null
        private set

    /** 同一个 bvid 的失败次数（含重解析后失败），用于熔断。 */
    var failCount: Int = 0
        private set

    fun bind(bvid: String) {
        currentBvid = bvid
        failCount = 0
    }

    /**
     * 这一首重新开始时的结果落地（仅主线程）：清零 [failCount]；
     * 失败后重解析须用 [applyResolvedAfterFailure]，不可混用。
     */
    fun applyResolved(bvid: String, urls: List<String>, qualityId: Int, resetRetry: Boolean) {
        if (urls.isEmpty()) return
        urlsByBvid[bvid] = urls
        qualityByBvid[bvid] = qualityId
        if (resetRetry) retryIndexByBvid[bvid] = 0
        if (currentBvid == bvid) failCount = 0
    }

    /**
     * 失败后重解析落地：换地址与音质但保留 [failCount] 以维持熔断；`retryIndexByBvid` 置 1
     * （下标 0 已被立即 prepare 消费），保证不重复撞同一地址也不残留越界游标。
     * 与 [applyResolved] 不可混用。
     */
    fun applyResolvedAfterFailure(
        bvid: String,
        urls: List<String>,
        qualityId: Int
    ) {
        if (urls.isEmpty()) return
        urlsByBvid[bvid] = urls
        qualityByBvid[bvid] = qualityId
        retryIndexByBvid[bvid] = 1
    }

    /**
     * 按后台探针结果重排候选：保留已试前缀与 [retryIndexByBvid] / [failCount]（游标语义不变），
     * 已验证地址移到游标之后供 [nextUrl] 取用。
     * @param verified 探针确认为音频的地址集合（按原顺序）
     */
    fun prioritizeVerified(bvid: String, verified: List<String>) {
        val existing = urlsByBvid[bvid] ?: return
        if (verified.isEmpty()) return
        val cursor = (retryIndexByBvid[bvid] ?: 0).coerceIn(0, existing.size)
        // 已试过的前缀原样保留（见 [retryIndexByBvid] 游标语义），不得再次重试。
        val triedPrefix = existing.take(cursor)
        val pool = existing.drop(cursor)
        val verifiedSet = verified.toHashSet()
        val ok = pool.filter { it in verifiedSet }
        if (ok.isEmpty()) return
        val rest = pool.filterNot { it in verifiedSet }
        val reordered = triedPrefix + ok + rest
        if (reordered == existing) return
        urlsByBvid[bvid] = reordered
        AppLog.d(TAG, "按探针结果重排候选：${ok.size} 条已验证地址提前")
    }

    fun hasUrls(bvid: String): Boolean = urlsByBvid.containsKey(bvid)

    fun containsUrl(bvid: String, url: String): Boolean =
        urlsByBvid[bvid]?.contains(url) == true

    fun qualityOf(bvid: String): Int? = qualityByBvid[bvid]

    /** 取下一个待尝试地址；越界返回 null。仅主线程调用。 */
    fun nextUrl(bvid: String): String? {
        val urls = urlsByBvid[bvid] ?: return null
        val idx = retryIndexByBvid[bvid] ?: 0
        return if (idx < urls.size) urls[idx] else null
    }

    fun advanceRetry(bvid: String) {
        retryIndexByBvid[bvid] = (retryIndexByBvid[bvid] ?: 0) + 1
    }

    /** 记一次失败；返回是否已达熔断阈值（调用方应换下一首）。 */
    fun noteFailure(threshold: Int): Boolean {
        failCount++
        return failCount >= threshold
    }

    fun forget(bvid: String) {
        urlsByBvid.remove(bvid)
        retryIndexByBvid.remove(bvid)
        qualityByBvid.remove(bvid)
    }

    fun clear() {
        urlsByBvid.clear()
        retryIndexByBvid.clear()
        qualityByBvid.clear()
        currentBvid = null
        failCount = 0
    }

    /**
     * 所有异步取地址的唯一入口：io 线程 [fetch]，主线程落地前校验 [isCurrent]（见 [PlaybackSession.generation]）。
     * @param fetch io 线程取地址动作
     * @param onResult 主线程回调，仅代际有效且结果非空时调用
     * @param onEmpty 主线程回调，解析结果为空时调用
     */
    fun resolve(
        gen: Int,
        isCurrent: (Int) -> Boolean,
        fetch: () -> List<String>,
        onResult: (List<String>) -> Unit,
        onEmpty: () -> Unit
    ) {
        AppExecutors.io.execute {
            val urls = runCatching { fetch() }
                .onFailure { AppLog.d(TAG, "解析音频地址失败: ${it.message}") }
                .getOrDefault(emptyList())
            mainHandler.post {
                if (!isCurrent(gen)) {
                    AppLog.d(TAG, "丢弃过期解析结果(gen=$gen)")
                    return@post
                }
                val first = urls.firstOrNull()
                if (first != null) onResult(urls) else onEmpty()
            }
        }
    }
}
