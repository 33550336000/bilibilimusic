package com.tilixibiesi.bili
import com.tilixibiesi.R
import com.tilixibiesi.model.BiliVideo
import com.tilixibiesi.ui.widget.LiquidGlassLayout
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.bestEffort

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView

import java.lang.ref.WeakReference
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.RejectedExecutionHandler
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class BiliVideoGridAdapter(private val context: Context) : BaseAdapter() {

    private companion object {
        const val TAG = "BiliVideoGridAdapter"
        const val IMAGE_QUEUE_CAPACITY = 64
        const val MAX_DECODE_DIMENSION = 720
        const val RETRY_SLICE_MS = 50L

        /** pendingHolders 保留的 key 上限，超出后淘汰最久未访问且可安全丢弃的条目。 */
        const val PENDING_HOLDERS_MAX = 128

        /**
         * 兜底串行池的排队上限。
         * 主池（2 线程 + 64 队列）和兜底池同时塞满，说明系统已经严重过载，
         * 此时再排队只会把内存和延迟一起拖垮；放弃本次加载并回收在飞标记，
         * 让下一次 getView 能干净地重新发起。
         */
        const val FALLBACK_QUEUE_CAPACITY = 32
    }

    @Volatile
    private var released = false

    private val maxMemoryKb = (Runtime.getRuntime().maxMemory() / 1024).toInt()

    private val cacheSize = (maxMemoryKb / 16).coerceIn(8 * 1024, 24 * 1024)

    private val coverCache = object : LruCache<String, Bitmap>(cacheSize) {
        override fun sizeOf(key: String, bitmap: Bitmap): Int = bitmap.byteCount / 1024
    }

    private val handler = Handler(Looper.getMainLooper())
    private val internalList = mutableListOf<BiliVideo>()

    private object FooterTag

    /** 正在加载中的封面 URL。与 [pendingHolders] 共用同一把锁（[pendingHolders] 的对象锁）。 */
    private val inFlight = HashSet<String>()

    /**
     * 每个封面 URL 对应的 ImageView 弱引用列表，等加载完成后回填。
     *
     * 以前是普通 HashMap：任务被 DiscardPolicy 静默丢弃后，这些 key 永远不会被
     * [dispatchBitmap] / [finishInFlight] 移除，随列表滚动无上限增长。
     * 现在改成 accessOrder=true 的 [LinkedHashMap]（按访问顺序，最久未用的在最前），
     * 并由 [trimPendingHoldersLocked] 把 key 数硬限制在 [PENDING_HOLDERS_MAX] 以内。
     */
    private val pendingHolders = LinkedHashMap<String, MutableList<WeakReference<ImageView>>>(16, 0.75f, true)

    /**
     * 把 [pendingHolders] 的 key 数压到 [PENDING_HOLDERS_MAX] 以内。调用方必须已持有它的锁。
     *
     * 两阶段淘汰，尽量不误伤可见的 View：
     * 1. 先清掉每个 value 里的死引用（View 已被回收），再淘汰"holder 列表已空且不在飞"的键——
     *    这些键没有任何任务会再来回填，删掉是纯粹的垃圾回收，零副作用。
     * 2. 极端情况（大量任务正在飞）下仍超限时，按 LRU 继续淘汰最久未用的键。
     *    被淘汰的键对应的任务跑完后，[dispatchBitmap]/[finishInFlight] 依旧会清 inFlight；
     *    而位图已落 [coverCache]，下次绑定直接命中缓存，所以不会造成封面永久不加载，
     *    但 key 数量有了确定的上界，任何漏删路径都兜得住。
     */
    private fun trimPendingHoldersLocked() {
        if (pendingHolders.size <= PENDING_HOLDERS_MAX) return

        // 阶段 1：清死引用 + 淘汰"没人等且不在飞"的键。
        val deadCleaner = pendingHolders.entries.iterator()
        while (pendingHolders.size > PENDING_HOLDERS_MAX && deadCleaner.hasNext()) {
            val entry = deadCleaner.next()
            entry.value.removeAll { it.get() == null }
            if (entry.value.isEmpty() && !inFlight.contains(entry.key)) deadCleaner.remove()
        }

        // 阶段 2：仍有大量在飞任务，继续淘汰以保证硬上限。
        //
        // 注意这里**不是严格 LRU**：迭代器遍历不会触发 accessOrder 的重新排序
        // （只有 get/getOrDefault 会），所以淘汰顺序实际是"插入序 + 期间被 get 过的项
        // 被挪到尾部"的混合顺序。对这个用途足够——目的是给 key 数量一个确定上界，
        // 而不是精确命中率；被淘汰的 key 对应的位图仍可能已落在 coverCache，
        // 下次绑定直接命中缓存。
        // 直接把迭代序最前的 excess 个 key 物化成列表再按 key 删除：
        // accessOrder 的 LinkedHashMap 头部即最久未访问；先物化避开遍历中改 map 的 CME，
        // 也避免直接丢弃迭代器 next() 的返回值触发 RETURN_VALUE_NOT_USED。
        val excess = pendingHolders.size - PENDING_HOLDERS_MAX
        pendingHolders.keys.take(excess).forEach { pendingHolders.remove(it) }
    }

    /**
     * 主池饱和后的降级串行池：宁可慢，也不丢任务、更不占用 UI 线程。
     *
     * 思路参考 AppExecutors 的 OverflowHandler，但这里是为封面加载单独准备的池
     * （封面解码有独立的并发与内存预算），不与全局 IO 池共享。
     * 声明在主池之前，主池的拒绝策略可以直接引用它。
     */
    private val fallbackExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        1,
        1,
        30L, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(FALLBACK_QUEUE_CAPACITY),
        ThreadFactory { runnable ->
            Thread(runnable, "bili-cover-fallback").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        },
        // 兜底池也满：抛出拒绝异常，由调用方（主池拒绝策略 / getView）统一回收在飞标记。
        // 与 AbortPolicy 等价，这里写显式是为了说明"这里的抛出是有意为之"。
        RejectedExecutionHandler { _, _ ->
            throw RejectedExecutionException("bili-cover-fallback 队列已满")
        }
    )

    /**
     * 封面下载主池。
     *
     * 这里**不能**再用 [ThreadPoolExecutor.DiscardPolicy]：队列满时它静默丢弃任务、不抛异常，
     * 于是 getView 里 catch 中的 inFlight 回收永不执行，该 URL 会永远标记"在飞"，
     * 封面此后永远不再加载，pendingHolders 里的 key 也跟着一起泄漏。
     *
     * 也不能用 CallerRunsPolicy：getView 在 UI 线程调用 execute，那会把带 10s 超时的
     * 网络请求搬到主线程执行，直接制造 ANR。
     *
     * 所以改用 [handleCoverRejection]：先降级到单线程串行池，串行池也塞不下时才放弃本次
     * 加载——但一定先回收 inFlight / pendingHolders 并记日志，绝不留下卡死的"在飞"标记。
     */
    private val imageLoadExecutor: ThreadPoolExecutor = ThreadPoolExecutor(
        2,
        (Runtime.getRuntime().availableProcessors() * 2).coerceAtLeast(2),
        30L, TimeUnit.SECONDS,
        LinkedBlockingQueue(IMAGE_QUEUE_CAPACITY),
        ThreadFactory { runnable ->
            Thread(runnable, "bili-cover").apply {
                isDaemon = true
                priority = Thread.NORM_PRIORITY - 1
            }
        },
        RejectedExecutionHandler { task, _ -> handleCoverRejection(task) }
    )

    var hasMore: Boolean = false

    fun addData(videos: List<BiliVideo>) {
        internalList.addAll(videos)
        notifyDataSetChanged()
        LiquidGlassLayout.notifyContentChanged()
    }

    fun clearData() {
        internalList.clear()
        notifyDataSetChanged()
        LiquidGlassLayout.notifyContentChanged()
    }

    fun releaseCovers() {
        coverCache.evictAll()
    }

    fun shutdown() {
        released = true
        synchronized(pendingHolders) {
            inFlight.clear()
            pendingHolders.clear()
        }
        handler.removeCallbacksAndMessages(null)
        imageLoadExecutor.shutdownNow()
        fallbackExecutor.shutdownNow()
    }

    /**
     * 主池拒绝策略：先降级到 [fallbackExecutor] 串行执行；串行池也满时才放弃本次加载，
     * 但**任何分支都先把该 URL 的在飞标记回收掉**。
     *
     * 为什么必须回收：inFlight 是"这个 URL 已经有任务在路上"的标记，只有任务跑完回调
     * （[dispatchBitmap] / [finishInFlight]）才会移除。旧代码用 DiscardPolicy 静默丢任务、
     * 不抛异常，提交处 catch 里的回收分支永远进不去，于是该 URL 永远"在飞"、
     * 封面永远不再加载，pendingHolders 的 key 也随之无法清理。
     *
     * 这里放弃加载是安全的：inFlight 已清掉，下次 getView 绑定这个 URL 会重新提交。
     * 注意本方法会在主线程（getView 调用 execute 时）同步执行，因此绝不在当前线程跑下载——
     * 那会把带 10s 超时的网络 IO 搬到 UI 线程（CallerRunsPolicy 的 ANR 问题）。
     *
     * 线程安全：本方法可能从主线程（提交时拒绝）或兜底池的提交路径进入；
     * 对 [inFlight] / [pendingHolders] 的访问一律经 [finishInFlight]，内部持有同一把锁。
     */
    private fun handleCoverRejection(task: Runnable) {
        val coverUrl = (task as? CoverLoadTask)?.coverUrl

        if (released) {
            // 已 shutdown：任务不会再被执行，直接回收，避免留下永不清理的脏标记。
            if (coverUrl != null) finishInFlight(coverUrl)
            return
        }

        try {
            fallbackExecutor.execute(task)
            AppLog.d(TAG, "封面加载池已满，任务转入兜底线程: $coverUrl")
        } catch (e: RejectedExecutionException) {
            // 兜底池也满：系统已严重过载，放弃本次加载，但必须回收在飞标记，
            // 否则该 URL 会卡在"在飞"状态、封面永久不再加载。
            if (coverUrl != null) finishInFlight(coverUrl)
            AppLog.d(TAG, "封面加载池与兜底池均已饱和，已回收在飞标记，等待下次绑定重试: $coverUrl (${e.message})")
        }
    }

    /** 封面加载任务：自带 coverUrl，拒绝策略据此回收 inFlight / pendingHolders。 */
    private inner class CoverLoadTask(
        val coverUrl: String,
        private val maxRetries: Int
    ) : Runnable {
        override fun run() {
            loadImageWithRetry(coverUrl, maxRetries)
        }
    }

    private fun getThumbnailUrl(originalUrl: String, reqWidth: Int): String {
        val fixedUrl = BiliUrls.normalize(originalUrl)
        return if (BiliUrls.hasScaleSuffix(fixedUrl)) fixedUrl else "$fixedUrl@${reqWidth}w.webp"
    }

    override fun getCount(): Int = internalList.size + if (hasMore) 1 else 0

    override fun getItem(position: Int): Any {
        if (position < internalList.size) return internalList[position]
        return Any()
    }

    override fun getItemId(position: Int): Long = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
        if (position == internalList.size) {
            if (convertView?.tag === FooterTag) return convertView
            return LayoutInflater.from(context).inflate(R.layout.footer_loading, parent, false).apply {
                tag = FooterTag
            }
        }

        val video = internalList[position]
        val view: View
        val holder: ViewHolder

        if (convertView == null || convertView.tag !is ViewHolder) {
            view = LayoutInflater.from(context).inflate(R.layout.item_bili_video, parent, false)
            holder = ViewHolder(view)
            view.tag = holder
        } else {
            view = convertView
            holder = view.tag as ViewHolder
        }

        holder.tvTitle.text = video.title
        holder.tvAuthor.text = video.author
        holder.tvDuration.text = video.duration

        val coverUrl = getThumbnailUrl(video.coverUrl, 320)

        val cachedBitmap = coverCache.get(coverUrl)
        if (cachedBitmap != null) {
            holder.ivCover.tag = coverUrl
            holder.ivCover.setImageBitmap(cachedBitmap)
            return view
        }

        val imageView = holder.ivCover
        imageView.setImageResource(R.drawable.ic_cover_placeholder)
        imageView.tag = coverUrl

        synchronized(pendingHolders) {
            pendingHolders.getOrPut(coverUrl) { mutableListOf() }.add(WeakReference(imageView))
            trimPendingHoldersLocked()
            if (!released && inFlight.add(coverUrl)) {
                try {
                    imageLoadExecutor.execute(CoverLoadTask(coverUrl, maxRetries = 2))
                } catch (e: Exception) {
                    // 拒绝策略自身的异常兜底：一定要走 finishInFlight，同时回收 inFlight 与 pendingHolders，
                    // 否则该 URL 会永远停在"在飞"状态。
                    finishInFlight(coverUrl)
                    AppLog.d(TAG, "封面加载任务提交失败: ${e.message}")
                }
            }
        }

        return view
    }

    private fun decodeCapped(input: java.io.InputStream): Bitmap? {
        val bytes = input.readBytes()
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        var longest = maxOf(bounds.outWidth, bounds.outHeight)
        while (longest / sample > MAX_DECODE_DIMENSION) sample *= 2
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample }
        )
    }

    private fun loadImageWithRetry(coverUrl: String, maxRetries: Int) {
        var retries = 0
        while (retries <= maxRetries) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(coverUrl)
                conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 10000
                conn.readTimeout = 10000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0")
                conn.setRequestProperty("Referer", "https://www.bilibili.com/")
                conn.useCaches = true

                if (conn.responseCode in 200..299) {
                    val bitmap = conn.inputStream.use { decodeCapped(it) }
                    if (bitmap != null) {
                        coverCache.put(coverUrl, bitmap)
                        dispatchBitmap(coverUrl, bitmap)
                        return
                    }
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "封面加载失败 $coverUrl: ${e.message}")
            } finally {
                bestEffort { conn?.disconnect() }
            }

            if (released) {
                finishInFlight(coverUrl)
                return
            }

            if (retries < maxRetries) {
                var waited = 0L
                val totalWait = 1000L * (retries + 1)
                while (waited < totalWait && !released) {
                    try {
                        Thread.sleep(RETRY_SLICE_MS)
                    } catch (e: InterruptedException) {
                        AppLog.d(TAG, "封面重试等待被中断")
                        Thread.currentThread().interrupt()
                        finishInFlight(coverUrl)
                        return
                    }
                    waited += RETRY_SLICE_MS
                }
                if (released) {
                    finishInFlight(coverUrl)
                    return
                }
            }
            retries++
        }
        finishInFlight(coverUrl)
    }

    private fun dispatchBitmap(coverUrl: String, bitmap: Bitmap) {
        handler.post {
            if (released) return@post
            val refs = synchronized(pendingHolders) {
                inFlight.remove(coverUrl)
                pendingHolders.remove(coverUrl)
            } ?: emptyList()
            for (ref in refs) {
                val imageView = ref.get() ?: continue
                if (imageView.tag == coverUrl) {
                    imageView.setImageBitmap(bitmap)
                }
            }
            // 封面回填后内容变化，通知玻璃重新采样
            LiquidGlassLayout.notifyContentChanged()
        }
    }

    private fun finishInFlight(coverUrl: String) {
        synchronized(pendingHolders) {
            inFlight.remove(coverUrl)
            pendingHolders.remove(coverUrl)
        }
    }

    inner class ViewHolder(view: View) {
        val ivCover: ImageView = view.findViewById(R.id.iv_cover)
        val tvDuration: TextView = view.findViewById(R.id.tv_duration_badge)
        val tvTitle: TextView = view.findViewById(R.id.tv_video_title)
        val tvAuthor: TextView = view.findViewById(R.id.tv_video_author)
    }
}
