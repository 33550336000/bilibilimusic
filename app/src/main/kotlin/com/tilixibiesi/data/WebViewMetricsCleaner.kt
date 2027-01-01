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

/** 回收登录 WebView 留下的持久化产物，供 [onBackground] 轮询与 [purgeWebViewArtifacts] 调用。
 *
 * 「我的」页扫码登录的一次性 WebView destroy() 后，内核仍会在后台继续写
 * `app_webview/`、`app_textures/`、`app_tmpdir*` 与 `databases/webview*.db`，故退到后台后按
 * 800ms 起跑 → 每 3 秒一轮 → 最多 24 轮 → 连续 4 轮无可删即停的节奏清理。
 *
 * 删除范围限定为白名单（[DIR_WHITELIST] / [DB_WHITELIST] / [isTempDir]），
 * 不碰 `files`、`databases` 中非 WebView 库、`no_backup`、`code_cache`、`cache` 等应用自身数据。
 */
object WebViewMetricsCleaner {

    private const val TAG = "WebViewMetricsCleaner"

    private const val INTERVAL_MS = 3_000L
    private const val MAX_ROUNDS = 24
    private const val IDLE_ROUNDS = 4
    private const val FIRST_DELAY_MS = 800L

    /** 允许删除的顶层目录名（WebView 内核数据/临时目录）；
     * 故意不含 `files`/`databases`/`no_backup`/`code_cache`/`cache`，它们属于应用自身数据。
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
        // createDeviceProtectedStorageContext 为 API 24+，低版本无设备加密存储。
        if (Build.VERSION.SDK_INT < 24) return false
        var deleted = false
        val deContext = runCatching { app.createDeviceProtectedStorageContext() }.getOrNull() ?: return false
        for (dir in arrayOf(deContext.cacheDir, deContext.codeCacheDir)) {
            val children = dir?.listFiles() ?: continue
            for (child in children) {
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

    /** `app_tmpdir`、`app_tmpdir-1`、`app_tmpdir.xxx` 均视为 WebView 临时目录。 */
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

    /** 用 [Os.lstat] 不跟随链接地判断符号链接（API 21+ 可用；java.nio.file 需 API 26+）；
     * 文件不存在或无权限时按「不是符号链接」处理。
     */
    private fun isSymlink(f: File): Boolean =
        try {
            val stat = Os.lstat(f.absolutePath)
            OsConstants.S_ISLNK(stat.st_mode)
        } catch (_: Throwable) {
            AppLog.d(TAG, "判断符号链接失败")
            false
        }

    /** 登录流程结束后立即清一次（不等后台轮询），抹掉 CookieManager.removeAllCookies 之外的
     * LocalStorage / Web Data 等凭据残留。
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
