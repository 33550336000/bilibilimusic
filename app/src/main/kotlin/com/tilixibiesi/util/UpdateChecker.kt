package com.tilixibiesi.util

import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.network.HttpUtils

import org.json.JSONArray
import org.json.JSONObject

import android.content.Context
import android.content.pm.PackageManager

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * 应用自更新：查询 GitHub Release 的 APK 列表，与本机 versionName 比对。
 *
 * ## 为什么版本比较是"字符串时间戳比较"而不是语义化版本
 * 本项目的 versionName 自 20261213 起就是构建时间戳 `yyyyMMdd-HHmmss`（见
 * `app/build.gradle.kts`），文件名后缀也取自它。所以"谁更新"等价于"谁的时间戳更大"，
 * 定长且字典序与时序一致的格式让比较退化成字符串比较，不需要解析。
 *
 * 更早的版本 versionName 是 `33550336` 这类固定数字，与时间戳无法比较——那种情况下
 * 一律认为"有更新"，让用户升到新格式，避免因为比较不了而永远收不到更新。
 *
 * ## 为什么取 assets 里时间戳最大的，而不是 latest release 的某一个
 * 一个 Release 下会累积多个 APK（CI 每推一次 main 就传一个，保留最近 KEEP_ASSETS 个）。
 * 资产顺序由 API 决定、不保证有序，所以必须自己挑最大时间戳，不能取第一个。
 *
 * ## 网络
 * 只用 [HttpUtils.get]（无第三方依赖）。GitHub API 对匿名请求限流较严，
 * 因此调用方必须遵守 [CHECK_INTERVAL_MS] 的节流，不要每次启动都问。
 *
 * 下载地址不写死单一镜像：镜像存活期短、且不同国家/运营商的最优节点完全不同。
 * [MIRROR_PREFIXES] 列出候选（含原站 github.com），下载前用 [rankByLatency]
 * 并发测速挑耗时最短的一条，失败时按测速结果依次回退（见 [download]）。
 */
object UpdateChecker {

    private const val TAG = "UpdateChecker"

    /** 发布页 API。匿名可读，无需 token。 */
    private const val RELEASE_API =
        "https://api.github.com/repos/33550336000/bilibilimusic/releases/latest"

    /**
     * 下载链接池：元素均为**前缀**，拼在原始 GitHub 地址前。
     *
     * `""` 代表原站（`github.com`），必须留在池里：海外网络直连往往比任何镜像都快，
     * 而国内代理又随时可能失效；两者互为兜底。
     *
     * 镜像采用 `https://<host>/<原始URL>` 的前缀拼接形式（与旧版 [MIRROR_PREFIX] 一致），
     * 例如 `https://cdn.gh-proxy.org/https://github.com/...`。
     * 不写死"最优"镜像：每次下载前由 [rankByLatency] 对池里每一条并发发 HEAD 实测耗时。
     */
    val MIRROR_PREFIXES: List<String> = listOf(
        "",                             // 原站 github.com
        "https://cdn.gh-proxy.org/",
        "https://gh-proxy.com/",
        "https://v6.gh-proxy.org/",
        "https://gh-proxy.org/",
        "https://ghproxy.net/"
    )

    /** 兼容旧调用方的默认镜像前缀（即链接池里第一个镜像）。 */
    const val MIRROR_PREFIX = "https://cdn.gh-proxy.org/"

    /** 单条测速请求的超时（毫秒）：超时即判不可用，避免拖住整轮测速。 */
    private const val PROBE_TIMEOUT_MS = 5000

    /** 测速阶段同一时间发出的请求数上限，避免占满 [AppExecutors.io]。 */
    private const val PROBE_CONCURRENCY = 4

    /** 检查间隔：3 小时。 */
    const val CHECK_INTERVAL_MS = 3L * 60 * 60 * 1000

    /**
     * 正式包文件名前缀。与 `build-release.yml` 里 `app_Releases-` 必须保持一致。
     *
     * 同一个 Release 下还挂着 test 分支的 `app_Pre-release-*` 预发布包，
     * 默认**不**参与更新判定（见 [pickLatest] 的 `includePreRelease`）。
     */
    const val RELEASE_PREFIX = "app_Releases-"

    /**
     * 预发布包文件名前缀，与 `build-release.yml` 里 `app_Pre-release-` 保持一致。
     *
     * 只有用户显式开启「接受预发布版更新」后才纳入更新判定。
     */
    const val PRE_RELEASE_PREFIX = "app_Pre-release-"

