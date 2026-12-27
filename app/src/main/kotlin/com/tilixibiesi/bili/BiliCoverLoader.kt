package com.tilixibiesi.bili

import com.tilixibiesi.R
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.ui.widget.LiquidGlassLayout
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

    private val failed = object : LinkedHashMap<String, Boolean>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?): Boolean =
            size > MAX_FAILED
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun load(imageView: ImageView, coverUrl: String, reqWidth: Int = 0) {
        if (coverUrl.isEmpty()) {
            imageView.tag = null
            imageView.setImageDrawable(null)
            // 封面清空也是内容变化：通知玻璃重新采样
            LiquidGlassLayout.notifyContentChanged()
            return
        }
        val url = variantUrl(coverUrl, reqWidth)
        val previous = imageView.tag as? String
        imageView.tag = url
        val cached = cache.get(url)
        if (cached != null) {
            imageView.setImageBitmap(cached)
            // 缓存命中直接换图，几何签名不变，需主动通知玻璃
            LiquidGlassLayout.notifyContentChanged()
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
            cache.put(url, bitmap)
            mainHandler.post {
                if (imageView.tag == url) {
                    imageView.setImageBitmap(bitmap)
                    LiquidGlassLayout.notifyContentChanged()
                }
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
            mainHandler.post {
                LiquidGlassLayout.notifyContentChanged()
                onDone(cached)
            }
            return
        }
        if (isFailed(url)) {
            mainHandler.post { onDone(null) }
            return
        }
        AppExecutors.io.execute {
            val bitmap = runCatching { download(url, decodeLimit(reqWidth)) }.getOrNull()
            if (bitmap != null) cache.put(url, bitmap) else markFailed(url)
            mainHandler.post {
                if (bitmap != null) LiquidGlassLayout.notifyContentChanged()
                onDone(bitmap)
            }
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
            if (previous != null) {
                imageView.setImageResource(R.drawable.ic_cover_placeholder)
                LiquidGlassLayout.notifyContentChanged()
            }
            onBitmap?.invoke(null)
            return
        }

        val cached = bean.coverUrl?.takeIf { it.isNotEmpty() }
            ?.let { cache.get(variantUrl(it, reqWidth)) }
        if (cached != null) {
            imageView.setImageBitmap(cached)
            LiquidGlassLayout.notifyContentChanged()
            onBitmap?.invoke(cached)
            return
        }
        if (previous != bean) imageView.setImageResource(R.drawable.ic_cover_placeholder)
        val baseName = CacheManager.baseNameOf(bean)
        val maxDimension = decodeLimit(reqWidth)
        AppExecutors.io.execute {
            // 磁盘上的封面缓存与"这首歌有没有下载音频"无关：歌单里的 B 站条目
            // 通常没有本地音频文件，但封面早就被下载过。以前这里用 isPlayingLocalCache
            // 把本地封面也一起跳过了，于是同一首歌在主页秒出、在歌单页要等两次网络往返。
            val local = loadLocalFile(baseName, maxDimension)
            val direct = bean.coverUrl?.takeIf { it.isNotEmpty() }
            val bvid = bean.bvid?.takeIf { it.isNotEmpty() }
            when {
                local != null -> mainHandler.post { applyCover(imageView, bean, local, onBitmap) }
                direct != null -> fetch(direct, reqWidth) { applyCover(imageView, bean, it, onBitmap) }
                bvid == null -> mainHandler.post { applyCover(imageView, bean, null, onBitmap) }
                else -> BiliVideoMetaHelper.fetch(bvid) { meta ->
                    val url = meta?.coverUrl
                    if (url.isNullOrEmpty()) {
                        applyCover(imageView, bean, null, onBitmap)
                    } else {
                        bean.coverUrl = url
                        fetch(url, reqWidth) { applyCover(imageView, bean, it, onBitmap) }
                    }
                }
            }
        }
    }

    private fun applyCover(
        imageView: ImageView,
        bean: MusicBean,
        bitmap: Bitmap?,
        onBitmap: ((Bitmap?) -> Unit)?
    ) {
        if (imageView.tag !== bean) return
        if (bitmap == null) imageView.setImageResource(R.drawable.ic_cover_placeholder)
        else imageView.setImageBitmap(bitmap)
        LiquidGlassLayout.notifyContentChanged()
        onBitmap?.invoke(bitmap)
    }

    private fun isFailed(url: String): Boolean = synchronized(failed) { failed.containsKey(url) }

    private fun markFailed(url: String) {
        synchronized(failed) { failed[url] = true }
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
        val index = coverIndex ?: synchronized(this) {
            coverIndex ?: buildCoverIndex().also { coverIndex = it }
        }
        return index[base] ?: "$base.jpg"
    }

    private fun buildCoverIndex(): Map<String, String> {
        val dir = AppPaths.biliCoverDir()
        if (!dir.isDirectory) return emptyMap()
        val files = dir.listFiles() ?: return emptyMap()
        val map = HashMap<String, String>(files.size)
        files.forEach { file ->
            if (file.isFile) {
                // 不用 HashMap.putIfAbsent（API 24+）：同名（去扩展名后）以先扫到的为准
                val key = file.name.substringBeforeLast('.')
                if (!map.containsKey(key)) map[key] = file.name
            }
        }
        return map
    }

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
