package com.tilixibiesi.data

import com.tilixibiesi.network.HttpRequestDefaults
import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import org.json.JSONObject

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Build

import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
/**
 * 多语言支持。语言包不是编译进 APK 的 res，而是从服务器按需下载的 JSON。
 *
 * ## 为什么这么做
 * 项目要支持 60+ 种语言，若全部打成 res/values-xx 会让 APK 体积翻几倍，而且每次
 * 改一句翻译都要重新发版。所以改成：内置简体中文作为兜底，其它语言在用户第一次
 * 选中时下载 `{code}.json` 到 `language/` 目录，进程启动时读进内存映射。
 *
 * ## 两层替换
 * 1. **拿字符串时**：所有代码都用 [getString] 而不是 `context.getString`。
 *    它先查内存映射（按 string 资源名匹配），查不到才回落到内置 res。
 * 2. **inflate 布局时**：[com.tilixibiesi.ui.LocalizedViewFactory] 钩住
 *    LayoutInflater，把 XML 里的 `android:text` / `hint` / `contentDescription`
 *    也过一遍 [lookupOverlay]，这样布局文件里写死的中文也能被替换。
 *
 * ## 与系统语言无关
 * 用户选择的语言存在偏好设置的 `app_language` 键里，空串表示跟随系统。
 * 切换时通过 [wrapContext] 给 Activity 包一层配置好的 Context，并广播
 * [ACTION_LANGUAGE_UPDATED] 让所有已打开的界面 recreate。
 */
object LanguageUtils {

    private const val TAG = "LanguageUtils"

    private const val KEY_LANGUAGE = "app_language"
    const val FOLLOW_SYSTEM = ""

    const val ACTION_LANGUAGE_UPDATED = "com.tilixibiesi.LANGUAGE_UPDATED"

    private const val LANG_BASE_URL = "https://language.tibao.dpdns.org/"

    const val LANG_DIR_REL = AppPaths.LANG_DIR_REL

    @Volatile
    var currentLanguageMap: Map<String, String>? = null
        private set

    const val BUILTIN_LANG = "zh-CN"

    private val supportedLanguages = listOf(
        FOLLOW_SYSTEM to "跟随系统",
        BUILTIN_LANG to "简体中文",
        "zh-TW" to "繁體中文",
        "yue" to "粵語",
        "zh-HK" to "繁體中文（香港）",
        "en" to "English",
        "ja" to "日本語",
        "ru" to "Русский",
        "fr" to "Français",
        "es" to "Español",
        "es-ES" to "Español (España)",
        "hi" to "हिन्दी",
        "pt" to "Português",
        "pt-PT" to "Português (Portugal)",
        "ko" to "한국어",
        "de" to "Deutsch",
        "it" to "Italiano",
        "vi" to "Tiếng Việt",
        "th" to "ไทย",
        "ar" to "العربية",
        "am" to "አማርኛ",
        "az" to "Azərbaycan dili",
        "be" to "беларуская мова",
        "bg" to "български език",
        "bn" to "বাংলা",
        "ca" to "Català",
        "cs" to "čeština",
        "da" to "Dansk",
        "et" to "eesti keel",
        "fa" to "فارسی",
        "fi" to "Suomi",
        "hr" to "Hrvatski",
        "hu" to "Magyar",
        "hy" to "Հայերեն",
        "ka" to "ქართული",
        "kk" to "қазақ тілі",
        "km" to "ខេមរភាសា",
        "kn" to "ಕನ್ನಡ",
        "mk" to "македонски јазик",
        "mr" to "मराठी",
        "ms" to "Bahasa Melayu",
        "my" to "ဗမာစာ",
        "nb" to "Norsk bokmål",
        "nn" to "Norsk nynorsk",
        "nl" to "Nederlands",
        "pa" to "ਪੰਜਾਬੀ",
        "pl" to "Język Polski",
        "ro" to "Română",
        "sk" to "slovenčina",
        "sl" to "slovenščina",
        "sr" to "српски језик",
        "sr-Latn" to "Srpski (latinica)",
        "sv" to "svenska",
        "sw" to "Kiswahili",
        "ta" to "தமிழ்",
        "te" to "తెలుగు",
        "tr" to "Türkçe",
        "uk" to "українська мова",
        "ur" to "اردو",
        "id" to "Bahasa Indonesia",
        "fil" to "Filipino",
        "el" to "Ελληνικά",
        "he" to "עברית",
        "uz" to "Oʻzbekcha",
        "bs" to "Bosanski",
        "lt" to "Lietuvių",
        "lv" to "Latviešu",
        "sq" to "Shqip",
        "ne" to "नेपाली",
        "si" to "සිංහල",
        "af" to "Afrikaans",
        "ha" to "Hausa",
        "jv" to "Basa Jawa",
        "su" to "Basa Sunda",
        "gu" to "ગુજરાતી",
        "ml" to "മലയാളം",
        "or" to "ଓଡ଼ିଆ",
        "ps" to "پښتو",
        "ku" to "Kurdî (Kurmancî)",
        "sd" to "سنڌي",
        "lo" to "ລາວ",
        "ceb" to "Cebuano",
        "mg" to "Malagasy",
        "so" to "Soomaali",
        "yo" to "Yorùbá",
        "ig" to "Igbo",
        "zu" to "isiZulu",
        "as" to "অসমীয়া",
        "bho" to "भोजपुरी",
        "mai" to "मैथिली"
    )

