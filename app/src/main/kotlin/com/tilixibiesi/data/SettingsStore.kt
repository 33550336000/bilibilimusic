package com.tilixibiesi.data

import com.tilixibiesi.R
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.bestEffort
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import com.tilixibiesi.util.ContextUtils
import com.tilixibiesi.util.ToastUtils
import org.json.JSONObject

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap

import java.io.File
import java.io.InputStream

/**
 * 「设置」的导入导出（不是设置本身的存储）。
 *
 * 把用户在设置页调好的那一堆选项序列化成一份 `system/Settings.json`，
 * 用户可以导出、备份、换机导入。与 [SpUtils] 的关系是：
 * - [SpUtils] 是设置项的**真实存储**（每改一次立即写 Prefs）
 * - 本类是设置项的**快照**，只读 [SpUtils] 汇总成 JSON，或读 JSON 回写 [SpUtils]
 *
 * 导出/导入不再逐项手写映射：参与导出的项由 [SettingsSchema.exportEntries] 决定
 * （表项里填了 `exportKey`），新增设置项时只需在 [SettingsSchema] 里补 `exportKey`
 * 与 [SpUtils] 的读写方法，[saveToFile] / [applyJson] 自动覆盖。`language` 由
 * [LanguageUtils] 单独存储，在这里显式保留原分支。
 */
object SettingsStore {

    private const val TAG = "SettingsStore"

    private const val SETTINGS_JSON_PATH_REL = "system/Settings.json"

    fun settingsFile(): File = StoragePaths.resolveRead(SETTINGS_JSON_PATH_REL)

    fun deleteSettingsFile() {
        bestEffort { settingsFile().takeIf { it.exists() }?.delete() }
    }

    fun saveLanguage(langCode: String) {
        try {
            val file = settingsFile()
            if (file.exists()) {
                val json = JSONObject(file.readText())
                json.put(SettingsSchema.LANGUAGE_EXPORT_KEY, langCode)
                AtomicFileWriter.writeText(file, json.toString())
            }
        } catch (_: Exception) { AppLog.d(TAG, "保存语言设置失败") }
    }

    fun saveToFile(context: Context) {
        try {
            val json = JSONObject()
            for (entry in SettingsSchema.exportEntries) {
                val value = SpUtils.readEntry(context, entry)
                json.put(entry.exportKey!!, SettingsSchema.encodeExportValue(entry, value))
                // language 不属于 SpUtils 存储，旧实现就排在 show_today_duration 之后；
                // 这里按同样的位置单独写入，保持导出 JSON 的字段顺序与旧版一致。
                if (entry.key == SettingsSchema.KEY_SHOW_TODAY_DURATION) {
                    json.put(SettingsSchema.LANGUAGE_EXPORT_KEY, LanguageUtils.getLanguage(context))
                }
            }
            // 兜底：万一将来从导出表里移走 show_today_duration，language 也绝不能丢
            if (!json.has(SettingsSchema.LANGUAGE_EXPORT_KEY)) {
                json.put(SettingsSchema.LANGUAGE_EXPORT_KEY, LanguageUtils.getLanguage(context))
            }

            val file = settingsFile()
            file.parentFile?.mkdirs()
            AtomicFileWriter.writeText(file, json.toString())
            ToastUtils.show(context, LanguageUtils.getString(context, R.string.toast_settings_saved))
        } catch (e: Exception) {
            AppLog.d(TAG, "保存默认设置失败: ${e.message}")
            ToastUtils.show(context, LanguageUtils.getString(context, R.string.toast_save_failed, e.message))
        }
    }

    fun loadFromFile(context: Context): Boolean {
        val json = readSettingsJson() ?: return false
        return applyJson(context, json)
    }

    fun loadFromFileAsync(context: Context, onDone: ((Boolean) -> Unit)? = null) {
        val appContext = context.applicationContext ?: context
        AppExecutors.io.execute {
            val json = readSettingsJson()
            val mainHandler = Handler(Looper.getMainLooper())
            mainHandler.post {
                val ok = if (json == null) false else applyJson(appContext, json)
                onDone?.invoke(ok)
            }
        }
    }

    private fun readSettingsJson(): JSONObject? {
        val file = settingsFile()
        if (!file.exists()) return null
        return try {
            JSONObject(file.readText())
        } catch (e: Exception) {
            AppLog.d(TAG, "解析默认设置文件失败: ${e.message}")
            null
        }
    }

