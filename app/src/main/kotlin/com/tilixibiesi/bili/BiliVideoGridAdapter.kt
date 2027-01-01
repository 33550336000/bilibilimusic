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

        /** [pendingHolders] 的 key 上限，超出后淘汰最久未访问且可安全丢弃的条目。 */
        const val PENDING_HOLDERS_MAX = 128

        /**
         * 兜底串行池排队上限：主池与兜底池同时饱和即视为严重过载，放弃本次加载并回收在飞标记。
         * 见 [BiliVideoGridAdapter.handleCoverRejection]。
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

    /** 正在加载中的封面 URL，与 [pendingHolders] 共用其对象锁。 */
    private val inFlight = HashSet<String>()

    /**
     * 封面 URL → ImageView 弱引用列表，加载完成后按 URL 回填。
     * accessOrder=true 的 LRU，由 [trimPendingHoldersLocked] 把 key 数限制在 [PENDING_HOLDERS_MAX]。
     */
    private val pendingHolders = LinkedHashMap<String, MutableList<WeakReference<ImageView>>>(16, 0.75f, true)

    /**
     * 把 [pendingHolders] 的 key 数压到 [PENDING_HOLDERS_MAX]，调用方必须已持有其锁。
     * 先清死引用并删掉"无等待者且不在飞"的键；仍超限时按迭代序（近似 LRU）淘汰多余键。
     * 被淘汰键的任务完成后仍会清 [inFlight]，且位图已入 [coverCache]，下次绑定直接命中。
     */
    private fun trimPendingHoldersLocked() {
        if (pendingHolders.size <= PENDING_HOLDERS_MAX) return

        // 阶段 1：清死引用 + 淘汰"没人等且不在飞"的键
        val deadCleaner = pendingHolders.entries.iterator()
        while (pendingHolders.size > PENDING_HOLDERS_MAX && deadCleaner.hasNext()) {
            val entry = deadCleaner.next()
            entry.value.removeAll { it.get() == null }
            if (entry.value.isEmpty() && !inFlight.contains(entry.key)) deadCleaner.remove()
        }

        // 阶段 2：仍有大量在飞任务，按迭代序淘汰以保证硬上限（近似 LRU，非严格 accessOrder）。
        // 先物化 key 列表再删除，避开遍历中改 map 的 CME。
        val excess = pendingHolders.size - PENDING_HOLDERS_MAX
        pendingHolders.keys.take(excess).forEach { pendingHolders.remove(it) }
    }

    /**
     * 主池饱和后的降级串行池：单线程、不占 UI 线程，有独立并发与内存预算，不与全局 IO 池共享。
     * 声明在主池之前以便主池拒绝策略直接引用。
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
        // 兜底池也满：抛拒绝异常，由调用方统一回收在飞标记
        RejectedExecutionHandler { _, _ ->
            throw RejectedExecutionException("bili-cover-fallback 队列已满")
        }
    )

    /**
     * 封面下载主池；饱和时走 [handleCoverRejection] 降级到 [fallbackExecutor]。
     * 拒绝策略必须抛异常或降级执行，不能用 DiscardPolicy 静默丢任务（会留下永不清理的 inFlight 标记，
     * 让该 URL 的封面永久不再加载），也不能用 CallerRunsPolicy（getView 在 UI 线程提交，会在主线程做网络 IO）。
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
     * 主池拒绝策略：先降级 [fallbackExecutor] 串行执行；两池都满或已 [shutdown] 时放弃本次加载，
     * 但任何分支都必须经 [finishInFlight] 回收在飞标记，以便下次 getView 重新提交。
     * 本方法可能在主线程或兜底池提交路径同步执行，绝不在当前线程跑下载。
     * 线程安全：[inFlight]/[pendingHolders] 访问一律经 [finishInFlight] 持有的同一把锁。
     */
    private fun handleCoverRejection(task: Runnable) {
        val coverUrl = (task as? CoverLoadTask)?.coverUrl

        if (released) {
            // 已 shutdown：任务不会再执行，直接回收避免脏标记
            if (coverUrl != null) finishInFlight(coverUrl)
            return
        }

        try {
            fallbackExecutor.execute(task)
            AppLog.d(TAG, "封面加载池已满，任务转入兜底线程: $coverUrl")
        } catch (e: RejectedExecutionException) {
            // 兜底池也满：放弃加载并回收在飞标记，等待下次绑定重试
            if (coverUrl != null) finishInFlight(coverUrl)
            AppLog.d(TAG, "封面加载池与兜底池均已饱和，已回收在飞标记，等待下次绑定重试: $coverUrl (${e.message})")
        }
    }

    /** 封面加载任务：自带 coverUrl，拒绝策略据此回收 [inFlight] / [pendingHolders]。 */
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
                    // 拒绝策略自身异常兜底：必须走 finishInFlight 回收在飞标记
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
