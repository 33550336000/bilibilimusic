package com.tilixibiesi.service.playback

import com.tilixibiesi.network.HttpRequestDefaults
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
 * 全部在主线程调用；异步解析由 [BiliUrlResolver.resolve] 做代际校验。
 * 所有失败路径统一收敛到 [onFailure]，清零点只有 [PlaybackSession.onTrackPrepared]
 * 与 [PlaybackSession.resetForNextTrack]（终止性契约见 [onFailure]）。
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
     * 与宿主的交界：本类只负责寻址与失败推进，操作播放器与队列的动作交回宿主。
     * [isAlive] 与 [isCallbackValid] 是异步回调的两道独立闸，见 [isCallbackValid]。
     */
    interface Source {
        /** 用这条地址起播；false 表示准备阶段失败且已内部处理。 */
        fun prepare(path: String, headers: Map<String, String>): Boolean

        /** 记录放弃本首；换下一首由宿主完成。 */
        fun giveUp(bvid: String?)

        /** 当前是否还有用户发起的播放意图；没有就不自动挑歌。 */
        fun userWantsPlayback(): Boolean

        /**
         * 宿主是否仍存活（服务未销毁）。
         *
         * 代际号只识别"解析途中换歌"，识别不了 `stopPlay() → stopSelf() → onDestroy`
         * 这条不递增代际号的路径；迟到的回调会借 [PlaybackSession.isCurrent] 通过并重建播放器。
         * 因此所有异步回调落地时必须同时校验本方法，与 `MediaPlayerHolder.destroyed` 构成两道独立闸。
         */
        fun isAlive(): Boolean
    }

    /**
     * 异步回调落地前的统一门：宿主存活 **且** 代际号仍是当前代。
     * 本类所有 `mainHandler.post` 回调都必须走这里，不得手写单项校验。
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
        if (com.tilixibiesi.bili.BiliApiHelper.needsBiliHeaders(path)) {
            mapOf(
                "Referer" to HttpRequestDefaults.BILI_REFERER,
                "User-Agent" to HttpRequestDefaults.DESKTOP_CHROME_UA
            )
        } else {
            emptyMap()
        }

    /**
     * 三级优先寻址：本地下载 → [CacheManager.findAudioFile] 索引查缓存 → 网络地址。
     * B 站地址需异步解析签名；缓存探测是纯内存查表，不异步化。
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

            // 只信任本次进程解析过的地址；落盘的 musicUrl 带签名与时效，过期会先失败一次。



            val probe = bean.musicUrl.takeIf {
                it.isNotEmpty() && urls.containsUrl(biliKey, it)
            }
            if (probe != null) {
                playUrl(biliKey, probe, bean)
                if (!urls.hasUrls(biliKey)) resolveBackup(bean, biliKey)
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
     * 首次解析：拿到地址立即起播，不等探针，避免增加出声延迟；
     * 探针在起播后并行运行（[probeInBackground]），结果只用于失败重试时优先选已验证地址。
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
     * 后台探针：验证可用地址并交给 [BiliUrlResolver.prioritizeVerified] 在游标之后提前。
     * 只在 io 执行、不碰会话状态；落地前经 [isCallbackValid] 校验。
     */
    private fun probeInBackground(bvid: String, list: List<String>, gen: Int) {
        if (list.size <= 1) return
        // 必须独立起线程，不能进 [AppExecutors.io]：probeAvailable 会向同一池提交任务并阻塞等待，
        // 池饱和降级为单线程时会自死锁直到总时限。



        val worker = Thread {
            val available = runCatching { BiliAudioProbe.probeAvailable(list) }.getOrDefault(emptyList())
            if (available.isEmpty()) return@Thread
            mainHandler.post {
                if (!isCallbackValid(gen)) return@post
                // 只在未试过的部分里提前已验证地址，保留游标语义（见 [BiliUrlResolver.prioritizeVerified]）。

                urls.prioritizeVerified(bvid, available)
            }
        }
        worker.name = "bili-audio-probe"
        worker.isDaemon = true
        worker.start()
    }

    /** 已在播时补充备选地址，不改变首播地址。 */
    fun resolveBackup(bean: MusicBean, bvid: String) {
        val gen = session.generation
        AppExecutors.io.execute {
            val preferred = audioQuality().id
            val list = audioUrls(bean, preferred)
            mainHandler.post {
                if (!isCallbackValid(gen)) return@post
                urls.applyResolved(bvid, list, preferred, resetRetry = true)
            }
        }
    }

    /** 后台补缓存：按当前音质重取地址后交给缓存管理器。 */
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
        // 代际号必须在发起时同步取，避免磁盘清理期间用户切歌后取到上一首的代际。

        val gen = session.generation
        /** 清缓存是磁盘活，整体异步；回调回主线程，清理结果只决定是否重新解析地址。 */


        cacheManager.removeOutdatedBiliCache(bean, quality.id) { needReResolve ->
            if (!needReResolve) return@removeOutdatedBiliCache
            if (!isCallbackValid(gen)) return@removeOutdatedBiliCache
            // 只在确实需要重解析时清 localPath，否则保留缓存路径直接返回。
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
     * **所有失败路径都必须走这里**。终止性由三个出口保证：
     * 1. [BILI_FAIL_LIMIT]：重解析失败不清零 [BiliUrlResolver.failCount]，
     *    因此这里必须用 [BiliUrlResolver.applyResolvedAfterFailure] 而非 `applyResolved`；
     * 2. [LOCAL_RETRY_LIMIT]：非 B 站源重试上限；
     * 3. [Source.giveUp] 内部的连续失败计数与"全部已试"判定，最终 `stopPlay()`。
     */
    fun onFailure(reason: String) {
        if (!source.userWantsPlayback()) {
            AppLog.d(TAG, "失败但用户未发起播放，忽略($reason)")
            return
        }
        val bvid = urls.currentBvid
        val bean = session.currentBean


        if (bvid != null && bean != null) {
            urls.advanceRetry(bvid)
            val nextUrl = urls.nextUrl(bvid)
            if (nextUrl != null) {
                AppLog.d(TAG, "换备选地址重试($reason)")
                bean.musicUrl = nextUrl
                if (!source.prepare(nextUrl, headers(nextUrl))) onFailure("备选地址失败")
                return
            }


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
                        // 失败后重解析必须用 applyResolvedAfterFailure，保住 failCount 以守住 [BILI_FAIL_LIMIT]。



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


        if (session.errorCount < LOCAL_RETRY_LIMIT && bean != null) {
            session.noteError()
            AppLog.d(TAG, "重试当前曲目($reason) 第 ${session.errorCount} 次")
            retry(bean)
            return
        }
        source.giveUp(null)
    }

    /**
     * 重试同一首曲目：递增代际号并重新寻址，不走 `resetForNextTrack`，
     * 避免清掉 `errorCount` 导致无限重试；状态落成由 [PlaybackSession.resetForNewTrack] 负责。
     */
    private fun retry(bean: MusicBean) {
        val gen = session.nextGeneration()


        session.resetForNewTrack(bean, bean.musicName)
        resolveAndPlay(bean, gen, autoCache = false)
    }
}