    private fun applyJson(context: Context, json: JSONObject): Boolean {
        return try {
            for (entry in SettingsSchema.exportEntries) {
                val exportKey = entry.exportKey!!
                if (entry.key == SettingsSchema.KEY_SEARCH_BUTTON_Y) continue
                if (entry.key == SettingsSchema.KEY_SEARCH_BUTTON_X) {
                    // 旧实现要求 x/y 成对出现：只写一个时整对跳过，避免按钮落到 (x, -1)
                    if (json.has(exportKey) && json.has(SettingsSchema.SEARCH_BUTTON_Y.exportKey!!)) {
                        val x = SettingsSchema.decodeExportValue(entry, json) as Float
                        val y = SettingsSchema.decodeExportValue(SettingsSchema.SEARCH_BUTTON_Y, json) as Float
                        SpUtils.saveSearchButtonPosition(context, x, y)
                    }
                    continue
                }
                if (!json.has(exportKey)) continue
                val decoded = SettingsSchema.decodeExportValue(entry, json)
                if (entry.type == SettingsSchema.ValueType.STRING_SET && decoded == null) continue
                if (entry.key == SettingsSchema.KEY_DEFAULT_BACKGROUND ||
                    entry.key == SettingsSchema.KEY_DEFAULT_BACKGROUND_PORTRAIT ||
                    entry.key == SettingsSchema.KEY_DEFAULT_BACKGROUND_LANDSCAPE
                ) {
                    // 背景路径只存文件名（旧实现走 saveDefaultBackgroundXxx 的截断逻辑）
                    SpUtils.writeBackgroundName(context, entry, decoded as String)
                } else {
                    SpUtils.writeEntry(context, entry, decoded)
                }
            }

            // language 保留原分支，且仍放在最后处理：前面的字段若类型不对会先抛异常
            // 整体返回 false，语言不会被改掉（旧实现的顺序语义）。
            val languageKey = SettingsSchema.LANGUAGE_EXPORT_KEY
            if (json.has(languageKey)) {
                val savedLang = json.getString(languageKey)
                if (savedLang != LanguageUtils.getLanguage(context)) {
                    val activity = ContextUtils.unwrapActivity(context)
                    if (activity != null) {
                        LanguageUtils.setAppLanguage(activity, savedLang)
                    } else {
                        LanguageUtils.saveLanguage(context, savedLang)
                    }
                }
            }
            true
        } catch (e: Exception) {
            AppLog.d(TAG, "应用默认设置失败: ${e.message}")
            false
        }
    }

    fun copyDefaultBackground(context: Context, srcUri: Uri, namePrefix: String = AppPaths.DEFAULT_BG_PORTRAIT_PREFIX): String? {
        return try {
            val dir = ensureDefaultBgDir(context) ?: return null
            val inputStream = context.contentResolver.openInputStream(srcUri) ?: return null
            inputStream.use { input ->
                writeBackgroundFile(dir, input, namePrefix, resolveExtension(context, srcUri))
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "复制默认背景失败: ${e.message}")
            null
        }
    }

    /** 把已有背景文件复制成另一方向的背景（统一横竖屏背景用）。 */
    fun copyDefaultBackgroundFile(context: Context, srcFile: File, namePrefix: String): String? {
        if (!srcFile.isFile) return null
        return try {
            val dir = ensureDefaultBgDir(context) ?: return null
            val ext = srcFile.extension.lowercase().takeIf {
                it.isNotEmpty() && it.length <= 5 && it.all { c -> c.isLetterOrDigit() }
            } ?: "img"
            srcFile.inputStream().use { input ->
                writeBackgroundFile(dir, input, namePrefix, ext)
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "复制默认背景文件失败: ${e.message}")
            null
        }
    }

    private fun ensureDefaultBgDir(context: Context): File? {
        val dir = AppPaths.defaultBackgroundDir()
        if (!dir.exists() && !dir.mkdirs()) {
            ToastUtils.show(context, LanguageUtils.getString(context, R.string.toast_cannot_create_dir))
            return null
        }
        return dir
    }

    private fun writeBackgroundFile(
        dir: File,
        input: InputStream,
        namePrefix: String,
        ext: String
    ): String? {
        val destFile = File(dir, "$namePrefix.$ext")
        val ok = AtomicFileWriter.write(destFile) { output -> input.copyTo(output) }
        if (!ok) return null
        dir.listFiles()?.forEach { file ->
            if (file != destFile && (file.name == namePrefix || file.name.startsWith("$namePrefix."))) {
                file.delete()
            }
        }
        // 只存文件名：绝对路径在换存储根后会指向旧目录，也没法跨设备还原
        return destFile.name
    }

    private fun resolveExtension(context: Context, srcUri: Uri): String {
        try {
            context.contentResolver.query(srcUri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val name = cursor.getString(0)
                        val ext = name?.substringAfterLast('.', "")?.lowercase()
                        if (!ext.isNullOrEmpty() && ext.length <= 5 && ext.all { it.isLetterOrDigit() }) {
                            return ext
                        }
                    }
                }
        } catch (_: Exception) { AppLog.d(TAG, "应用设置项失败，已跳过该字段") }

        try {
            val mime = context.contentResolver.getType(srcUri)
            if (!mime.isNullOrEmpty()) {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
                if (!ext.isNullOrEmpty()) return ext.lowercase()
            }
        } catch (_: Exception) { AppLog.d(TAG, "读取 MIME 扩展名失败") }

        return "img"
    }
}
