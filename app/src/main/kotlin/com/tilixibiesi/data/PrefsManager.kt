package com.tilixibiesi.data

import com.tilixibiesi.util.AppLog

import android.content.Context

import java.io.File

/**
 * 偏好存储的初始化入口与全局句柄。
 *
 * 必须在 [MyApplication.onCreate] 里先调用 [init]，之后任何地方都通过
 * [main] / [language] 取 [Prefs] 读写。分成两份文件是为了让"语言包"能独立于
 * 其它设置单独加载（语言文件比配置文件大、而且要在 UI inflate 之前就绪）。
 *
 * ## 存储根
 * 用户可以把数据目录整体换到别的位置。当前根目录记录在 `filesDir/storage_root`
 * 这个小文件里（不能用 Prefs 自己记录，否则会循环依赖），启动时 [resolveRoot]
 * 读它来决定两份配置文件的落点；换根通过 [reinit] 完成。
 *
 * 业务代码不要直接 new RootPrefs，也不要自己拼配置文件路径。
 */
object PrefsManager {

    private const val TAG = "PrefsManager"

    const val CONFIG_REL_PATH = "system/AppConfig.json"

    const val LANGUAGE_REL_PATH = "system/AppLanguage.json"

    /** 记录当前存储根的标记文件（与 Intent extra 同名，历史原因保持一致）。 */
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

    /** 存储根是否被用户改到了默认根以外。清理逻辑据此决定要不要保住那条记录。 */
    internal fun hasCustomRoot(context: Context): Boolean =
        resolveRoot(context.applicationContext) != StoragePaths.MAIN_ROOT

    fun main(): Prefs = mainPrefs ?: error("PrefsManager 尚未初始化，请先在 Application 中调用 init()")

    fun language(): Prefs =
        languagePrefs ?: error("PrefsManager 尚未初始化，请先在 Application 中调用 init()")

    /**
     * 切换存储根并重建两份配置。
     *
     * **写法顺序很重要**：先把标记落盘并回读校验，确认真的写进去了才重建 Prefs。
     * 调用方（[StoragePaths.applyNewRoot]）会在返回 true 之后才删除旧目录；
     * 如果标记写失败却仍然返回 true，App 就会指向一个"记录着旧路径、旧路径已被删掉"
     * 的状态，用户数据等于凭空消失。
     *
     * @return 标记是否写入成功并回读一致。失败时内存状态保持原样。
     */
    @Synchronized
    fun reinit(context: Context, newRoot: String): Boolean {
        val app = context.applicationContext
        val target = newRoot.trimEnd('/').takeIf { it.isNotEmpty() } ?: StoragePaths.MAIN_ROOT
        val saved = runCatching {
            val f = switchRecordFile(app)
            f.parentFile?.mkdirs()
            f.writeText(target)
            // 回读校验：写成功但内容不对（例如被别的进程/清理任务删掉）同样算失败
            f.isFile && f.readText().trim() == target
        }.onFailure { AppLog.d(TAG, "保存存储根失败: ${it.message}") }
            .getOrDefault(false)
        if (!saved) return false

        initialized = false
        init(app)
        return true
    }
}
