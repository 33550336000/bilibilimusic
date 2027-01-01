package com.tilixibiesi.data

import com.tilixibiesi.util.AppLog

import android.content.Context

import java.io.File

/**
 * 偏好存储的初始化入口与全局句柄。
 * 必须在 [MyApplication.onCreate] 先调 [init]，之后通过 [main] / [language] 取 [Prefs]；
 * 两份文件分开以便语言包独立于其它设置加载。当前存储根记在 `filesDir/storage_root`
 * 标记文件里（不能用 Prefs 自记，避免循环依赖），换根经 [reinit]；业务代码勿直接 new RootPrefs。
 */
object PrefsManager {

    private const val TAG = "PrefsManager"

    const val CONFIG_REL_PATH = "system/AppConfig.json"

    const val LANGUAGE_REL_PATH = "system/AppLanguage.json"

    /** 记录当前存储根的标记文件（与 Intent extra 同名）。 */
    internal const val SWITCH_RECORD_FILE_NAME = StoragePaths.EXTRA_STORAGE_ROOT

    @Volatile
    private var initialized = false

    @Volatile
    private var mainPrefs: RootPrefs? = null

    @Volatile
    private var languagePrefs: RootPrefs? = null

    @Volatile
    var rootPath: String = StoragePaths.MAIN_ROOT
        private set

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return

            val app = context.applicationContext
            val root = resolveRoot(app)
            StoragePaths.setRoot(root)
            rootPath = root

            mainPrefs = RootPrefs { File(root, CONFIG_REL_PATH) }
            languagePrefs = RootPrefs { File(root, LANGUAGE_REL_PATH) }
            initialized = true
        }
    }

    private fun resolveRoot(context: Context): String {
        val record = runCatching { context.getFileStreamPath(SWITCH_RECORD_FILE_NAME) }.getOrNull()
            ?: return StoragePaths.MAIN_ROOT
        if (!record.isFile) return StoragePaths.MAIN_ROOT
        val saved = runCatching { record.readText().trim() }.getOrNull()
        return saved?.trimEnd('/')?.takeIf { it.isNotEmpty() } ?: StoragePaths.MAIN_ROOT
    }

    private fun switchRecordFile(context: Context): File =
        File(context.filesDir, SWITCH_RECORD_FILE_NAME)

    fun main(): Prefs = mainPrefs ?: error("PrefsManager 尚未初始化，请先在 Application 中调用 init()")

    fun language(): Prefs =
        languagePrefs ?: error("PrefsManager 尚未初始化，请先在 Application 中调用 init()")

    /**
     * 切换存储根并重建两份配置。
     * 必须先落盘并回读校验标记，确认成功后才重建 Prefs：[StoragePaths.applyNewRoot] 依据
     * 返回值 true 删除旧目录，标记写失败却返回 true 会导致指向已删旧路径、数据丢失。
     * @return 标记是否写入且回读一致；失败时内存状态不变。
     */
    @Synchronized
    fun reinit(context: Context, newRoot: String): Boolean {
        val app = context.applicationContext
        val target = newRoot.trimEnd('/').takeIf { it.isNotEmpty() } ?: StoragePaths.MAIN_ROOT
        val saved = runCatching {
            val f = switchRecordFile(app)
            f.parentFile?.mkdirs()
            f.writeText(target)
            f.isFile && f.readText().trim() == target
        }.onFailure { AppLog.d(TAG, "保存存储根失败: ${it.message}") }
            .getOrDefault(false)
        if (!saved) return false

        initialized = false
        init(app)
        return true
    }
}
