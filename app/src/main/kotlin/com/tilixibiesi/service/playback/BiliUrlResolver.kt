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

    /**
     * 解析结果落地，**并清零失败计数**。只能从主线程调用。
     *
     * 只用于"这一首重新开始"的场合（首次解析、换音质重播、进入新一轮失败链）。
     * 失败之后的重解析**必须**用 [applyResolvedAfterFailure]，否则见该方法注释。
     */
    fun applyResolved(bvid: String, urls: List<String>, qualityId: Int, resetRetry: Boolean) {
        if (urls.isEmpty()) return
        urlsByBvid[bvid] = urls
        qualityByBvid[bvid] = qualityId
        if (resetRetry) retryIndexByBvid[bvid] = 0
        if (currentBvid == bvid) failCount = 0
    }

    /**
     * **失败之后**重解析拿到的结果落地：换掉地址列表，但**保留失败计数与重试下标**。
     *
     * ### 为什么必须与 [applyResolved] 分开（这条是历史 bug 的根因）
     * 旧实现让失败路径也走 [applyResolved]，而它在 `currentBvid == bvid` 时无条件
     * `failCount = 0`，再用 `resetRetry = true` 把 `retryIndexByBvid` 重置回 0。于是：
     *
     * ```
     * 备选第 1 个 → prepare 失败 → 熔断计数 +1（=1）
     *   → 重解析成功 → 计数清零、下标归零
     *   → 又拿回备选第 1 个（还是同一个 URL）→ prepare 失败 → …
     * ```
     *
     * `failCount >= BILI_FAIL_LIMIT` 永远不成立，单首曲目可以**无限重试**，每轮还打
     * 一次 B 站接口；多曲队列下每一首都能独立进入这个自循环，`STREAK_LIMIT` 也攒不满。
     * 表现为 UI 一直显示"播放中"却不出声，同时把 B 站风控放大——与限流退避的初衷相反。
     *
     * 典型触发条件：`playurl` 正常返回地址（签名/鉴权都对），但地址本身在 CDN 侧
     * 不可用，于是每次 `prepare` 都失败而每次重解析都能"成功"拿到地址。
     *
     * 现在这里只更新地址表与音质，**不动 failCount**，并把 `retryIndex` 置为 **1**
     * 而不是 0：调用方拿到 callback 后立刻用 `list.first()` 去做 `prepare`，
     * 所以下标 0 等同于"已被消费"，后续备选应当从第 2 项开始试。
     *
     * 置 0 会让重解析后立刻又拿回 `list.first()`（可能就是刚才失败的那个地址）；
     * 完全不置则会让残留的大下标越界、导致新列表的备选地址一个都试不到。
     * 两种情况都不影响终止性（`failCount` 会继续累加），但都会白白浪费一批备选地址。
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

    /**
     * 用"探针验证过的地址优先"重排候选列表，**不动 [retryIndexByBvid] 与 [failCount]**。
     *
     * ### 为什么必须保留游标
     * 后台探针是**并行**跑在已起播之后的（见 [PlaybackResolver]），结果回来时用户可能
     * 已经在听歌了，也可能已经失败过一次、游标推进到了第 2 条。此时如果把游标重置为 0，
     * 下一次重试就会回到刚失败的那一条——现象是"同一条地址反复撞"，比不重排更糟。
     *
     * 所以这里只调整"列表顺序"，游标语义不变：它仍然表示"前 N 条已经试过了"。
     * 实现上把已验证可用的地址搬到**游标之后**的位置，这样下一次 [nextUrl] 取到的
     * 就是"还没试过、且验证过能用"的那条。
     *
     * @param verified 探针确认为音频的地址集合（按原顺序）
     */
    fun prioritizeVerified(bvid: String, verified: List<String>) {
        val existing = urlsByBvid[bvid] ?: return
        if (verified.isEmpty()) return
        val cursor = (retryIndexByBvid[bvid] ?: 0).coerceIn(0, existing.size)
        // 已经试过的前缀原样保留：它们代表"历史事实"，不能因为重排而被再次重试。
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
