package com.tilixibiesi.data

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper

import java.io.File
import java.nio.file.Files

object WebViewMetricsCleaner {

    private const val TAG = "WebViewMetricsCleaner"

    private const val DIR = "app_webview"

    private const val SHARED_PREFS_DIR = "shared_prefs"

    private const val FILES_DIR = "files"

    val APP_PREFS = arrayOf(
        "MusicPlayerPrefs.xml",
        "app_settings.xml",
        "language_prefs.xml"
    )
    private val KEEP = APP_PREFS.toSet()

    /*
     * 清理节奏的取值理由：
     * WebView 的内核进程在 App 退到后台后还会继续写各自的 metrics/prefs 目录，
     * 过早删除会被它重新写出来，所以采用"短间隔、多轮次、连续空转就停"的轮询：
     * - FIRST_DELAY_MS 800ms：等 WebView 先写完第一波
     * - INTERVAL_MS 3s + MAX_ROUNDS 24：最长盯 72 秒左右
     * - IDLE_ROUNDS 4：连续 4 轮没东西可删就认为写完了，提前收工
     */
    private const val INTERVAL_MS = 3_000L
    private const val MAX_ROUNDS = 24
    private const val IDLE_ROUNDS = 4
    private const val FIRST_DELAY_MS = 800L

    private val handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile private var roundsLeft = 0
    @Volatile private var idleRounds = 0

    private val listeners = java.util.concurrent.CopyOnWriteArrayList<AppBackgroundListener>()

    fun addBackgroundListener(listener: AppBackgroundListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeBackgroundListener(listener: AppBackgroundListener) {
        listeners.remove(listener)
    }

    fun onForeground() {
        handler.removeCallbacksAndMessages(null)
        roundsLeft = 0
        idleRounds = 0
    }

    fun onBackground(app: Application) {
        for (listener in listeners) {
            runCatching { listener.onAppBackground() }
        }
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
            var deleted = aggressiveDelete(File(app.applicationInfo.dataDir))
            if (purgeDeviceProtected(app)) deleted = true
            deleted
        } catch (_: Exception) {
            AppLog.d(TAG, "清理 WebView 缓存失败")
            false
        }
    }

    private fun purgeDeviceProtected(app: Context): Boolean {
        var deleted = false
        val deContext = runCatching { app.createDeviceProtectedStorageContext() }.getOrNull() ?: return false
        for (dir in arrayOf(deContext.cacheDir, deContext.codeCacheDir)) {
            val children = dir?.listFiles() ?: continue
            for (child in children) {
                if (deleteNode(child)) deleted = true
            }
        }
        return deleted
    }

    private fun aggressiveDelete(dataDir: File): Boolean {
        val children = dataDir.listFiles() ?: return false
        var deleted = false
        for (child in children) {
            if (child.name == SHARED_PREFS_DIR) {
                if (sweepSharedPrefs(child)) deleted = true
                continue
            }
            if (isSymlink(child)) continue
            if (child.name == FILES_DIR) {
                if (sweepFilesDir(child)) deleted = true
                continue
            }
            if (deleteNode(child)) deleted = true
        }
        return deleted
    }

    /**
     * `files/` 里只有存储根标记（[PrefsManager.SWITCH_RECORD_FILE_NAME]）需要保住。
     *
     * 本类会把 `dataDir` 的子项整个删掉。用户切换过存储根之后，标记一旦被删，
     * 下次启动会回落到默认根 `/sdcard/.Path`——用户会觉得数据凭空消失。
     * 所以这里不整目录删，只删掉除标记以外的子项。
     */
    private fun sweepFilesDir(dir: File): Boolean {
        val files = dir.listFiles() ?: return false
        var deleted = false
        for (f in files) {
            if (f.name == PrefsManager.SWITCH_RECORD_FILE_NAME) continue
            if (deleteNode(f)) deleted = true
        }
        return deleted
    }

    private fun sweepSharedPrefs(prefsDir: File): Boolean {
        val files = prefsDir.listFiles() ?: return false
        var deleted = false
        for (f in files) {
            if (f.isFile && f.name in KEEP) continue
            if (deleteNode(f)) deleted = true
        }
        return deleted
    }

    private fun deleteNode(node: File): Boolean {
        if (!node.exists()) return false
        if (node.isDirectory && !isSymlink(node)) {
            node.listFiles()?.forEach { deleteNode(it) }
        }
        node.delete()
        return !node.exists()
    }

    private fun isSymlink(f: File): Boolean =
        try {
            Files.isSymbolicLink(f.toPath())
        } catch (_: Exception) {
            AppLog.d(TAG, "判断符号链接失败")
            false
        }

    fun purgeWebViewArtifacts(context: Context) {
        try {
            val app = context.applicationContext
            val dataDir = File(app.applicationInfo.dataDir)
            runCatching { deleteNode(File(dataDir, DIR)) }
            runCatching { sweepSharedPrefs(File(dataDir, SHARED_PREFS_DIR)) }
            runCatching { app.deleteDatabase("webview.db") }
            runCatching { app.deleteDatabase("webviewCache.db") }
            runCatching<Unit> {
                app.cacheDir.listFiles()?.forEach { it.deleteRecursively() }
            }
        } catch (e: Exception) { AppLog.d(TAG, "清理缓存目录失败: ${e.message}") }
    }
}

fun interface AppBackgroundListener {
    fun onAppBackground()
}
