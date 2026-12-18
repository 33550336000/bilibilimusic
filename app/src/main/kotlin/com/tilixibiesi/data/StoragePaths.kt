package com.tilixibiesi.data

import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter

import android.content.Context

import java.io.File

/**
 * 存储根目录的解析与迁移。
 *
 * 项目所有用户数据都放在一个可配置的"根目录"下（默认 [MAIN_ROOT] = `/sdcard/.Path/system/axeron/long/Android`），
 * 目录结构见 [AppPaths]。允许用户把整个根换到别的位置（[applyNewRoot]），迁移是
 * "先全量复制到新位置 → 校验文件数 → 标记写入并回读校验 → 最后才删旧目录"，
 * 任何一步失败都会保留原目录，不会出现"标记指向已被删掉的目录"的中间态。
 *
 * 除 [EXTRA_STORAGE_ROOT] 等几个从外部 Intent 传入的键之外，本类不关心具体子目录，
 * 拼接路径请用 [AppPaths] 里的常量/方法，不要在这里加业务路径。
 */
object StoragePaths {

    private const val TAG = "StoragePaths"
    const val EXTRA_STORAGE_ROOT = "storage_root"

    const val EXTRA_COPY_FROM = "copy_from"

    const val EXTRA_COPY_TO = "copy_to"

    const val MAIN_ROOT = "/sdcard/.Path/system/axeron/long/Android"

    @Volatile
    var currentRoot: String = MAIN_ROOT
        private set

    internal fun setRoot(newRoot: String) {
        currentRoot = newRoot.trimEnd('/').takeIf { it.isNotEmpty() } ?: MAIN_ROOT
    }

    /**
     * 存储根变更后的通知钩子。
     *
     * ### 为什么需要它
     * 有些缓存把「绝对路径」记在内存里（例如 [com.tilixibiesi.util.CacheManager] 的音频索引
     * 与音质索引）。换根之后旧目录会被 [applyNewRoot] 末尾删掉，那些索引就全部指向
     * 已不存在的文件；而它们的"未建立"判据是 `== null`，索引非空便**永远不会重建**，
     * 表现为整个进程生命周期内所有本地缓存"消失"、每首歌都重新走网络。
     *
     * ### 为什么用回调而不是直接调用
     * 本类在 `data` 包，`CacheManager` 在 `util` 包。直接调用会让 `data` 反向依赖 `util`，
     * 破坏现有分层（`util` 依赖 `data`）。所以这里只暴露钩子，由 `MyApplication` 在启动时
     * 注册"根变了要做什么"。
     *
     * 回调在 [applyNewRoot] **成功切根之后**执行（此时 [currentRoot] 已是新值、旧目录
     * 也已删除），运行在主线程。回调里若重新扫描目录，看到的就是新根的内容。
     */
    private val rootChangeListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    fun addRootChangeListener(listener: () -> Unit) {
        rootChangeListeners.addIfAbsent(listener)
    }

    private fun notifyRootChanged() {
        rootChangeListeners.forEach { listener ->
            runCatching { listener() }
                .onFailure { AppLog.d(TAG, "存储根变更回调失败: ${it.message}") }
        }
    }

    fun root(): String = currentRoot

    fun resolveRead(relativePath: String): File = File(currentRoot, relativePath)

    fun resolveWrite(relativePath: String): File = File(currentRoot, relativePath)

