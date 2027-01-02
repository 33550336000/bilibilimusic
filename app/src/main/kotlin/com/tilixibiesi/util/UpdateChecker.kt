package com.tilixibiesi.util

import com.tilixibiesi.network.HttpRequestDefaults
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.network.HttpUtils

import org.json.JSONArray
import org.json.JSONObject

import android.content.Context
import android.content.pm.PackageManager

import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * 应用自更新：查询 GitHub Release 的 APK 列表，与本机 versionName 比对。
 * versionName 为定长时间戳 `yyyyMMdd-HHmmss`（见 `app/build.gradle.kts`），故 [isNewer] 用字符串比较；
 * 本机为非时间戳的老版本名时，只要候选带时间戳即认为可升级。
 * Release 下累积多个 APK 且资产顺序不保证有序，须由 [pickLatest] 取时间戳最大者。
 * 更新检查与 APK 下载共用 [MIRROR_PREFIXES]：检查更新经 [raceFirst] 并发请求取最快成功响应，
 * 下载经 [rankByLatency] 测速择优、失败按名次回退（见 [download]）；调用方须遵守 [CHECK_INTERVAL_MS] 节流。
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"

    /** 发布页 API，匿名可读。 */
    internal const val RELEASE_API =
        "https://api.github.com/repos/33550336000/bilibilimusic/releases/latest"

    /** Release API 请求头；需要 [MIRROR_PREFIXES] 池内任一地址都返回同一份 JSON。 */
    private val RELEASE_API_HEADERS = mapOf(
        "Accept" to "application/vnd.github+json",
        "X-GitHub-Api-Version" to "2022-11-28"
    )

    /** 单条检查更新请求的连接/读取超时（毫秒）。 */
    private const val API_TIMEOUT_MS = 15000

    /** 检查更新竞速的总体等待上限（毫秒）；所有候选均无成功响应时到点抛超时。 */
    private const val API_RACE_TIMEOUT_MS = API_TIMEOUT_MS * 2L

    /** 下载链接池：前缀拼在原始 GitHub 地址前，`""` 代表原站（兜底）；每次下载前由 [rankByLatency] 测速。 */
    val MIRROR_PREFIXES: List<String> = listOf(
        "",
        "https://cdn.gh-proxy.org/",
        "https://gh-proxy.com/",
        "https://v6.gh-proxy.org/",
        "https://gh-proxy.org/",
        "https://ghproxy.net/"
    )

    /** 兼容旧调用方的默认镜像前缀（池中第一个镜像）。 */
    const val MIRROR_PREFIX = "https://cdn.gh-proxy.org/"

    /** 单条测速超时（毫秒），超时即判不可用。 */
    private const val PROBE_TIMEOUT_MS = 5000

    /** 测速并发上限，避免占满 [AppExecutors.io]。 */
    private const val PROBE_CONCURRENCY = 4

    /** 检查间隔：3 小时。 */
    const val CHECK_INTERVAL_MS = 3L * 60 * 60 * 1000

    /** 正式包文件名前缀，必须与 `build-release.yml` 的 `app_Releases-` 一致；预发布包默认不参与判定（见 [pickLatest]）。 */
    const val RELEASE_PREFIX = "app_Releases-"

    /** 预发布包文件名前缀，与 `build-release.yml` 一致；仅用户显式开启后纳入更新判定。 */
    const val PRE_RELEASE_PREFIX = "app_Pre-release-"

    internal val STAMP_PATTERN = Regex("(\\d{8}-\\d{6})")

    /** 一个可下载的新版本；[stamp] 即 versionName，[url] 为原始 GitHub 地址。 */
    data class Update(
        val stamp: String,
        val url: String
    )

    /** 下载到本地的 APK 目录。 */
    fun downloadDir(): File = AppPaths.updateDir()

    /** 本机 versionName；项目 `buildConfig = false`，须经 PackageManager 读取。 */
    fun currentVersionName(context: Context): String = try {
        context.packageManager
            .getPackageInfo(context.packageName, 0)
            .versionName
            .orEmpty()
    } catch (e: PackageManager.NameNotFoundException) {
        AppLog.d(TAG, "读取 versionName 失败: ${e.message}")
        ""
    }

    /** 判定 [candidate] 是否比 [current] 新：两者均为时间戳时按字符串比较；本机无时间戳时只要有候选时间戳即认为可升级。 */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = STAMP_PATTERN.find(candidate)?.value ?: return false
        val b = STAMP_PATTERN.find(current)?.value ?: return true
        return a > b
    }

    /**
     * 从 Release JSON 挑出比 [currentVersionName] 新的最大版本（纯函数，便于 JVM 单测）。
     * @param includePreRelease 是否纳入 `app_Pre-release-`，默认 false（只认正式包，见 [RELEASE_PREFIX]）；未知前缀忽略。
     */
    fun pickLatest(
        json: String,
        currentVersionName: String,
        includePreRelease: Boolean = false
    ): Update? {
        val assets = JSONObject(json).optJSONArray("assets") ?: JSONArray()
        var best: Update? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            val accepted = name.startsWith(RELEASE_PREFIX) ||
                (includePreRelease && name.startsWith(PRE_RELEASE_PREFIX))
            if (!accepted) continue
            if (!name.endsWith(".apk", ignoreCase = true)) continue
            val url = asset.optString("browser_download_url")
            if (url.isEmpty()) continue
            val stamp = STAMP_PATTERN.find(name)?.value ?: continue
            if (!isNewer(stamp, currentVersionName)) continue
            if (best == null || stamp > best.stamp) {
                best = Update(stamp, url)
            }
        }
        return best
    }

    /**
     * 同步查询最新版本；调用方负责放到 [AppExecutors.io]，网络/解析失败抛异常由调用方降级。
     * 候选地址由 [candidateUrls] 生成，经 [raceFirst] 并发请求，最先返回有效 Release JSON 者胜出。
     */
    fun fetchLatest(
        currentVersionName: String,
        includePreRelease: Boolean = false
    ): Update? {
        val body = raceFirst(candidateUrls(RELEASE_API)) { fetchReleaseBody(it) }
        return pickLatest(body, currentVersionName, includePreRelease)
    }

    /** 请求单条候选地址并校验响应是 Release JSON；非 Release JSON 视为该候选失败。 */
    private fun fetchReleaseBody(url: String): String {
        val body = HttpUtils.get(
            url,
            RELEASE_API_HEADERS,
            connectTimeout = API_TIMEOUT_MS,
            readTimeout = API_TIMEOUT_MS
        )
        if (!isReleasePayload(body)) throw IOException("响应不是 Release JSON: $url")
        return body
    }

    /** 是否带 `assets` 数组的 Release JSON；用于排除镜像返回的 200 错误页或错误 JSON。 */
    internal fun isReleasePayload(body: String): Boolean = try {
        JSONObject(body).optJSONArray("assets") != null
    } catch (_: Exception) {
        false
    }

    /**
     * 并发请求 [urls]，返回最先成功的结果；单条失败不影响其它候选，全部失败时抛异常。
     * 等待上限 [timeoutMs]，到点无成功响应抛 [SocketTimeoutException]；结果后续返回也直接丢弃。
     * 共享状态用原子类型而非 `synchronized`；[fetch] 供单测注入，默认真实网络请求见 [fetchReleaseBody]。
     */
    internal fun raceFirst(
        urls: List<String>,
        timeoutMs: Long = API_RACE_TIMEOUT_MS,
        fetch: (String) -> String
    ): String {
        if (urls.isEmpty()) throw IOException("没有可用的检查更新地址")
        if (urls.size == 1) return fetch(urls.first())

        val done = CountDownLatch(1)
        val winner = AtomicReference<String?>(null)
        val lastError = AtomicReference<Exception?>(null)
        val remaining = AtomicInteger(urls.size)

        for (url in urls) {
            val submitted = runCatching {
                AppExecutors.io.execute {
                    try {
                        val body = fetch(url)
                        if (winner.compareAndSet(null, body)) done.countDown()
                    } catch (e: Exception) {
                        lastError.set(e)
                    } finally {
                        if (remaining.decrementAndGet() == 0) done.countDown()
                    }
                }
            }
            if (submitted.isFailure) {
                lastError.set(submitted.exceptionOrNull() as? Exception)
                if (remaining.decrementAndGet() == 0) done.countDown()
            }
        }

        val finished = try {
            done.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("检查更新被中断", e)
        }
        winner.get()?.let { return it }
        if (!finished) throw SocketTimeoutException("检查更新超时")
        throw lastError.get() ?: IOException("所有检查更新地址均失败")
    }

    /** 把原始 GitHub 地址按前缀拼成镜像地址；`""` 即原站。 */
    fun mirrorUrl(url: String, prefix: String = MIRROR_PREFIX): String =
        if (prefix.isEmpty() || url.startsWith(prefix)) url else prefix + url

    /** 构造链接池内所有可直接请求的 URL（含原站），保持顺序、去重；先剥离已有镜像前缀防止叠加两层。 */
    fun candidateUrls(url: String): List<String> {
        if (url.isEmpty()) return emptyList()
        val raw = MIRROR_PREFIXES.firstOrNull { it.isNotEmpty() && url.startsWith(it) }
            ?.let { url.removePrefix(it) } ?: url
        val out = ArrayList<String>(MIRROR_PREFIXES.size)
        for (prefix in MIRROR_PREFIXES) {
            val candidate = mirrorUrl(raw, prefix)
            if (candidate !in out) out.add(candidate)
        }
        return out
    }

    /** 单条 HEAD 测速，返回 2xx 响应耗时（毫秒），失败返回 null；405/501 回退 Range GET，用 [System.nanoTime] 计时。 */
    private fun probeOne(url: String): Long? {
        var conn: HttpURLConnection? = null
        val start = System.nanoTime()
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = PROBE_TIMEOUT_MS
            conn.readTimeout = PROBE_TIMEOUT_MS
            conn.instanceFollowRedirects = true
            applyDownloadHeaders(conn)
            val code = conn.responseCode
            if (code == 405 || code == 501) {
                bestEffort { conn.disconnect() }
                conn = URL(url).openConnection() as HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty("Range", "bytes=0-0")
                conn.connectTimeout = PROBE_TIMEOUT_MS
                conn.readTimeout = PROBE_TIMEOUT_MS
                conn.instanceFollowRedirects = true
                applyDownloadHeaders(conn)
                val getCode = conn.responseCode
                if (getCode !in 200..299) return null
            } else if (code !in 200..299) {
                return null
            }
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            return elapsedMs.coerceAtLeast(0L)
        } catch (_: Exception) {
            return null
        } finally {
            bestEffort { conn?.disconnect() }
        }
    }

    /**
     * 并发测算 [urls] 耗时，返回按耗时升序的可用链接；超时条目淘汰，由 [PROBE_CONCURRENCY] 限流。
     * 共享状态用 [AtomicInteger] / [AtomicReferenceArray] 而非 `synchronized`；结果按下标保序，同耗时保持池内顺序。
     * @param probe 单条测速函数，默认真实 HTTP 请求，单测可注入
     */
    internal fun rankByLatency(
        urls: List<String>,
        probe: (String) -> Long? = ::probeOne
    ): List<String> {
        if (urls.size <= 1) return urls
        val latencies = AtomicReferenceArray<Long?>(urls.size)
        val next = AtomicInteger(0)
        val workers = minOf(PROBE_CONCURRENCY, urls.size)
        val latch = CountDownLatch(workers)

        repeat(workers) {
            val submitted = runCatching {
                AppExecutors.io.execute {
                    try {
                        while (true) {
                            val index = next.getAndIncrement()
                            if (index >= urls.size) break
                            val elapsed = try {
                                probe(urls[index])
                            } catch (_: Exception) {
                                null
                            }
                            latencies[index] = elapsed
                        }
                    } finally {
                        latch.countDown()
                    }
                }
            }
            if (submitted.isFailure) latch.countDown()
        }
        try {
            latch.await(PROBE_TIMEOUT_MS * 2L, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return emptyList()
        }
        val ranked = ArrayList<Pair<String, Long>>(urls.size)
        for (i in urls.indices) {
            val ms = latencies[i] ?: continue
            ranked.add(urls[i] to ms)
        }
        return ranked.sortedBy { it.second }.map { it.first }
    }

    private fun applyDownloadHeaders(conn: HttpURLConnection) {
        conn.setRequestProperty("Referer", HttpRequestDefaults.BILI_REFERER)
        conn.setRequestProperty("User-Agent", HttpRequestDefaults.DESKTOP_CHROME_UA)
    }

    /**
     * 下载 APK 到 [downloadDir]，调用方负责放到 [AppExecutors.io]。
     * 先经 [rankByLatency] 测速，按名次尝试链接，全失败才抛最后一个异常；同版本完整文件直接复用。
     * 流式写入 `.tmp` 后改名，防中断留下半截 APK；[onProgress] 回调 0..100（长度未知为 -1）。
     */
    fun download(update: Update, onProgress: ((Int) -> Unit)? = null): File {
        val dir = downloadDir()
        dir.mkdirs()
        val target = File(dir, "update-${update.stamp}.apk")
        if (target.exists() && target.length() > 0) {
            onProgress?.invoke(100)
            return target
        }

        val pool = candidateUrls(update.url)
        if (pool.isEmpty()) throw IOException("没有可用的下载地址")
        val ranked = rankByLatency(pool)
        val urls = if (ranked.isEmpty()) pool else ranked

        AppLog.d(TAG, "链接池测速完成，下载顺序: ${urls.joinToString(" > ")}")
        var lastError: Exception? = null
        for (candidate in urls) {
            try {
                downloadFrom(candidate, target, onProgress)
                return target
            } catch (e: Exception) {
                lastError = e
                AppLog.d(TAG, "下载失败，尝试下一条链接: $candidate (${e.message})")
            }
        }
        throw lastError ?: IOException("所有下载链接均失败")
    }

    /** 从单条 URL 流式下载到 [target]，失败时清理 `.tmp`。 */
    private fun downloadFrom(url: String, target: File, onProgress: ((Int) -> Unit)?) {
        val tmp = File(target.parentFile, target.name + ".tmp")
        var conn: HttpURLConnection? = null
        try {
            conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.connectTimeout = 20000
            conn.readTimeout = 60000
            applyDownloadHeaders(conn)
            val code = conn.responseCode
            if (code !in 200..299) throw HttpUtils.HttpStatusException(code, "")

            val total = conn.contentLength.toLong()
            conn.inputStream.use { input ->
                DownloadIo.copyToFile(
                    input = input,
                    target = tmp,
                    expectedBytes = total,
                    onProgress = { downloaded, expected ->
                        if (onProgress != null) {
                            val pct = if (expected > 0) {
                                (downloaded * 100L / expected).toInt().coerceIn(0, 100)
                            } else {
                                -1
                            }
                            onProgress(pct)
                        }
                    }
                )
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                throw IOException("无法写入 APK 文件")
            }
            onProgress?.invoke(100)
        } catch (e: Exception) {
            bestEffort { tmp.delete() }
            throw e
        } finally {
            bestEffort { conn?.disconnect() }
        }
    }
}
