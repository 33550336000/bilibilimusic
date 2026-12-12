package com.tilixibiesi.service.playback

import com.tilixibiesi.bili.BiliAudioProbe
import com.tilixibiesi.bili.BiliAudioQuality
import com.tilixibiesi.bili.BiliSearchHelper
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.CacheManager

import android.content.Context
import android.os.Handler

/**
 * 起播链路：本地/缓存/网络三级寻址 + 失败重试 + 熔断。
 *
 * ### 为什么这段必须单独拿出来
 * 这是全项目最绕的一段逻辑，重构前散在 `playResolved` / `playResolvedUrl` /
 * `resolveAndPlay` / `resolveBackupUrls` / `onError` / `giveUpOnCurrentBili` 六处，
 * 共同维护同一个 `errorCount`，而其中三条路径都会把它清零——这正是"单曲无限重试"
 * 这个 bug 反复复发的根本原因：**没有任何一个地方能一眼看到全部清零点**。
 *
 * 现在所有失败路径都收敛到 [onFailure] 一个方法，清零点只有两处且都在
 * [PlaybackSession] 里（`onTrackPrepared` / `resetForNextTrack`），可以被静态审查。
 *
 * ### 线程约定
 * 全部在主线程调用。异步解析由 [BiliUrlResolver.resolve] 负责代际校验。
 */