    internal val STAMP_PATTERN = Regex("(\\d{8}-\\d{6})")

    /** 一个可下载的新版本。[stamp] 即 versionName，[url] 是**原始** GitHub 地址。 */
    data class Update(
        val stamp: String,
        val url: String,
        val sizeBytes: Long
    )

    /** 下载到本地后的 APK 目录。 */
    fun downloadDir(): File = AppPaths.updateDir()

    /**
     * 本机 versionName。
     *
     * 必须走 PackageManager 而不是 BuildConfig：本项目 `buildConfig = false`，
     * 没有生成 BuildConfig 类。
     */
    fun currentVersionName(context: Context): String = try {
        context.packageManager
            .getPackageInfo(context.packageName, 0)
            .versionName
            .orEmpty()
    } catch (e: PackageManager.NameNotFoundException) {
        AppLog.d(TAG, "读取 versionName 失败: ${e.message}")
        ""
    }

    /**
     * 判定 [candidate] 是否比 [current] 新。
     *
     * 两边都是时间戳时按字符串比较（定长格式下等价于时间先后）。
     * 候选没有时间戳时一律不算更新——发布资产名里必然带时间戳（CI 生成），
     * 解析不出来说明那是个异常/历史资产，不该推给用户。
     *
     * 反过来，**本机**版本名没有时间戳（老版本 `33550336`）时，只要候选有时间戳
     * 就认为可升级：否则老用户会被永久困在旧版本上，永远收不到更新。
     */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = STAMP_PATTERN.find(candidate)?.value ?: return false
        val b = STAMP_PATTERN.find(current)?.value ?: return true
        return a > b
    }

    /**
     * 从 Release JSON 里挑出比 [currentVersionName] 更新的最大版本。
     *
     * 抽成独立函数（不直接发网络请求）是为了能纯 JVM 单测：
     * 资产挑选取错是典型的"静默失效"——用户永远收不到更新，却没有任何报错。
     *
     * @param includePreRelease 是否把 `app_Pre-release-` 预发布包也纳入候选。
     *   默认 false（只认正式包）。test 分支的预发布包文件名里同样是时间戳、
     *   同样是 .apk，若默认放进来，测试分支一推送就会把未验证的 Pre-release
     *   当成正式更新推给所有用户——这是"发错包"，比不更新更糟。
     *   只有用户显式开启「接受预发布版更新」才传 true；开启后两类包一起比，
     *   时间戳更大的那个胜出（预发布包通常比正式包新，自然会优先）。
     *
     * 未知前缀一律忽略：Release 页里允许有其它资产（如日志）。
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
            // 文件名形如 app_Releases-20261213-232325.apk（或 app_Pre-release-…），
            // 取其中的时间戳做版本
            val stamp = STAMP_PATTERN.find(name)?.value ?: continue
            if (!isNewer(stamp, currentVersionName)) continue
            if (best == null || stamp > best.stamp) {
                best = Update(stamp, url, asset.optLong("size", 0L))
            }
        }
        return best
    }

    /**
     * 同步查询最新版本。**调用方负责放到 [AppExecutors.io]**。
     *
     * @return 有更新时返回它；已是最新返回 null；网络/解析失败抛异常由调用方降级。
     */
    fun fetchLatest(
        currentVersionName: String,
        includePreRelease: Boolean = false
    ): Update? {
        val body = HttpUtils.get(
            RELEASE_API,
            mapOf(
                "Accept" to "application/vnd.github+json",
                "X-GitHub-Api-Version" to "2022-11-28"
            ),
            connectTimeout = 15000,
            readTimeout = 15000
        )
        return pickLatest(body, currentVersionName, includePreRelease)
    }

    /** 把原始 GitHub 下载地址按给定前缀拼成镜像地址；`""` 即原站。 */
    fun mirrorUrl(url: String, prefix: String = MIRROR_PREFIX): String =
        if (prefix.isEmpty() || url.startsWith(prefix)) url else prefix + url

    /**
     * 构造链接池里所有可直接请求的 URL（含原站），保持池内顺序、去重。
     *
     * 先剥掉输入 URL 上可能已有的镜像前缀，再逐个拼接池内前缀：
     * 这样即便调用方传入的是 [mirrorUrl] 的结果，也不会叠成两层前缀。
     */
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

    /**
     * 对一条候选发 HEAD 请求，返回从发起到拿到 2xx 响应头的耗时（毫秒）；失败返回 null。
     *
     * 用 [System.nanoTime] 而非 `currentTimeMillis`：测速差值只有几十到几百毫秒，
     * 墙上时钟会被系统时间校准搅乱。
     *
     * 只认 2xx：镜像返回的 404/503/HTML 错误页哪怕很快也不能算可用链接；
     * 若镜像不支持 HEAD（405/501），退回一次小范围 Range GET，避免把可用镜像误杀。
     */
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
     * 并发测算链接池里每一条 URL 的耗时，按耗时从短到长返回可用链接。
     *
     * 测速全部并发发出，总耗时约等于**最慢的一条**（受 [PROBE_TIMEOUT_MS] 封顶），
     * 而不是逐条串行的 N 倍超时；并发度由 [PROBE_CONCURRENCY] 限制。
     * 超时的条目直接淘汰，不会排进下载候选。
     *
     * 共享状态用 [AtomicInteger] / [AtomicReferenceArray] 而不是 `synchronized`：
     * Kotlin 2.5 编译器在「SAM lambda 内 `while` + `synchronized { break }`」的组合下
     * 会陷入无限循环，导致 `:app:compileDebugKotlin` 永远不结束（已用 kotlinc 复现）。
     * 原子类既绕开这个编译器缺陷，也让各 worker 互不阻塞。
     *
     * @param urls 待测链接，来自 [candidateUrls]
     * @param probe 单条测速函数，默认发真实 HTTP 请求；单测可注入以复现乱序/失败
     * @return 按耗时升序排列的可用链接；全部失败时返回空列表，调用方回退原始顺序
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
            // 线程池极端饱和导致任务被丢弃时，也要递减 latch，否则调用方会白等
            if (submitted.isFailure) latch.countDown()
        }
        // 调用方已切到 AppExecutors.io，此处只等待并发探测结果（受超时封顶）
        try {
            latch.await(PROBE_TIMEOUT_MS * 2L, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            return emptyList()
        }
        // 按下标保序：未完成的条目为 null，自然被淘汰；同耗时保持池内原有顺序。
        val ranked = ArrayList<Pair<String, Long>>(urls.size)
        for (i in urls.indices) {
            val ms = latencies[i] ?: continue
            ranked.add(urls[i] to ms)
        }
        return ranked.sortedBy { it.second }.map { it.first }
    }

    /** 测速选出的最优下载地址；全军覆没时退回链接池原顺序（原站排第一）。 */
    fun pickFastestUrl(url: String): String {
        val urls = candidateUrls(url)
        if (urls.isEmpty()) return url
        return rankByLatency(urls).firstOrNull() ?: urls.first()
    }

    private fun applyDownloadHeaders(conn: HttpURLConnection) {
        conn.setRequestProperty("Referer", "https://www.bilibili.com/")
        conn.setRequestProperty(
            "User-Agent",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        )
    }

    /**
     * 下载 APK 到 [downloadDir]，返回本地文件。**调用方负责放到 [AppExecutors.io]**。
     *
     * 先对链接池并发测速（[rankByLatency]），用耗时最短的镜像下载；该链接在
     * 下载中途失败时，按测速名次依次换下一条，而不是把一次失败直接抛给用户。
     * 全部链接都失败时才抛出最后一个异常。
     *
     * 先写 `.tmp` 再改名：下载中断时不会留下一个"看起来完整"的半截 APK，
     * 否则系统安装器会报"解析软件包出错"，用户完全无法理解发生了什么。
     *
     * 已存在同版本的完整文件就直接复用，避免用户重试时白下载一遍。
     *
     * 用流式读取替代 `getBytes().writeBytes()`：APK 动辄几十 MB，一次性驻留内存
     * 既容易 OOM，也无法向通知栏报告进度。[onProgress] 在每读到一块数据时回调，
     * 百分比为 0..100（长度未知时为 -1）。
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
            var downloaded = 0L
            conn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    var len: Int
                    while (input.read(buffer).also { len = it } != -1) {
                        output.write(buffer, 0, len)
                        downloaded += len
                        if (onProgress != null) {
                            val pct = if (total > 0) (downloaded * 100L / total).toInt().coerceIn(0, 100) else -1
                            onProgress(pct)
                        }
                    }
                }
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
