package com.tilixibiesi.data

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog

import android.app.Application
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.system.Os
import android.system.OsConstants

import java.io.File

/**
 * 回收登录 WebView 留下的持久化垃圾。
 *
 * ## 它服务的场景
 * 「我的」页扫码登录会开一个一次性 WebView：拿到 Cookie 后就 `destroy()`。
 * 但 WebView 内核在 App 私有目录里留的东西不会随 `destroy()` 消失：
 * - `app_webview/` 目录：Cookie / LocalStorage / Web Data / GPUCache，以及
 *   `metrics/`、`prefs/` —— 内核进程**在 App 退到后台后仍会继续写**，只增不减
 * - `app_textures/`、`app_tmpdir…`：纹理与临时目录
 * - `databases/webview.db`、`webviewCache.db`
 *
 * 所以这个类做两件事：回收这些垃圾，以及在登录流程结束后抹掉凭据残留。
 *
 * ## 清理节奏（这段逻辑本身是对的，别改）
 * `destroy()` 之后内核可能还在写，单次删不干净，因此采用
 * "800ms 起跑 → 每 3 秒一轮 → 最多 24 轮（约 72 秒）→ 连续 4 轮没东西可删就提前收工"。
 *
 * ## 删除范围（白名单，不是整个 dataDir）
 * 早期实现遍历 `dataDir` 全部子项递归删除，只对 `files/` 做了例外。那种写法
 * 的安全性依赖"目录里恰好没有宝贵数据"，而不是"逻辑上不会碰宝贵数据"：
 * `code_cache/`（ART 的 JIT/AOT 输出）被整目录删除、`databases/` 与 `no_backup/`
 * 无差别清空，将来任何功能只要把私有数据放进这些目录，就会在**每个冷启动**被静默抹掉。
 * 现在只删下面这张显式白名单里的东西，`files/` 一律不碰。
 */
object WebViewMetricsCleaner {

    private const val TAG = "WebViewMetricsCleaner"

    private const val INTERVAL_MS = 3_000L
    private const val MAX_ROUNDS = 24
    private const val IDLE_ROUNDS = 4
    private const val FIRST_DELAY_MS = 800L

    /**
     * 允许删除的顶层目录名。
     *
     * - `app_webview`/`app_textures`：WebView 内核自己的数据目录
     * - `app_tmpdir` 开头：内核临时目录（不同 ROM 命名略有差异，见 [isTempDir]）
     *
     * 这里**故意**不包含 `files`、`databases`、`no_backup`、`code_cache`、`cache`：
     * 它们属于应用自身数据，清理 WebView 不应该顺手处理。
     */
    private val DIR_WHITELIST = setOf("app_webview", "app_textures")

    private val DB_WHITELIST = setOf("webview.db", "webviewCache.db")

    private val handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var roundsLeft = 0
    @Volatile private var idleRounds = 0

    fun onForeground() {
        handler.removeCallbacksAndMessages(null)
        roundsLeft = 0
        idleRounds = 0
    }

    fun onBackground(app: Application) {
        schedule(app, MAX_ROUNDS)
    }

    private fun schedule(app: Application, rounds: Int) {
        handler.removeCallbacksAndMessages(null)
        roundsLeft = rounds
        idleRounds = 0
        postNext(app, FIRST_DELAY_MS)
    }

    private fun postNext(app: Application, delayMs: Long) {
        if (roundsLeft <= 0 || idleRounds >= IDLE_ROUNDS) return
        handler.postDelayed({
            if (roundsLeft <= 0) return@postDelayed
            roundsLeft--
            AppExecutors.io.execute {
                val deleted = purge(app.applicationContext)
                handler.post {
                    if (roundsLeft <= 0) return@post
                    if (deleted) idleRounds = 0 else idleRounds++
                    postNext(app, INTERVAL_MS)
                }
            }
        }, delayMs)
    }

    fun purge(context: Context): Boolean {
        return try {
            val app = context.applicationContext
            var deleted = purgeDataDir(app, File(app.applicationInfo.dataDir))
            if (purgeDeviceProtected(app)) deleted = true
            deleted
        } catch (_: Throwable) {
            AppLog.d(TAG, "清理 WebView 缓存失败")
            false
        }
    }

