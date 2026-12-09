package com.tilixibiesi.service.playback

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog

import android.os.Handler

/**
 * B 站音频地址的解析状态与异步解析入口。
 *
 * ### 为什么集中成一个类
 * 重构前这里是五份散落的 `mutableMapOf` + `var`，被主线程、[com.tilixibiesi.util.AppExecutors]
 * 线程池和 `onError` 三条路径交叉读写。`HashMap` 没有内存屏障，并发 put 期间读到半旧值
 * 会表现为"重试到空 URL 就立刻报错"的偶发行为，且极难复现。
 *
 * 现在只有一条规矩：**所有状态只能在主线程写**。io 线程只负责把网络结果算出来，
 * `mainHandler.post` 回主线程后才落地。结构上就不可能再竞态。
 *
 * ### 代际号
 * [resolve] 把 [PlaybackSession.generation] 一路带到回调里，落地前统一校验。
 * 这是重构前 `onError` 重解析路径缺的那一道门——旧代码在这里漏了校验，
 * 于是"解析途中切歌"会把上一首的地址播出来。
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

    /** 同一个 bvid 已经失败过的次数（含"重新解析后又失败"），用于熔断。 */
    var failCount: Int = 0
        private set

    fun bind(bvid: String) {
        currentBvid = bvid
        failCount = 0
    }

    /** 解析结果落地。**只能从主线程调用。** */
    fun applyResolved(bvid: String, urls: List<String>, qualityId: Int, resetRetry: Boolean) {
        if (urls.isEmpty()) return
        urlsByBvid[bvid] = urls
        qualityByBvid[bvid] = qualityId
        if (resetRetry) retryIndexByBvid[bvid] = 0
        if (currentBvid == bvid) failCount = 0
    }

    /** 首次解析时把"当前正在播的地址"并入备选列表，并保持它在最前面。 */
    fun applyResolvedWithPrimary(
        bvid: String,
        primaryUrl: String?,
        urls: List<String>,
        qualityId: Int
    ) {
        val merged = if (primaryUrl != null && !urls.contains(primaryUrl)) {
            listOf(primaryUrl) + urls
        } else urls
        applyResolved(bvid, merged, qualityId, resetRetry = true)
    }

    fun hasUrls(bvid: String): Boolean = urlsByBvid.containsKey(bvid)

    fun containsUrl(bvid: String, url: String): Boolean =
        urlsByBvid[bvid]?.contains(url) == true

    fun qualityOf(bvid: String): Int? = qualityByBvid[bvid]

    /** 取下一个待尝试的地址；越界返回 null。**只能从主线程调用。** */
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
     * 在 io 线程取地址，回主线程落地，**落地前校验代际号**。
     *
     * 这是本项目所有异步解析的唯一入口。任何新增的"去网络拿地址"的地方都应该走它，
     * 而不是自己 `AppExecutors.io.execute { ... mainHandler.post { ... } }`——
     * 那正是重构前到处漏代际校验的原因。
     *
     * @param gen 发起时的 [PlaybackSession.generation]
     * @param isCurrent 代际校验器，通常直接传 `session::isCurrent`
     * @param fetch 在 io 线程执行的取地址动作
     * @param onResult 主线程回调；**只在代际仍然有效时**才会被调用，参数不会为空列表
     *   （空列表视为解析失败，走 [onEmpty]）
     * @param onEmpty 主线程回调：解析结果为空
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
