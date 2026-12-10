package com.tilixibiesi.bili

import com.tilixibiesi.R
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.CacheManager

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.widget.ImageView

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object BiliCoverLoader {

    private const val TAG = "BiliCoverLoader"

    private const val MAX_DECODE_DIMENSION = 1280

    const val THUMBNAIL_WIDTH = 320

    private val CACHE_BUDGET_KB: Int = run {
        val maxKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()
        (maxKb / 8).coerceIn(16 * 1024, 64 * 1024)
    }

    private val cache = object : LruCache<String, Bitmap>(CACHE_BUDGET_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount / 1024
    }

    private const val MAX_FAILED = 256

    /**
     * 失败记录的有效期。
     *
     * 以前这里是 `LinkedHashMap<String, Boolean>`，只记"失败过"、**永不过期**：
     * 一次瞬时失败（风控期间的间歇 403、弱网、磁盘 IO 抖动）就把该 URL 永久钉死，
     * 此后无论网络恢复与否都不再重试。已下载音乐的封面就是这样"再也出不来"的。
     *
     * 现在记时间戳，超过该时限自动失效、允许重试。
     */
    private const val FAILED_TTL_MS = 5 * 60 * 1000L

    /**
     * 单次 [loadForBean] 整体失败（本地没有封面文件、网络也没拿到）后的重试冷却。
     *
     * 为什么需要它：加载失败时 [applyCover] 会把 tag 置空，让调用方（如
     * `PlaybackBar.syncCover` 的 `if (ivCover.tag == bean) return`）下一次同步能重新发起
     * 请求——这是"失败后能自愈"的前提。但播放条的封面同步由播放进度广播驱动，
     * **大约每秒一次**：没有冷却的话，一次持续失败就变成每秒一次磁盘解码 / 一次网络请求；
     * 走得通 `bvid → 详情接口` 兜底的分支更糟，它会在风控期间每秒打一次接口，反过来放大风控。
     *
     * 冷却只在"整次加载失败"后生效；命中本地封面文件这条路径永远不会触发它。
     */
    private const val RETRY_COOLDOWN_MS = 5000L

    private const val MAX_RETRY_GATE = 256

    private val failed = TtlStamps(MAX_FAILED)

    /** 整次加载失败后的重试冷却表，键见 [retryKeyOf]。 */
    private val retryGate = TtlStamps(MAX_RETRY_GATE)

    /**
     * 带过期时间的记录表：`key -> 写入时刻`，容量超限时按访问顺序淘汰最旧的一条。
     *
     * 两处"失败状态"（[failed] 与 [retryGate]）共用它，是为了让"查 + 过期 + 容量上限 + 加锁"
     * 只有一份实现——这类表只要有一处漏了加锁或漏了清理，就是"偶尔才复现"的竞态。
     *
     * 线程安全：所有读写都在 `synchronized(this)` 内。底层是 accessOrder 的
     * LinkedHashMap，`get` 本身会改内部链表，并发访问必须串行化。
     */
    private class TtlStamps(private val maxEntries: Int) :
        LinkedHashMap<String, Long>(16, 0.75f, true) {

        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > maxEntries

        /** [ttlMs] 内登记过则返回 true；已过期则顺手清掉，让调用方真正去重试。 */
        fun isBlocked(key: String, ttlMs: Long): Boolean = synchronized(this) {
            val at = this[key] ?: return@synchronized false
            if (System.currentTimeMillis() - at < ttlMs) return@synchronized true
            remove(key)
            false
        }

        fun mark(key: String) {
            synchronized(this) { put(key, System.currentTimeMillis()) }
        }

        fun unmark(key: String) {
            synchronized(this) { remove(key) }
        }
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun load(imageView: ImageView, coverUrl: String, reqWidth: Int = 0) {
        if (coverUrl.isEmpty()) {
            imageView.tag = null
            imageView.setImageDrawable(null)
            return
        }
        val url = variantUrl(coverUrl, reqWidth)
        val previous = imageView.tag as? String
        imageView.tag = url
        val cached = cache.get(url)
        if (cached != null) {
            imageView.setImageBitmap(cached)
            return
        }

        if (previous != url) imageView.setImageResource(R.drawable.ic_cover_placeholder)
        if (isFailed(url)) return
        AppExecutors.io.execute {
            val bitmap = runCatching { download(url, decodeLimit(reqWidth)) }
                .onFailure { AppLog.d(TAG, "封面下载失败 $url: ${it.message}") }
                .getOrNull()
            if (bitmap == null) {
                markFailed(url)
                return@execute
            }
            clearFailed(url)
            cache.put(url, bitmap)
            mainHandler.post {
                if (imageView.tag == url) imageView.setImageBitmap(bitmap)
            }
        }
    }

    fun fetch(coverUrl: String, reqWidth: Int = 0, onDone: (Bitmap?) -> Unit) {
        if (coverUrl.isEmpty()) {
            mainHandler.post { onDone(null) }
            return
        }
        val url = variantUrl(coverUrl, reqWidth)
        val cached = cache.get(url)
        if (cached != null) {
            mainHandler.post { onDone(cached) }
            return
        }
        if (isFailed(url)) {
            mainHandler.post { onDone(null) }
            return
        }
        AppExecutors.io.execute {
            val bitmap = runCatching { download(url, decodeLimit(reqWidth)) }.getOrNull()
            if (bitmap != null) {
                clearFailed(url)
                cache.put(url, bitmap)
            } else {
                markFailed(url)
            }
            mainHandler.post { onDone(bitmap) }
        }
    }

    fun loadForBean(
        imageView: ImageView,
        bean: MusicBean?,
        reqWidth: Int = 0,
        onBitmap: ((Bitmap?) -> Unit)? = null
    ) {
        val previous = imageView.tag as? MusicBean
        imageView.tag = bean
        if (bean == null) {
            if (previous != null) imageView.setImageResource(R.drawable.ic_cover_placeholder)
            onBitmap?.invoke(null)
            return
        }

        val maxDimension = decodeLimit(reqWidth)

        // ---- 第一优先级：该请求宽度下已经解码好的网络图 ----
        //
        // 注意这里**不是**修复点所在：改前也是在最前面查这一份，命中就 return。
        // 它的 key 是带 `@320w.webp` 的网络变体 URL，所以播放页（reqWidth=0）与播放栏
        // （reqWidth=320）天然是两个互不相干的 key——这就是"同一首歌一个地方有图、
        // 另一个地方没图"直接可见的原因，但它只是表象，不是根因（见下）。
        val remoteKey = bean.coverUrl?.takeIf { it.isNotEmpty() }
            ?.let { variantUrl(it, reqWidth) }
        val remoteCached = remoteKey?.let { cache.get(it) }
        if (remoteCached != null) {
            imageView.setImageBitmap(remoteCached)
            onBitmap?.invoke(remoteCached)
            return
        }

        // 换歌时先铺占位图，避免上一首的封面残留在这一首上。
        if (previous != bean) imageView.setImageResource(R.drawable.ic_cover_placeholder)

        // ---- 第二优先级：整次加载失败后的冷却门 ----
        //
        // 没有这道门的话，"失败时清 tag"（见 [applyCover]）会让调用方每次同步都重新
        // 发起一次加载，而播放条的封面同步是跟着**每秒一次**的播放进度广播走的——
        // 一次持续失败就退化成每秒一次磁盘解码，走 bvid 兜底的分支更会在风控期间
        // 每秒打一次接口，反过来放大风控。
        //
        // 被拦下时必须把 tag 还原成 null：否则调用方的 `tag == bean` 短路会让之后的
        // 每一次同步都在调用方那一层被挡掉，冷却结束后也没有人会再来问一次。
        if (isRetryBlocked(bean)) {
            imageView.tag = null
            return
        }

        AppExecutors.io.execute {
            // ---- 第三优先级：本地封面文件 ----
            //
            // 本地文件排在网络**之前**，并且在本地命中时完全不看 [failed]、不发请求。
            // 这是本次修复的核心，改前有两个独立的漏洞：
            //
            // 1) 本地文件本身查得没问题（一直在这里），但它前面那道"网络内存缓存命中就
            //    return"会让已下载封面根本没有机会被读到——只要这一路曾经成功过一次
            //    网络图，之后即便本地文件在，也永远走不到这里；
            // 2) 本地没有文件时落到 [fetch]，而 `fetch()` 开头 `isFailed(url)` 命中会
            //    直接回调 null。已下载音乐明明磁盘上有封面，却因为网络那次失败被永久
            //    记进 failed，整条链路就再也不出图。
            //
            // 磁盘上的封面缓存与"这首歌有没有下载音频"无关：歌单里的 B 站条目通常
            // 没有本地音频文件，但封面早就被下载过。以前这里用 isPlayingLocalCache
            // 把本地封面也一起跳过了，于是同一首歌在主页秒出、在歌单页要等两次网络往返。
            val local = loadLocalCoverForBean(bean, maxDimension)
            if (local != null) {
                clearRetryFailed(bean)
                mainHandler.post { applyCover(imageView, bean, local, onBitmap) }
                return@execute
            }
            val direct = bean.coverUrl?.takeIf { it.isNotEmpty() }
            val bvid = bean.bvid?.takeIf { it.isNotEmpty() }
            when {
                direct != null -> fetch(direct, reqWidth) { bmp ->
                    finishLoad(imageView, bean, bmp, onBitmap)
                }
                bvid == null -> mainHandler.post {
                    markRetryFailed(bean)
                    applyCover(imageView, bean, null, onBitmap)
                }
                else -> BiliVideoMetaHelper.fetch(bvid) { meta ->
                    val url = meta?.coverUrl
                    if (url.isNullOrEmpty()) {
                        markRetryFailed(bean)
                        applyCover(imageView, bean, null, onBitmap)
                    } else {
                        bean.coverUrl = url
                        fetch(url, reqWidth) { bmp -> finishLoad(imageView, bean, bmp, onBitmap) }
                    }
                }
            }
        }
    }

    /** 一次完整加载（本地 → 网络）收尾：记冷却 / 清冷却，然后把结果贴到控件上。 */
    private fun finishLoad(
        imageView: ImageView,
        bean: MusicBean,
        bitmap: Bitmap?,
        onBitmap: ((Bitmap?) -> Unit)?
    ) {
        if (bitmap != null) clearRetryFailed(bean) else markRetryFailed(bean)
        applyCover(imageView, bean, bitmap, onBitmap)
    }

    /**
     * 按 [CacheManager.baseNameOf] 查本地封面。
     *
     * 不用展示名做候选：封面落盘时用的是 `baseNameOf(bean)`（原始名的去扩展名形式），
     * 而展示名是**用户改名后的名字**，两者不一定相同。多试一个候选会把"A 歌的展示名
     * 恰好等于 B 歌的原始名"这种情况变成显示错图，收益不抵风险。
     * 只要 bean 的 `musicName` 还是原始名（列表现存的所有构造路径都是），一次查找就够。
     */
    private fun loadLocalCoverForBean(bean: MusicBean, maxDimension: Int): Bitmap? =
        loadLocalFile(CacheManager.baseNameOf(bean), maxDimension)

    private fun applyCover(
        imageView: ImageView,
        bean: MusicBean,
        bitmap: Bitmap?,
        onBitmap: ((Bitmap?) -> Unit)?
    ) {
        if (imageView.tag !== bean) return
        if (bitmap == null) {
            imageView.setImageResource(R.drawable.ic_cover_placeholder)
            // 加载失败时把 tag 还成 null，让调用方的"同一 bean 不重复请求"短路失效。
            //
            // 为什么必须这么做：tag 同时承担两个语义——本类用它做迟到回调的竞态校验，
            // 而调用方（如 PlaybackBar.syncCover 的 `if (ivCover.tag == bean) return`）
            // 把它当成"这首歌已经同步过了"的标志。一旦某次加载失败，tag 仍是 bean，
            // 调用方就会认为"已经同步过"而永远不再请求，连网络都不问——封面就此永久空白。
            // 置空后竞态校验仍然正确（`tag !== bean` 对迟到回调依然为真），
            // 同时允许下一次 syncCover 重新发起加载。
            imageView.tag = null
        } else {
            imageView.setImageBitmap(bitmap)
        }
        onBitmap?.invoke(bitmap)
    }

    private fun isFailed(url: String): Boolean = failed.isBlocked(url, FAILED_TTL_MS)

    private fun markFailed(url: String) {
        failed.mark(url)
    }

    /** 下载成功后必须清掉失败记录，否则 TTL 内仍会被 [isFailed] 挡住。 */
    private fun clearFailed(url: String) {
        failed.unmark(url)
    }

    /**
     * 整次加载的重试冷却：**不依赖请求宽度**。
     *
     * 播放条（reqWidth=320）与播放页（reqWidth=0）会产生两个不同的 [variantUrl]，
     * 因此 [failed] 的 key 天然分成两份。但二者加载的是"同一首歌的同一张封面"，
     * 失败原因（没网/风控/本地文件缺失）也完全相同，所以冷却必须按 bean 而不是按 URL 记，
     * 否则播放条这一路失败后，播放页那一路会立刻重来一次同样的请求。
     */
    private fun retryKeyOf(bean: MusicBean): String = CacheManager.baseNameOf(bean)

    private fun isRetryBlocked(bean: MusicBean): Boolean =
        retryGate.isBlocked(retryKeyOf(bean), RETRY_COOLDOWN_MS)

    private fun markRetryFailed(bean: MusicBean) {
        retryGate.mark(retryKeyOf(bean))
    }

    private fun clearRetryFailed(bean: MusicBean) {
        retryGate.unmark(retryKeyOf(bean))
    }

    /**
     * 还原成不带 `@480w.webp` 缩放后缀的原图地址。
     * 封面缓存统一按这个地址落盘，避免同一张图因为请求宽度不同缓存出多份。
     */
    fun highestQualityUrl(original: String): String =
        if (original.isEmpty()) "" else BiliUrls.stripScaleSuffix(BiliUrls.normalize(original))

    private fun normalize(original: String): String = highestQualityUrl(original)

    private fun variantUrl(original: String, reqWidth: Int): String {
        val full = normalize(original)
        if (reqWidth <= 0 || full.isEmpty()) return full
        return "$full@${reqWidth}w.webp"
    }

    private fun decodeLimit(reqWidth: Int): Int =
        if (reqWidth > 0) reqWidth else MAX_DECODE_DIMENSION

    fun loadLocalFile(displayName: String, maxDimension: Int = MAX_DECODE_DIMENSION): Bitmap? {
        val file = localCoverFile(displayName)
        if (!file.isFile || file.length() <= 0) return null
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.absolutePath, bounds)
            var sample = 1
            var longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sample > maxDimension) sample *= 2
            BitmapFactory.decodeFile(file.absolutePath, BitmapFactory.Options().apply {
                inSampleSize = sample
            })
        } catch (e: Exception) {
            AppLog.d(TAG, "本地封面解码失败 $displayName: ${e.message}")
            null
        } catch (e: OutOfMemoryError) {
            AppLog.d(TAG, "本地封面解码 OOM $displayName: ${e.message}")
            null
        }
    }

    fun localCoverFile(displayName: String): File =
        File(AppPaths.biliCoverDir(), localCoverName(displayName))

    /**
     * 文件名索引（去掉扩展名的名字 → 真实文件名）。
     *
     * 构建要 `listFiles()` 遍历整个封面目录，所以：
     * - 必须线程安全：[buildCoverIndex] 可能被 io 线程与主线程同时触发
     * - 不要在 UI 线程首次调用：见 [localCoverFile] 的注释
     */
    @Volatile
    private var coverIndex: Map<String, String>? = null

    fun invalidateCoverIndex() {
        coverIndex = null
    }

    fun localCoverName(displayName: String): String {
        val base = AppPaths.sanitizeName(displayName)
        val index = currentCoverIndex()
        index[base]?.let { return it }
        // 索引未命中时的兜底：磁盘上真实的扩展名由 `coverExtension(url)` 决定，
        // 可能是 png / webp / gif，直接硬拼 ".jpg" 会在"确实有封面但格式不是 jpg"时读不到。
        // 这里只在**已建好的索引**里找，不额外做 IO。
        COVER_EXTENSIONS.forEach { ext ->
            val candidate = "$base.$ext"
            if (index.containsKey(candidate)) return candidate
        }
        return "$base.jpg"
    }

    private fun currentCoverIndex(): Map<String, String> =
        coverIndex ?: synchronized(this) {
            coverIndex ?: buildCoverIndex().also { coverIndex = it }
        }

    /**
     * 文件名索引（去掉扩展名的名字 → 真实文件名，另外也收录完整文件名）。
     *
     * 写入侧（[CacheManager.downloadCoverIfNeeded]）的命名是
     * `audioFileName(baseName, coverExtension(url))` = `sanitizeName(baseName) + "." + ext`，
     * 也就是**只追加一个扩展名**。所以读取侧用 `substringBeforeLast('.')` 取主名与写入侧是
     * 一致的：歌曲名本身含点号（例如 `Mr.Children - 花`）时，主名里那个点会被完整保留，
     * 不会被截断——这点已用真机上的 22 个封面文件名核对过，无需改动写入规则。
     *
     * 仍然收录完整文件名，是因为调用方也会把"带扩展名的名字"传进来（见 [loadLocalFile]
     * 的调用方与 [localCoverName] 的兜底探测）。
     */
    private fun buildCoverIndex(): Map<String, String> {
        val dir = AppPaths.biliCoverDir()
        if (!dir.isDirectory) return emptyMap()
        val files = dir.listFiles() ?: return emptyMap()
        val map = HashMap<String, String>(files.size * 2)
        files.forEach { file ->
            if (!file.isFile) return@forEach
            map.putIfAbsent(file.name, file.name)
            map.putIfAbsent(file.name.substringBeforeLast('.'), file.name)
        }
        return map
    }

    /** 封面允许的扩展名，与写入侧 `coverExtension()` 的输出保持一致。 */
    private val COVER_EXTENSIONS = listOf("jpg", "png", "webp", "gif")

    /** 单张封面允许的最大字节数，防止异常尺寸图片把内存打满。 */
    private const val MAX_COVER_BYTES = 8 * 1024 * 1024

    private fun download(url: String, maxDimension: Int = MAX_DECODE_DIMENSION): Bitmap? {
        val conn = URL(url).openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.setRequestProperty("Referer", "https://www.bilibili.com/")
            conn.setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
            )
            // 之前不看状态码：403/404 时 inputStream 抛 IOException，被外层当成网络失败
            // 记进 failed 集合，但日志里看不出去别。这里显式判一次。
            val code = conn.responseCode
            if (code !in 200..299) {
                AppLog.d(TAG, "封面下载失败: HTTP $code")
                return null
            }
            val bytes = conn.inputStream.use { input ->
                ByteArrayOutputStream().use { out ->
                    val buf = ByteArray(16 * 1024)
                    var total = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > MAX_COVER_BYTES) {
                            AppLog.d(TAG, "封面超过 ${MAX_COVER_BYTES / 1024 / 1024}MB，放弃")
                            return null
                        }
                        out.write(buf, 0, n)
                    }
                    out.toByteArray()
                }
            }
            decodeCapped(bytes, maxDimension)
        } finally {
            bestEffort { conn.disconnect() }
        }
    }

    private fun decodeCapped(bytes: ByteArray, maxDimension: Int = MAX_DECODE_DIMENSION): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        var longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / sample > maxDimension) sample *= 2
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }
}