    private fun purgeDeviceProtected(app: Context): Boolean {
        // createDeviceProtectedStorageContext 是 API 24+，低版本没有"设备加密存储"的概念
        if (Build.VERSION.SDK_INT < 24) return false
        var deleted = false
        val deContext = runCatching { app.createDeviceProtectedStorageContext() }.getOrNull() ?: return false
        for (dir in arrayOf(deContext.cacheDir, deContext.codeCacheDir)) {
            val children = dir?.listFiles() ?: continue
            for (child in children) {
                // 只清理 WebView 自己的产物，别把整个 cache/code_cache 清空
                if (!isWebViewArtifact(child.name)) continue
                if (deleteNode(child)) deleted = true
            }
        }
        return deleted
    }

    /** 按白名单清理 `dataDir` 下的 WebView 产物。 */
    private fun purgeDataDir(context: Context, dataDir: File): Boolean {
        val children = dataDir.listFiles() ?: return false
        var deleted = false
        for (child in children) {
            if (isSymlink(child)) continue
            when {
                child.isDirectory && isWebViewDir(child.name) -> {
                    if (deleteNode(child)) deleted = true
                }
                child.name == "databases" -> {
                    // databases/ 里只有 webview 相关的几个库是本次要清的
                    if (purgeWebViewDatabases(child)) deleted = true
                }
            }
        }
        return deleted
    }

    private fun purgeWebViewDatabases(dir: File): Boolean {
        var deleted = false
        val files = dir.listFiles() ?: return false
        for (file in files) {
            if (file.name !in DB_WHITELIST) continue
            if (deleteNode(file)) deleted = true
        }
        return deleted
    }

    private fun isWebViewDir(name: String): Boolean =
        name in DIR_WHITELIST || isTempDir(name)

    /** `app_tmpdir`、`app_tmpdir-1`、`app_tmpdir.xxx` 都算 WebView 的临时目录。 */
    private fun isTempDir(name: String): Boolean =
        name == "app_tmpdir" || name.startsWith("app_tmpdir-") || name.startsWith("app_tmpdir.")

    private fun isWebViewArtifact(name: String): Boolean =
        name in DIR_WHITELIST || name in DB_WHITELIST || isTempDir(name)

    private fun deleteNode(node: File): Boolean {
        if (!node.exists()) return false
        if (node.isDirectory && !isSymlink(node)) {
            node.listFiles()?.forEach { deleteNode(it) }
        }
        node.delete()
        return !node.exists()
    }

    /**
     * 用 `lstat` 判断符号链接。
     *
     * 不用 `java.nio.file.Files.isSymbolicLink`：那是 API 26+（且 nio.file 在更老
     * 系统上根本没有）。`android.system.Os.lstat` 从 API 21 就可用；它按
     * "不跟随链接"的方式取元数据，所以符号链接本身也会被看到。
     *
     * 文件不存在 / 无权限时 lstat 会抛 ErrnoException，按"不是符号链接"处理——
     * 与旧实现 catch 后返回 false 的语义一致。
     */
    private fun isSymlink(f: File): Boolean =
        try {
            val stat = Os.lstat(f.absolutePath)
            OsConstants.S_ISLNK(stat.st_mode)
        } catch (_: Throwable) {
            AppLog.d(TAG, "判断符号链接失败")
            false
        }

    /**
     * 登录流程结束后立即清一次（不等后台轮询）。
     *
     * 这次调用的价值在于"抹掉凭据残留"：Cookie 虽然由
     * [android.webkit.CookieManager.removeAllCookies] 负责，但内核的
     * `app_webview/` 里还会留下 LocalStorage / Web Data 等其它痕迹。
     */
    fun purgeWebViewArtifacts(context: Context) {
        try {
            val app = context.applicationContext
            val dataDir = File(app.applicationInfo.dataDir)
            bestEffort { purgeDataDir(app, dataDir) }
            for (db in DB_WHITELIST) {
                bestEffort { app.deleteDatabase(db) }
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "清理缓存目录失败: ${e.message}")
        }
    }
}