class PlaybackResolver(
    private val context: Context,
    private val mainHandler: Handler,
    private val session: PlaybackSession,
    private val urls: BiliUrlResolver,
    private val cacheManager: CacheManager,
    private val source: Source
) {

    /**
     * 与宿主的交界。
     *
     * 解析器只负责"算出该播哪条地址、失败后该怎么办"，真正操作播放器与队列的
     * 动作交回宿主——因为它需要 `MediaPlayerHolder` 和 `PlayQueue`，而那两个
     * 同样依赖服务生命周期，硬塞进来会变成互相引用。
     */
    interface Source {
        /** 用这条地址起播。返回 false 表示准备阶段就失败了（已内部处理）。 */
        fun prepare(path: String, headers: Map<String, String>): Boolean

        /** 记录一次"放弃了这一首"。换下一首由宿主内部完成。 */
        fun giveUp(bvid: String?)

        /** 当前是否还有用户发起的播放意图；没有就不该自动挑歌。 */
        fun userWantsPlayback(): Boolean

        /** 重试同一首时被调用：宿主负责同步展示状态与队列副作用。 */
        fun onTrackRestarting()

        /**
         * 宿主是否仍然存活（服务未销毁）。
         *
         * ### 为什么除了代际号还要这一道
         * 代际号只能识别"解析途中换了一首歌"，识别不了"服务已经销毁"。而
         * `stopPlay() → stopSelf() → onDestroy` 这条路径上**没有任何代码递增代际号**，
         * 于是 onDestroy 之后迟到的解析结果会顺利通过 `isCurrent` 校验，一路走到
         * `MediaPlayerHolder.prepare()` 并重建播放器——用户已经停掉的歌重新响起来，
         * 且此时通知栏、媒体会话、UI 全部已释放，**没有任何入口能停下来**。
         *
         * 所以所有异步回调落地时都必须**同时**校验这条。它与
         * `MediaPlayerHolder.destroyed` 是两道独立的闸：这里拦住绝大多数路径，
         * 万一以后新增了绕过 resolver 的异步起播，holder 那一道仍然兜得住。
         */
        fun isAlive(): Boolean
    }

    /**
     * 异步回调落地前的统一门。
     *
     * 必须**同时**满足两个条件才允许继续：代际号仍然是当前代，**且**宿主还活着。
     * 集中成一个方法而不是每处手写两行判断，是为了让"新增异步回调忘了校验"这件事
     * 在评审时一眼能看出来——本类的所有 `mainHandler.post` 里出现的都是它。
     */
    private fun isCallbackValid(gen: Int): Boolean = source.isAlive() && session.isCurrent(gen)

    private companion object {
        const val TAG = "PlaybackResolver"

        /** 同一首曲目最多试几次地址（含重解析）就放弃。 */
        const val BILI_FAIL_LIMIT = 2

        /** 非 B 站源最多重试几次。 */
        const val LOCAL_RETRY_LIMIT = 2
    }

    private fun audioQuality(): BiliAudioQuality =
        BiliAudioQuality.fromSetting(SpUtils.getBiliAudioQuality(context))

    private fun cookie(): String = SpUtils.getBiliCookie(context)

    private fun audioUrls(bean: MusicBean?, preferredId: Int): List<String> {
        if (bean == null || !bean.isBilibili) return emptyList()
        val bvid = bean.bvid?.takeIf { it.isNotEmpty() } ?: return emptyList()
        return BiliSearchHelper.getAudioUrlsByQuality(bvid, cookie(), preferredId)
    }

    fun headers(path: String): Map<String, String> =
        if (path.startsWith("http") && com.tilixibiesi.bili.BiliApiHelper.needsBiliHeaders(path)) {
            mapOf(
                "Referer" to "https://www.bilibili.com/",
                "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            )
        } else {
            emptyMap()
        }

    /**
     * 解析出一首曲目可用的播放地址并起播。
     *
     * 三级优先：本地下载 → 缓存 → 网络地址（B 站需异步换签名地址）。
     * 缓存探测是纯内存查表（[CacheManager.findAudioFile] 走索引），不需要异步化。
     */
    fun resolveAndPlay(bean: MusicBean, gen: Int, autoCache: Boolean) {
        val localPath = bean.localPath
        if (localPath != null && java.io.File(localPath).exists()) {
            bean.isDownloaded = true
            if (autoCache) autoCache(bean, localPath, gen)
            playLocal(localPath, bean)
            return
        }

        val cachedPath = cacheManager.getCachedFilePath(bean)
        if (cachedPath != null) {
            if (autoCache) autoCache(bean, cachedPath, gen)
            playLocal(cachedPath, bean)
            return
        }

        val biliKey = bean.biliKey
        if (bean.isBilibili && !biliKey.isNullOrEmpty()) {
            session.currentBean = bean
            urls.bind(biliKey)

            // B 站音频地址带签名与时效，落盘后很快就会失效。歌单详情页的条目是从
            // Playlist.txt 读出来的，里面的 musicUrl 往往是几天前存的；直接拿它播会
            // 先失败一次，再靠 onError 重试才拿到新地址——这段时间进度条只能停在 0 秒。
            // 所以这里只信任"本次进程里解析过"的地址。
            val probe = bean.musicUrl.takeIf {
                it.isNotEmpty() && urls.containsUrl(biliKey, it)
            }
            if (probe != null) {
                playUrl(biliKey, probe, bean)
                if (!urls.hasUrls(biliKey)) resolveBackup(bean, biliKey, firstUrl = null)
                return
            }
            bean.musicUrl = ""
            resolveBiliAndPlay(bean, biliKey, gen)
            return
        }

        if (bean.musicUrl.isNotEmpty()) {
            session.currentBean = bean
            if (!source.prepare(bean.musicUrl, headers(bean.musicUrl))) onFailure("直链 prepare 失败")
            return
        }
        onFailure("没有可用地址")
    }

    private fun playLocal(path: String, bean: MusicBean) {
        session.currentBean = bean
        if (!source.prepare(path, emptyMap())) onFailure("本地文件 prepare 失败")
    }

    private fun playUrl(bvid: String, path: String, bean: MusicBean) {
        if (SpUtils.isAutoCacheEnabled(context)) autoCache(bean, path, session.generation)
        session.currentBean = bean
        if (!source.prepare(path, headers(path))) onFailure("网络地址 prepare 失败")
    }

    /**
     * 首次解析：拿到地址就起播，解析为空就记一次失败。
     *
     * ### 这里刻意**不**等探针（关键设计）
     * 起播仍然直接使用 `list.first()`，和没有探针时完全一样——用户在这一刻就开始等出声，
     * 不会因为探针多付任何延迟。
     *
     * 探针在**起播之后**并行跑（[probeInBackground]），结果只用于"失败后重试时优先试
     * 已验证可用的地址"。所以：
     * - 正常歌曲：探针结果根本用不上，行为与改动前字节级一致；
     * - 问题歌曲：第一条撞失败时，重试取到的是探针确认过能用的，不再一条条撞。
     */
    private fun resolveBiliAndPlay(bean: MusicBean, bvid: String, gen: Int) {
        val preferred = audioQuality().id
        urls.resolve(
            gen = gen,
            isCurrent = ::isCallbackValid,
            fetch = { audioUrls(bean, preferred) },
            onResult = { list ->
                val first = list.first()
                bean.musicUrl = first
                urls.applyResolved(bvid, list, preferred, resetRetry = true)
                playUrl(bvid, first, bean)
                probeInBackground(bvid, list, gen)
            },
            onEmpty = { onFailure("音频地址解析为空") }
        )
    }

    /**
     * 后台并行探针：确认真实可用的地址，交给 [BiliUrlResolver.prioritizeVerified] 提前。
     *
     * 只在 io 线程跑、只有网络 IO，不碰任何会话状态；落地前用代际号 + 存活校验，
     * 与其它异步回调遵守同一套约定。
     */
    private fun probeInBackground(bvid: String, list: List<String>, gen: Int) {
        if (list.size <= 1) return
        // **必须另起一个线程**，不能交给 [AppExecutors.io]：
        // probeAvailable 内部会向同一个共享池再提交探针任务并阻塞等待它们。
        // 一旦父任务与子任务都被共享池的兜底单线程池接管（池饱和时的降级路径），
        // 父任务就会等一批永远排不到的自己提交的任务，直到总时限才解开——
        // 白白占住线程还拖慢其它任务。探针本身有总时限、线程是一次性的，独立线程最干净。
        val worker = Thread {
            val available = runCatching { BiliAudioProbe.probeAvailable(list) }.getOrDefault(emptyList())
            if (available.isEmpty()) return@Thread
            mainHandler.post {
                if (!isCallbackValid(gen)) return@post
                // 游标语义不变：只在"还没试过的部分"里把已验证的提前，
                // 见该方法关于"为什么必须保留游标"的注释。
                urls.prioritizeVerified(bvid, available)
            }
        }
        worker.name = "bili-audio-probe"
        worker.isDaemon = true
        worker.start()
    }

    /** 已经在播的情况下补充备选地址（不改变首播地址）。 */
    fun resolveBackup(bean: MusicBean, bvid: String, firstUrl: String?) {
        val gen = session.generation
        AppExecutors.io.execute {
            val preferred = audioQuality().id
            val list = audioUrls(bean, preferred)
            mainHandler.post {
                if (!isCallbackValid(gen)) return@post
                urls.applyResolvedWithPrimary(bvid, firstUrl, list, preferred)
            }
        }
    }

    /** 后台补缓存：按当前音质重取一次地址再交给缓存管理器。 */
    fun autoCache(bean: MusicBean, playingPath: String, gen: Int) {
        val bvid = bean.biliKey
        if (!bean.isBilibili || bvid == null) {
            cacheManager.startBackgroundCache(bean, context, playingPath)
            return
        }
        val qualityId = audioQuality().id
        if (urls.qualityOf(bvid) == qualityId) {
            cacheManager.startBackgroundCache(bean, context, playingPath)
            return
        }
        AppExecutors.io.execute {
            val list = audioUrls(bean, qualityId)
            mainHandler.post {
                if (!isCallbackValid(gen)) return@post
                urls.applyResolved(bvid, list, qualityId, resetRetry = false)
                val qualityUrl = list.firstOrNull() ?: playingPath
                cacheManager.startBackgroundCache(bean, context, qualityUrl)
            }
        }
    }

    /** 换音质重播当前曲目。 */
    fun reloadWithNewQuality(bean: MusicBean, resumePosition: Int, wasPlaying: Boolean) {
        val bvid = bean.biliKey ?: return
        val quality = audioQuality()
        // 代际号在发起时同步取，不能等磁盘任务回来再取：否则清理期间用户切了歌，
        // 这里会把"上一首"的代际当成当前代。
        val gen = session.generation
        // 清缓存是磁盘活（读 quality_index.json + delete + 重写索引），而本方法是
        // "切音质"这一下在主线程被调用的。清理结果只用来决定要不要重新解析地址，
        // 不要求强一致，所以整体异步；回调在主线程，后续动作沿用原来的顺序。
        cacheManager.removeOutdatedBiliCache(bean, quality.id) { needReResolve ->
            if (!needReResolve) return@removeOutdatedBiliCache
            if (!isCallbackValid(gen)) return@removeOutdatedBiliCache
            // 只在真正需要重解析时才清本地路径：否则保留缓存的 localPath 直接返回。
            bean.localPath = null
            AppExecutors.io.execute {
                val list = audioUrls(bean, quality.id)
                mainHandler.post {
                    if (!isCallbackValid(gen)) return@post
                    val first = list.firstOrNull() ?: return@post
                    urls.applyResolved(bvid, list, quality.id, resetRetry = true)
                    bean.musicUrl = first
                    if (SpUtils.isAutoCacheEnabled(context)) {
                        cacheManager.startBackgroundCache(bean, context, first)
                    }
                    session.pendingResumePosition = resumePosition
                    session.pendingResumePlaying = wasPlaying
                    session.currentBean = bean
                    source.prepare(first, headers(first))
                }
            }
        }
    }

    /** 缓存音质与当前设置不一致时，后台补一份。 */
    fun refreshCacheQuality(bean: MusicBean) {
        if (!bean.isBilibili) return
        if (!SpUtils.isAutoCacheEnabled(context)) return
        val quality = audioQuality()
        if (!cacheManager.biliCacheQualityMismatch(bean, quality.id)) return
        val bvid = bean.biliKey ?: return
        val gen = session.generation
        AppExecutors.io.execute {
            val list = audioUrls(bean, quality.id)
            mainHandler.post {
                if (!isCallbackValid(gen)) return@post
                urls.applyResolved(bvid, list, quality.id, resetRetry = false)
                val url = list.firstOrNull() ?: return@post
                cacheManager.startBackgroundCache(bean, context, url)
            }
        }
    }

    /**
     * 失败后的统一推进：备选地址 → 重解析 → 放弃本首 → 熔断停播。
     *
     * **所有失败路径都必须走这里**。重构前 `onError` 与 `prepare` 的 catch 各有一份
     * 重试逻辑，各自清零计数，于是"单曲无限重试"永远修不干净。
     *
     * 终止性由三个出口保证：
     * 1. [BILI_FAIL_LIMIT]：同一 bvid 重解析到上限就放弃。这条能成立的前提是
     *    失败后重解析**不清零** [BiliUrlResolver.failCount]，因此这里必须用
     *    [BiliUrlResolver.applyResolvedAfterFailure] 而不是 `applyResolved`；
     *    用后者会让门槛永远达不到，单首曲目可以无限重试并持续打 B 站接口。
     * 2. [LOCAL_RETRY_LIMIT]：非 B 站源重试到上限就放弃；
     * 3. [Source.giveUp] 内部的连续失败计数与"全部已试"判定，最终 `stopPlay()`。
     */
    fun onFailure(reason: String) {
        if (!source.userWantsPlayback()) {
            AppLog.d(TAG, "失败但用户未发起播放，忽略($reason)")
            return
        }
        val bvid = urls.currentBvid
        val bean = session.currentBean

        // 1) 同一 bvid 还有备选地址
        if (bvid != null && bean != null) {
            urls.advanceRetry(bvid)
            val nextUrl = urls.nextUrl(bvid)
            if (nextUrl != null) {
                AppLog.d(TAG, "换备选地址重试($reason)")
                bean.musicUrl = nextUrl
                if (!source.prepare(nextUrl, headers(nextUrl))) onFailure("备选地址失败")
                return
            }

            // 2) 备选耗尽，还没到本首的熔断阈值：重解析一次
            if (!urls.noteFailure(BILI_FAIL_LIMIT)) {
                AppLog.d(TAG, "备选耗尽，重新解析($reason)")
                val preferred = audioQuality().id
                urls.resolve(
                    gen = session.generation,
                    isCurrent = ::isCallbackValid,
                    fetch = { audioUrls(bean, preferred) },
                    onResult = { list ->
                        val fresh = list.first()
                        bean.musicUrl = fresh
                        // 必须用 applyResolvedAfterFailure：这条路是"失败后重解析"，
                        // 用 applyResolved 会把刚累加的 failCount 清零、把重试下标归零，
                        // 于是 noteFailure 的门槛永远达不到 —— 单首无限重试，
                        // 每轮还打一次 B 站接口。见该方法的 KDoc。
                        urls.applyResolvedAfterFailure(bvid, list, preferred)
                        if (!source.prepare(fresh, headers(fresh))) onFailure("重解析地址失败")
                    },
                    onEmpty = { source.giveUp(bvid) }
                )
                return
            }
            source.giveUp(bvid)
            return
        }

        // 3) 非 B 站源：同一首最多重试 LOCAL_RETRY_LIMIT 次
        if (session.errorCount < LOCAL_RETRY_LIMIT && bean != null) {
            session.noteError()
            AppLog.d(TAG, "重试当前曲目($reason) 第 ${session.errorCount} 次")
            retry(bean)
            return
        }
        source.giveUp(null)
    }

    /**
     * 重试同一首曲目。
     *
     * **不经过 `resetForNextTrack`**：那条路径会清 `errorCount`，清了就等于把
     * 无限重试装回去。这里只递增代际号并重新寻址。
     */
    private fun retry(bean: MusicBean) {
        val gen = session.nextGeneration()
        session.resetForNewTrack(bean, bean.musicName)
        // 状态落地（含把 isPlaying 同步到 UI 读的静态字段）由宿主统一负责：
        // 解析器不持有那份静态状态，自己改 session 会漏掉同步。
        source.onTrackRestarting()
        resolveAndPlay(bean, gen, autoCache = false)
    }
}