    fun getSupportedLanguages(context: Context): List<Pair<String, String>> {
        return supportedLanguages
    }

    fun currentVersionCode(context: Context): Int = try {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        // longVersionCode 是 API 28+；低版本把 versionCode 转成同一语义
        if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode.toInt()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode
        }
    } catch (e: Exception) {
        AppLog.d(TAG, "读取版本号失败: ${e.message}")
        0
    }

    fun getLanguageUrl(code: String, versionCode: Int): String =
        "${LANG_BASE_URL}${versionCode}/${code}.json"

    fun getLanguageFile(context: Context, code: String): File =
        File(StoragePaths.root(), "$LANG_DIR_REL$code.json")

    fun isLanguageInstalled(context: Context, code: String): Boolean {
        if (code == BUILTIN_LANG || code == FOLLOW_SYSTEM) return true
        return getLanguageFile(context, code).exists()
    }

    fun needsUpdate(context: Context, code: String): Boolean {
        if (code == BUILTIN_LANG || code == FOLLOW_SYSTEM) return false
        val file = getLanguageFile(context, code)
        if (!file.exists()) return true
        return try {
            JSONObject(file.readText()).optInt("versionCode", -1) != currentVersionCode(context)
        } catch (e: Exception) {
            AppLog.d(TAG, "比较语言版本失败: ${e.message}")
            true
        }
    }

    fun lookupOverlay(res: Resources, resId: Int): String? {
        val map = currentLanguageMap ?: return null
        val name = try {
            res.getResourceEntryName(resId)
        } catch (e: Exception) {
            AppLog.d(TAG, "查询字符串资源名失败: ${e.message}")
            return null
        }
        return map[name]
    }

    fun getString(context: Context, resId: Int, vararg formatArgs: Any?): String {
        val raw = lookupOverlay(context.resources, resId) ?: context.getString(resId)
        if (formatArgs.isEmpty()) return raw
        return try {
            String.format(Locale.getDefault(), raw, *formatArgs)
        } catch (e: Exception) {
            AppLog.d(TAG, "格式化字符串失败: ${e.message}")
            raw
        }
    }

    fun downloadLanguage(context: Context, code: String): Boolean {
        return try {
            val url = URL(getLanguageUrl(code, currentVersionCode(context)))
            val conn = url.openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                conn.requestMethod = "GET"
                conn.setRequestProperty("User-Agent", HttpRequestDefaults.DESKTOP_CHROME_UA)
                if (conn.responseCode !in 200..299) return false
                val jsonStr = conn.inputStream.bufferedReader().readText()
                val obj = JSONObject(jsonStr)
                if (!obj.has("strings")) return false
                val file = getLanguageFile(context, code)
                file.parentFile?.mkdirs()
                AtomicFileWriter.writeText(file, jsonStr)
                true
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "下载语言包失败: ${e.message}")
            false
        }
    }

    fun refreshLanguageMap(context: Context) {
        val lang = getEffectiveLanguage(context)
        if (lang == BUILTIN_LANG) {
            currentLanguageMap = null
            return
        }
        val file = getLanguageFile(context, lang)
        currentLanguageMap = try {
            val obj = JSONObject(file.readText())
            val strings = obj.optJSONObject("strings")
            if (strings == null) null
            else {
                val m = HashMap<String, String>()
                val it = strings.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    m[k] = strings.optString(k)
                }
                m
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "解析语言资源失败: ${e.message}")
            null
        }
    }

    fun getEffectiveLanguage(context: Context): String {
        val pref = getLanguage(context)
        if (pref != FOLLOW_SYSTEM) return pref
        val sys = resolveSystemLanguageCode() ?: return BUILTIN_LANG
        if (sys == BUILTIN_LANG) return BUILTIN_LANG
        return if (isLanguageInstalled(context, sys)) sys else BUILTIN_LANG
    }

    fun checkCurrentLanguageOnStartup(context: Context) {
        AppExecutors.io.execute {
            try {
                val code = resolveCurrentLanguageCode(context) ?: return@execute
                if (code == BUILTIN_LANG) return@execute
                if (!needsUpdate(context, code)) return@execute
                if (downloadLanguage(context, code)) {
                    refreshLanguageMap(context)
                    context.sendBroadcast(Intent(ACTION_LANGUAGE_UPDATED))
                }
            } catch (e: Exception) {
                AppLog.d(TAG, "检查语言更新失败: ${e.message}")
            }
        }
    }

    private fun resolveCurrentLanguageCode(context: Context): String? {
        val pref = getLanguage(context)
        if (pref != FOLLOW_SYSTEM) return pref
        return resolveSystemLanguageCode()
    }

    /**
     * 把系统 Locale 映射到本项目支持的语言代码，映射不到返回 null（走内置中文）。
     *
     * 分三步，顺序不能反：
     * 1. 先看是不是"地区变体"（如 `zh-HK` 要优先于 `zh-TW`）
     * 2. 再看语言主体（`zh` 还要再分简繁）
     * 3. 都没有就返回 null
     */
    private fun resolveSystemLanguageCode(): String? {
        val locale = systemLocale() ?: return null
        resolveRegionalVariant(locale)?.let { return it }
        return when (locale.language.lowercase(Locale.ROOT)) {
            "zh" -> if (isTraditionalChinese(locale)) "zh-TW" else BUILTIN_LANG
            "en" -> "en"
            "ja" -> "ja"
            "ru" -> "ru"
            "fr" -> "fr"
            "es" -> "es"
            "hi" -> "hi"
            "pt" -> "pt"
            "ko" -> "ko"
            "de" -> "de"
            "it" -> "it"
            "vi" -> "vi"
            "th" -> "th"
            "ar" -> "ar"
            "am" -> "am"
            "az" -> "az"
            "be" -> "be"
            "bg" -> "bg"
            "bn" -> "bn"
            "ca" -> "ca"
            "cs" -> "cs"
            "da" -> "da"
            "et" -> "et"
            "fa" -> "fa"
            "fi" -> "fi"
            "hr" -> "hr"
            "hu" -> "hu"
            "hy" -> "hy"
            "ka" -> "ka"
            "kk" -> "kk"
            "km" -> "km"
            "kn" -> "kn"
            "mk" -> "mk"
            "mr" -> "mr"
            "ms" -> "ms"
            "my" -> "my"
            "nb" -> "nb"
            "nl" -> "nl"
            "pa" -> "pa"
            "pl" -> "pl"
            "ro" -> "ro"
            "sk" -> "sk"
            "sl" -> "sl"
            "sr" -> "sr"
            "sv" -> "sv"
            "sw" -> "sw"
            "ta" -> "ta"
            "te" -> "te"
            "tr" -> "tr"
            "uk" -> "uk"
            "ur" -> "ur"
            "id" -> "id"
            "fil" -> "fil"
            "el" -> "el"
            "he" -> "he"
            "uz" -> "uz"
            "bs" -> "bs"
            "lt" -> "lt"
            "lv" -> "lv"
            "sq" -> "sq"
            "ne" -> "ne"
            "si" -> "si"
            "yue" -> "yue"
            "nn" -> "nn"
            "ha" -> "ha"
            "jv" -> "jv"
            "su" -> "su"
            "gu" -> "gu"
            "ml" -> "ml"
            "or" -> "or"
            "ps" -> "ps"
            "ku" -> "ku"
            "sd" -> "sd"
            "lo" -> "lo"
            "ceb" -> "ceb"
            "mg" -> "mg"
            "so" -> "so"
            "yo" -> "yo"
            "ig" -> "ig"
            "zu" -> "zu"
            "as" -> "as"
            "bho" -> "bho"
            "mai" -> "mai"
            "af" -> "af"
            else -> null
        }
    }

    private fun resolveRegionalVariant(locale: Locale): String? {
        val lang = locale.language.lowercase(Locale.ROOT)
        val country = locale.country.uppercase(Locale.ROOT)
        return when (lang) {
            "es" -> if (country == "ES") "es-ES" else "es"
            "pt" -> if (country == "PT" || country == "AO" || country == "MZ" ||
                country == "CV" || country == "GW" || country == "ST" ||
                country == "TL" || country == "MO"
            ) "pt-PT" else "pt"

            "zh" -> if (isTraditionalChinese(locale) &&
                (country == "HK" || country == "MO")) "zh-HK" else null

            "sr" -> if (locale.script.equals("Latn", ignoreCase = true))
                "sr-Latn" else null
            else -> null
        }
    }

    private fun systemLocale(): Locale? {
        return try {
            val config = Resources.getSystem().configuration
            // Configuration.locales 是 API 24+；更早的版本只有单数的 configuration.locale
            if (Build.VERSION.SDK_INT >= 24) {
                config.locales[0]
            } else {
                @Suppress("DEPRECATION")
                config.locale
            }
        } catch (e: Exception) {
            AppLog.d(TAG, "读取系统语言失败: ${e.message}")
            null
        }
    }

    private fun isTraditionalChinese(locale: Locale): Boolean {
        val script = locale.script
        if (!script.isNullOrEmpty()) return script.equals("Hant", ignoreCase = true)
        val country = locale.country.uppercase(Locale.ROOT)
        return country == "TW" || country == "HK" || country == "MO"
    }

    fun saveLanguage(context: Context, languageCode: String) {
        PrefsManager.language()
            .edit()
            .putString(KEY_LANGUAGE, languageCode)
            .apply()
        refreshLanguageMap(context)
    }

    fun getLanguage(context: Context): String =
        PrefsManager.language().getString(KEY_LANGUAGE, FOLLOW_SYSTEM) ?: FOLLOW_SYSTEM

    fun wrapContext(context: Context): Context {
        refreshLanguageMap(context)
        val effective = getEffectiveLanguage(context)
        if (effective == BUILTIN_LANG) {
            return context
        }
        val locale = Locale.forLanguageTag(effective)
        Locale.setDefault(locale)
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        val wrapped = context.createConfigurationContext(config)
        return LocalizedContext(wrapped)
    }

    private class LocalizedContext(base: Context) : ContextWrapper(base) {
        private var localized: Resources? = null
        override fun getResources(): Resources {
            var res = localized
            if (res == null) {
                res = LocalizedResources(super.getResources())
                localized = res
            }
            return res
        }
    }
    fun setAppLanguage(activity: Activity, languageCode: String) {
        saveLanguage(activity, languageCode)
        activity.recreate()
    }
}