    @Synchronized
    fun applyNewRoot(context: Context, newRoot: String): Boolean {
        val normalized = normalizeRoot(newRoot) ?: return false
        if (normalized == currentRoot) return true

        val from = File(currentRoot)
        val to = File(normalized)

        if (from.exists()) {
            // 配置随目录一起搬：这里只是"先铺一份到目标"，真正的落盘在 setRoot 之后
            migrateActiveConfig(from, to)

            val copied = try {
                copyRecursivelyNoOverwrite(from, to)
            } catch (e: Exception) {
                AppLog.d(TAG, "存储根目录迁移失败，保留原目录: ${e.message}")
                return false
            }
            if (!copied) {
                AppLog.d(TAG, "存储根目录迁移不完整，保留原目录")
                return false
            }
            val srcCount = countFiles(from)
            val dstCount = countFiles(to)
            if (srcCount < 0 || dstCount < srcCount) {
                AppLog.d(TAG, "迁移校验未通过（源 $srcCount / 目标 $dstCount），保留原目录")
                return false
            }
        }

        // 顺序：先让新根生效且标记落盘成功，再删旧目录。
        // 反过来的话，标记写失败时 App 会指向一个已经被删掉的旧根，数据就真的没了。
        if (!setRoot(context, normalized)) {
            AppLog.d(TAG, "存储根标记写入失败，保留原目录: $normalized")
            return false
        }

        if (from.exists() && from.absolutePath != to.absolutePath) {
            runCatching { from.deleteRecursively() }
                .onFailure { AppLog.d(TAG, "删除旧存储目录失败: ${it.message}") }
        }
        // 旧根已删，内存里任何按绝对路径记下的索引都失效了，必须让持有者重建。
        // 放在删旧目录之后：回调里若重新扫描目录，看到的就是新根的内容。
        notifyRootChanged()
        return true
    }

    /**
     * 把配置文件搬到新根。
     *
     * 两个要点：
     * 1. 必须先搬再复制目录，否则 [copyRecursivelyNoOverwrite] 会因为目标已存在而跳过，
     *    留下旧根那份过期的配置；
     * 2. 必须用 [AtomicFileWriter]，不能直接 `copyTo`：中途被杀会留下截断的 JSON，
     *    [RootPrefs] 只会把它判定为"损坏"然后从空配置启动，用户的设置全丢。
     */
    private fun migrateActiveConfig(from: File, to: File) {
        val rel = PrefsManager.CONFIG_REL_PATH
        val src = File(from, rel)
        if (!src.isFile) return
        val dst = File(to, rel)
        val text = runCatching { src.readText() }.getOrElse {
            AppLog.d(TAG, "读取待迁移配置失败: ${it.message}")
            return
        }
        if (!AtomicFileWriter.writeText(dst, text)) {
            AppLog.d(TAG, "迁移配置文件失败: ${dst.absolutePath}")
        }
    }

    private fun countFiles(dir: File): Int {
        if (!dir.exists()) return 0
        if (dir.isFile) return 1
        val children = dir.listFiles() ?: return -1
        var count = 0
        for (child in children) {
            val n = countFiles(child)
            if (n < 0) return -1
            count += n
        }
        return count
    }

    private fun setRoot(context: Context, newRoot: String): Boolean {
        if (!PrefsManager.reinit(context, newRoot)) return false
        currentRoot = newRoot
        return true
    }

    fun copyFileTo(sourcePath: String, destPath: String): Boolean {
        val src = File(sourcePath)
        val dst = File(destPath)
        if (!src.exists()) return false
        return try {
            if (src.isFile) {
                dst.parentFile?.mkdirs()
                src.copyTo(dst, overwrite = true)
                true
            } else {
                copyRecursivelyNoOverwrite(src, dst)
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "复制文件失败: ${e.message}")
            false
        }
    }

    private fun normalizeRoot(path: String?): String? {
        if (path.isNullOrBlank()) return null
        return path.trimEnd('/')
    }

    private fun copyRecursivelyNoOverwrite(src: File, dst: File): Boolean {
        if (src.isDirectory) {
            val children = src.listFiles() ?: return false
            var ok = true
            for (child in children) {
                if (!copyRecursivelyNoOverwrite(child, File(dst, child.name))) ok = false
            }
            return ok
        }
        if (src.isFile) {
            if (dst.exists()) return true
            dst.parentFile?.mkdirs()
            return runCatching { src.copyTo(dst, overwrite = false); true }
                .onFailure { AppLog.d(TAG, "复制 ${src.name} 失败: ${it.message}") }
                .getOrDefault(false)
        }
        return true
    }
}
