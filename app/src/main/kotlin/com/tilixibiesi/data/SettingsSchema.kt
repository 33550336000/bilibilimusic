package com.tilixibiesi.data

import com.tilixibiesi.bili.BiliAudioQuality

import org.json.JSONArray
import org.json.JSONObject

/**
 * 全部应用设置项的单一描述表：[SpUtils]、`SettingsStore`、`DebugBridge` 只做薄适配。
 * [Entry.key]（`AppConfig.json`）、[Entry.exportKey]（`Settings.json`）与 [DebugSpec.key] 均为既有契约，不可改；
 * `danmaku_enabled` 在 debug 桥用存储 key 而非导出 key `danmaku`。
 * `language` 由 [LanguageUtils] 存在 `AppLanguage.json`，仅在导出/导入时单独处理（[LANGUAGE_EXPORT_KEY]）。
 * 不引用 Android 类，平台相关默认值通过 [defaultValueFor] 以 `sdkInt` 入参表达，便于纯 JVM 单测。
 */
object SettingsSchema {

    /** 存储值类型，同时决定导出 JSON 的编码方式。 */
    enum class ValueType { BOOL, INT, LONG, FLOAT, STRING, STRING_SET }

    /** `DebugBridge` `pref set` 的校验方式。 */
    enum class DebugKind {
        /** 布尔：1/true/on/yes 与 0/false/off/no。 */
        BOOL,
        /** 整数，范围见 [DebugSpec.range]。 */
        INT_RANGE,
        /** 整数，取值见 [DebugSpec.allowed]。 */
        INT_ALLOWED,
        /** 可由 `android.graphics.Color.parseColor` 解析的颜色串。 */
        COLOR,
        /** 空串允许，非空时须为可解析颜色（`dialog_font_color`）。 */
        OPTIONAL_COLOR
    }

    /** debug 桥里一项设置的 key 与校验规则；[range] 对应 [DebugKind.INT_RANGE]，[allowed] 对应 [DebugKind.INT_ALLOWED]。 */
    data class DebugSpec(
        val key: String,
        val kind: DebugKind,
        val range: IntRange = 0..-1,
        val allowed: Set<Int> = emptySet(),
        val allowedErrorPrefix: String? = null
    )

    /** 一项设置：[key] 为 AppConfig.json 存储键，[exportKey] 为导出键（null 不导出），[debug] 为 debug 桥映射（null 不暴露）。 */
    data class Entry(
        val key: String,
        val type: ValueType,
        val defaultValue: Any?,
        val exportKey: String? = null,
        val debug: DebugSpec? = null
    )

    /** `state` 命令 `prefs` 段的一个字段：输出名 + 表项。 */
    data class StatePref(val jsonKey: String, val entry: Entry)

    const val DEFAULT_FONT_COLOR = "#1A1B21"
    const val DEFAULT_DIALOG_BG_COLOR = "#FFFFFF"
    const val DEFAULT_DIALOG_FONT_COLOR = ""
    const val DEFAULT_FONT_SIZE = 15
    const val FONT_SIZE_MIN = 12
    const val FONT_SIZE_MAX = 24
    const val DEFAULT_BACKGROUND_ALPHA = 100
    const val DEFAULT_DIALOG_ALPHA = 100
    const val ALPHA_MIN = 0
    const val ALPHA_MAX = 100
    const val GLASS_FPS_MIN = 1
    const val GLASS_FPS_30 = 30
    const val GLASS_FPS_144 = 144
    const val AUDIO_FOCUS_CALL_LEVEL = 0
    const val AUDIO_FOCUS_FULL_EXCLUSIVE = 1
    const val AUDIO_FOCUS_TRANSIENT = 2
    const val APP_ORIENTATION_FOLLOW_SYSTEM = 0
    const val APP_ORIENTATION_LANDSCAPE = 1
    const val APP_ORIENTATION_PORTRAIT = 2
    const val DEFAULT_PLAY_MODE = 1
    const val PLAY_MODE_MIN = 0
    const val PLAY_MODE_MAX = 2
    const val DEFAULT_SEARCH_BUTTON_POSITION = -1f
    const val DEFAULT_BILI_AUDIO_QUALITY = 0

    /** 液态玻璃默认开启门槛：API 31 起具备可用的 RenderEffect 能力。 */
    const val LIQUID_GLASS_MIN_SDK = 31

    /** `bili_audio_quality` 合法 id：0（跟随默认）或 [com.tilixibiesi.bili.BiliAudioQuality] 的档位。 */
    val BILI_AUDIO_QUALITY_IDS: Set<Int> = BiliAudioQuality.entries.map { it.id }.toSet()

    /** 存储 key 常量（既有契约，不可改）。 */
    const val KEY_CURRENT_MUSIC_NAME = "current_music_name"
    const val KEY_IS_PLAYING = "is_playing"
    const val KEY_PLAY_MODE = "play_mode"
    const val KEY_FONT_COLOR = "font_color"
    const val KEY_FONT_SIZE = "font_size"
    const val KEY_BACKGROUND_ALPHA = "background_alpha"
    const val KEY_AUDIO_FOCUS_MODE = "audio_focus_mode"
    const val KEY_DEFAULT_BACKGROUND = "default_background_path"
    const val KEY_DEFAULT_BACKGROUND_PORTRAIT = "default_background_portrait_path"
    const val KEY_DEFAULT_BACKGROUND_LANDSCAPE = "default_background_landscape_path"
    const val KEY_AUTO_CACHE = "auto_cache"
    const val KEY_BILI_AUDIO_QUALITY = "bili_audio_quality"
    const val KEY_SHOW_TODAY_DURATION = "show_today_duration"
    const val KEY_BILI_COOKIE = "bili_cookie"
    const val KEY_DIALOG_BG_COLOR = "dialog_bg_color"
    const val KEY_DIALOG_FONT_COLOR = "dialog_font_color"
    const val KEY_DIALOG_ALPHA = "dialog_alpha"
    const val KEY_AUTO_LOAD_DEFAULT = "auto_load_default"
    const val KEY_BOTTOM_NAV_ENABLED = "bottom_nav_enabled"
    const val KEY_DPAD_NAV_PRIORITY = "dpad_nav_priority"
    const val KEY_LIQUID_GLASS_ENABLED = "liquid_glass_enabled"
    const val KEY_LIQUID_GLASS_CARDS_ENABLED = "liquid_glass_cards_enabled"
    const val KEY_GLASS_REFRESH_FPS = "glass_refresh_fps"
    const val KEY_MAIN_ADD_BUTTON_VISIBLE = "main_add_button_visible"
    const val KEY_MAIN_DELETE_BUTTON_VISIBLE = "main_delete_button_visible"
    const val KEY_MAIN_SOURCE_BILI_ZONE = "main_source_bili_zone"
    const val KEY_AUTO_CHECK_UPDATE = "auto_check_update"
    const val KEY_ACCEPT_PRE_RELEASE_UPDATE = "accept_pre_release_update"
    const val KEY_LAST_UPDATE_CHECK_AT = "last_update_check_at"
    const val KEY_APP_ORIENTATION = "app_orientation"
    const val KEY_COLLAPSED_SECTIONS = "collapsed_sections"
    const val KEY_DANMAKU_ENABLED = "danmaku_enabled"
    const val KEY_SEARCH_MODE = "search_mode"
    const val KEY_VOLUME_KEY_SWITCH = "volume_key_switch"
    const val KEY_SEARCH_BUTTON_X = "search_btn_x"
    const val KEY_SEARCH_BUTTON_Y = "search_btn_y"

    /** 导出/导入里 `language` 的字段名；实际存储由 [LanguageUtils] 负责。 */
    const val LANGUAGE_EXPORT_KEY = "language"


    val CURRENT_MUSIC_NAME = Entry(
        key = KEY_CURRENT_MUSIC_NAME,
        type = ValueType.STRING,
        defaultValue = null
    )

    val IS_PLAYING = Entry(
        key = KEY_IS_PLAYING,
        type = ValueType.BOOL,
        defaultValue = false
    )

    val FONT_COLOR = Entry(
        key = KEY_FONT_COLOR,
        type = ValueType.STRING,
        defaultValue = DEFAULT_FONT_COLOR,
        exportKey = "font_color",
        debug = DebugSpec(key = "font_color", kind = DebugKind.COLOR)
    )

    val FONT_SIZE = Entry(
        key = KEY_FONT_SIZE,
        type = ValueType.INT,
        defaultValue = DEFAULT_FONT_SIZE,
        exportKey = "font_size",
        debug = DebugSpec(key = "font_size", kind = DebugKind.INT_RANGE, range = FONT_SIZE_MIN..FONT_SIZE_MAX)
    )

    val BACKGROUND_ALPHA = Entry(
        key = KEY_BACKGROUND_ALPHA,
        type = ValueType.INT,
        defaultValue = DEFAULT_BACKGROUND_ALPHA,
        exportKey = "background_alpha",
        debug = DebugSpec(key = "background_alpha", kind = DebugKind.INT_RANGE, range = ALPHA_MIN..ALPHA_MAX)
    )

    val DEFAULT_BACKGROUND_PATH = Entry(
        key = KEY_DEFAULT_BACKGROUND,
        type = ValueType.STRING,
        defaultValue = "",
        exportKey = "default_background_path"
    )

    val DEFAULT_BACKGROUND_PORTRAIT_PATH = Entry(
        key = KEY_DEFAULT_BACKGROUND_PORTRAIT,
        type = ValueType.STRING,
        defaultValue = "",
        exportKey = "default_background_portrait_path"
    )

    val DEFAULT_BACKGROUND_LANDSCAPE_PATH = Entry(
        key = KEY_DEFAULT_BACKGROUND_LANDSCAPE,
        type = ValueType.STRING,
        defaultValue = "",
        exportKey = "default_background_landscape_path"
    )

    val VOLUME_KEY_SWITCH = Entry(
        key = KEY_VOLUME_KEY_SWITCH,
        type = ValueType.BOOL,
        defaultValue = false,
        exportKey = "volume_key_switch",
        debug = DebugSpec(key = "volume_key_switch", kind = DebugKind.BOOL)
    )

    val SEARCH_MODE = Entry(
        key = KEY_SEARCH_MODE,
        type = ValueType.BOOL,
        defaultValue = true,
        exportKey = "search_mode",
        debug = DebugSpec(key = "search_mode", kind = DebugKind.BOOL)
    )

    val AUTO_CACHE = Entry(
        key = KEY_AUTO_CACHE,
        type = ValueType.BOOL,
        defaultValue = true,
        exportKey = "auto_cache",
        debug = DebugSpec(key = "auto_cache", kind = DebugKind.BOOL)
    )

    val AUTO_LOAD_DEFAULT = Entry(
        key = KEY_AUTO_LOAD_DEFAULT,
        type = ValueType.BOOL,
        defaultValue = true,
        debug = DebugSpec(key = "auto_load_default", kind = DebugKind.BOOL)
    )

    val DIALOG_BG_COLOR = Entry(
        key = KEY_DIALOG_BG_COLOR,
        type = ValueType.STRING,
        defaultValue = DEFAULT_DIALOG_BG_COLOR,
        exportKey = "dialog_bg_color",
        debug = DebugSpec(key = "dialog_bg_color", kind = DebugKind.COLOR)
    )

    val DIALOG_FONT_COLOR = Entry(
        key = KEY_DIALOG_FONT_COLOR,
        type = ValueType.STRING,
        defaultValue = DEFAULT_DIALOG_FONT_COLOR,
        exportKey = "dialog_font_color",
        debug = DebugSpec(key = "dialog_font_color", kind = DebugKind.OPTIONAL_COLOR)
    )

    val DIALOG_ALPHA = Entry(
        key = KEY_DIALOG_ALPHA,
        type = ValueType.INT,
        defaultValue = DEFAULT_DIALOG_ALPHA,
        exportKey = "dialog_alpha",
        debug = DebugSpec(key = "dialog_alpha", kind = DebugKind.INT_RANGE, range = ALPHA_MIN..ALPHA_MAX)
    )

    val AUDIO_FOCUS_MODE = Entry(
        key = KEY_AUDIO_FOCUS_MODE,
        type = ValueType.INT,
        defaultValue = AUDIO_FOCUS_FULL_EXCLUSIVE,
        exportKey = "audio_focus_mode",
        debug = DebugSpec(
            key = "audio_focus_mode",
            kind = DebugKind.INT_RANGE,
            range = AUDIO_FOCUS_CALL_LEVEL..AUDIO_FOCUS_TRANSIENT
        )
    )

    val BILI_AUDIO_QUALITY = Entry(
        key = KEY_BILI_AUDIO_QUALITY,
        type = ValueType.INT,
        defaultValue = DEFAULT_BILI_AUDIO_QUALITY,
        exportKey = "bili_audio_quality",
        debug = DebugSpec(
            key = "bili_audio_quality",
            kind = DebugKind.INT_ALLOWED,
            allowed = setOf(DEFAULT_BILI_AUDIO_QUALITY) + BILI_AUDIO_QUALITY_IDS,
            allowedErrorPrefix = "unknown bili audio quality: "
        )
    )

    /** 遗留 Cookie 存储位；仅由 SpUtils legacy 兼容方法读写，不导出、不走 debug 桥。 */
    val BILI_COOKIE = Entry(
        key = KEY_BILI_COOKIE,
        type = ValueType.STRING,
        defaultValue = ""
    )

    val SHOW_TODAY_DURATION = Entry(
        key = KEY_SHOW_TODAY_DURATION,
        type = ValueType.BOOL,
        defaultValue = false,
        exportKey = "show_today_duration",
        debug = DebugSpec(key = "show_today_duration", kind = DebugKind.BOOL)
    )

    val BOTTOM_NAV_ENABLED = Entry(
        key = KEY_BOTTOM_NAV_ENABLED,
        type = ValueType.BOOL,
        defaultValue = false,
        exportKey = "bottom_nav",
        debug = DebugSpec(key = "bottom_nav", kind = DebugKind.BOOL)
    )

    /** 左右键优先聚焦浮层（搜索按钮/播放栏/底部导航栏）；关闭时左右键用于切页。 */
    val DPAD_NAV_PRIORITY = Entry(
        key = KEY_DPAD_NAV_PRIORITY,
        type = ValueType.BOOL,
        defaultValue = false,
        exportKey = "dpad_nav_priority",
        debug = DebugSpec(key = "dpad_nav_priority", kind = DebugKind.BOOL)
    )

    /** 未存储时按 [defaultValueFor] 依平台决定（API 31+ 开启）；[Entry.defaultValue] 仅作已损坏值的回退。 */
    val LIQUID_GLASS_ENABLED = Entry(
        key = KEY_LIQUID_GLASS_ENABLED,
        type = ValueType.BOOL,
        defaultValue = false,
        exportKey = "liquid_glass",
        debug = DebugSpec(key = "liquid_glass", kind = DebugKind.BOOL)
    )

    /** 未存储时回落到 [LIQUID_GLASS_ENABLED] 的当前值，见 [defaultValueFor]。 */
    val LIQUID_GLASS_CARDS_ENABLED = Entry(
        key = KEY_LIQUID_GLASS_CARDS_ENABLED,
        type = ValueType.BOOL,
        defaultValue = false,
        exportKey = "liquid_glass_cards",
        debug = DebugSpec(key = "liquid_glass_cards", kind = DebugKind.BOOL)
    )

    val GLASS_REFRESH_FPS = Entry(
        key = KEY_GLASS_REFRESH_FPS,
        type = ValueType.INT,
        defaultValue = GLASS_FPS_30,
        exportKey = "glass_refresh_fps",
        debug = DebugSpec(
            key = "glass_refresh_fps",
            kind = DebugKind.INT_RANGE,
            range = GLASS_FPS_MIN..GLASS_FPS_144
        )
    )

    val MAIN_ADD_BUTTON_VISIBLE = Entry(
        key = KEY_MAIN_ADD_BUTTON_VISIBLE,
        type = ValueType.BOOL,
        defaultValue = true,
        exportKey = "main_add_button",
        debug = DebugSpec(key = "main_add_button", kind = DebugKind.BOOL)
    )

    val MAIN_DELETE_BUTTON_VISIBLE = Entry(
        key = KEY_MAIN_DELETE_BUTTON_VISIBLE,
        type = ValueType.BOOL,
        defaultValue = true,
        exportKey = "main_delete_button",
        debug = DebugSpec(key = "main_delete_button", kind = DebugKind.BOOL)
    )

    val MAIN_SOURCE_BILI_ZONE = Entry(
        key = KEY_MAIN_SOURCE_BILI_ZONE,
        type = ValueType.BOOL,
        defaultValue = true,
        exportKey = "main_source_bili_zone",
        debug = DebugSpec(key = "main_source_bili_zone", kind = DebugKind.BOOL)
    )

    val AUTO_CHECK_UPDATE = Entry(
        key = KEY_AUTO_CHECK_UPDATE,
        type = ValueType.BOOL,
        defaultValue = true,
        exportKey = "auto_check_update",
        debug = DebugSpec(key = "auto_check_update", kind = DebugKind.BOOL)
    )

    val ACCEPT_PRE_RELEASE_UPDATE = Entry(
        key = KEY_ACCEPT_PRE_RELEASE_UPDATE,
        type = ValueType.BOOL,
        defaultValue = false,
        exportKey = "accept_pre_release_update",
        debug = DebugSpec(key = "accept_pre_release_update", kind = DebugKind.BOOL)
    )

    val LAST_UPDATE_CHECK_AT = Entry(
        key = KEY_LAST_UPDATE_CHECK_AT,
        type = ValueType.LONG,
        defaultValue = 0L
    )

    val DANMAKU_ENABLED = Entry(
        key = KEY_DANMAKU_ENABLED,
        type = ValueType.BOOL,
        defaultValue = true,
        exportKey = "danmaku",
        /** debug 桥用存储 key `danmaku_enabled`，不是导出 key `danmaku`（见文件头约定）。 */
        debug = DebugSpec(key = "danmaku_enabled", kind = DebugKind.BOOL)
    )

    val PLAY_MODE = Entry(
        key = KEY_PLAY_MODE,
        type = ValueType.INT,
        defaultValue = DEFAULT_PLAY_MODE,
        exportKey = "play_mode",
        debug = DebugSpec(key = "play_mode", kind = DebugKind.INT_RANGE, range = PLAY_MODE_MIN..PLAY_MODE_MAX)
    )

    val SEARCH_BUTTON_X = Entry(
        key = KEY_SEARCH_BUTTON_X,
        type = ValueType.FLOAT,
        defaultValue = DEFAULT_SEARCH_BUTTON_POSITION,
        exportKey = "search_btn_x"
    )

    val SEARCH_BUTTON_Y = Entry(
        key = KEY_SEARCH_BUTTON_Y,
        type = ValueType.FLOAT,
        defaultValue = DEFAULT_SEARCH_BUTTON_POSITION,
        exportKey = "search_btn_y"
    )

    val APP_ORIENTATION = Entry(
        key = KEY_APP_ORIENTATION,
        type = ValueType.INT,
        defaultValue = APP_ORIENTATION_FOLLOW_SYSTEM,
        /** 不参与导出/导入，仅在 debug 桥暴露。 */
        debug = DebugSpec(
            key = "app_orientation",
            kind = DebugKind.INT_RANGE,
            range = APP_ORIENTATION_FOLLOW_SYSTEM..APP_ORIENTATION_PORTRAIT
        )
    )

    val COLLAPSED_SECTIONS = Entry(
        key = KEY_COLLAPSED_SECTIONS,
        type = ValueType.STRING_SET,
        defaultValue = emptySet<String>(),
        exportKey = "collapsed_sections"
    )

    /** 全部 36 项存储项；导出项（填了 [Entry.exportKey]）的先后顺序即 `Settings.json` 的字段顺序。 */
    val entries: List<Entry> = listOf(
        CURRENT_MUSIC_NAME,
        IS_PLAYING,
        FONT_COLOR,
        FONT_SIZE,
        BACKGROUND_ALPHA,
        DEFAULT_BACKGROUND_PATH,
        DEFAULT_BACKGROUND_PORTRAIT_PATH,
        DEFAULT_BACKGROUND_LANDSCAPE_PATH,
        VOLUME_KEY_SWITCH,
        SEARCH_MODE,
        AUTO_CACHE,
        AUTO_LOAD_DEFAULT,
        DIALOG_BG_COLOR,
        DIALOG_FONT_COLOR,
        DIALOG_ALPHA,
        AUDIO_FOCUS_MODE,
        BILI_AUDIO_QUALITY,
        BILI_COOKIE,
        SHOW_TODAY_DURATION,
        BOTTOM_NAV_ENABLED,
        DPAD_NAV_PRIORITY,
        LIQUID_GLASS_ENABLED,
        LIQUID_GLASS_CARDS_ENABLED,
        GLASS_REFRESH_FPS,
        MAIN_ADD_BUTTON_VISIBLE,
        MAIN_DELETE_BUTTON_VISIBLE,
        MAIN_SOURCE_BILI_ZONE,
        AUTO_CHECK_UPDATE,
        ACCEPT_PRE_RELEASE_UPDATE,
        LAST_UPDATE_CHECK_AT,
        DANMAKU_ENABLED,
        PLAY_MODE,
        SEARCH_BUTTON_X,
        SEARCH_BUTTON_Y,
        APP_ORIENTATION,
        COLLAPSED_SECTIONS
    )

    private val byKey: Map<String, Entry> = entries.associateBy { it.key }

    /** 参与 `Settings.json` 导出的 30 项（`language` 见 [LANGUAGE_EXPORT_KEY]）。 */
    val exportEntries: List<Entry> = entries.filter { it.exportKey != null }

    /** `DebugBridge` `pref` 命令可读写的 26 项。 */
    val debugEntries: List<Entry> = entries.filter { it.debug != null }

    private val byDebugKey: Map<String, Entry> =
        debugEntries.associateBy { requireNotNull(it.debug).key }

    /** `state` 命令 `prefs` 段的 19 个字段；注意 `search_button_x/y` 的输出名与存储键 `search_btn_x/y` 不同。 */
    val statePrefs: List<StatePref> = listOf(
        StatePref("font_size", FONT_SIZE),
        StatePref("font_color", FONT_COLOR),
        StatePref("background_alpha", BACKGROUND_ALPHA),
        StatePref("search_mode", SEARCH_MODE),
        StatePref("bottom_nav", BOTTOM_NAV_ENABLED),
        StatePref("dpad_nav_priority", DPAD_NAV_PRIORITY),
        StatePref("liquid_glass", LIQUID_GLASS_ENABLED),
        StatePref("liquid_glass_cards", LIQUID_GLASS_CARDS_ENABLED),
        StatePref("glass_refresh_fps", GLASS_REFRESH_FPS),
        StatePref("main_source_bili_zone", MAIN_SOURCE_BILI_ZONE),
        StatePref("auto_cache", AUTO_CACHE),
        StatePref("bili_audio_quality", BILI_AUDIO_QUALITY),
        StatePref("app_orientation", APP_ORIENTATION),
        StatePref("play_mode", PLAY_MODE),
        StatePref("last_update_check_at", LAST_UPDATE_CHECK_AT),
        StatePref("collapsed_sections", COLLAPSED_SECTIONS),
        StatePref("current_music_name", CURRENT_MUSIC_NAME),
        StatePref("search_button_x", SEARCH_BUTTON_X),
        StatePref("search_button_y", SEARCH_BUTTON_Y)
    )

    /** 按存储 key 查表项；未知 key 属于编程错误。 */
    fun entry(key: String): Entry = byKey[key] ?: error("unknown setting: $key")

    fun entryOrNull(key: String): Entry? = byKey[key]

    /** 按 debug 桥 key 查表项；未知 key 返回 null。 */
    fun debugEntry(debugKey: String): Entry? = byDebugKey[debugKey]

    /** 液态玻璃开关的平台默认值：API 31+ 开启。 */
    fun liquidGlassDefault(sdkInt: Int): Boolean = sdkInt >= LIQUID_GLASS_MIN_SDK

    /**
     * 计算未存储时的有效默认值（纯函数，便于 JVM 单测）：
     * `liquid_glass_enabled` 按 [sdkInt]（[liquidGlassDefault]），`liquid_glass_cards_enabled`
     * 回落到 [liquidGlassEnabled] 的当前值，其余返回 [Entry.defaultValue]。
     */
    fun defaultValueFor(
        entry: Entry,
        sdkInt: Int,
        liquidGlassEnabled: () -> Boolean
    ): Any? = when (entry.key) {
        KEY_LIQUID_GLASS_ENABLED -> liquidGlassDefault(sdkInt)
        KEY_LIQUID_GLASS_CARDS_ENABLED -> liquidGlassEnabled()
        else -> entry.defaultValue
    }

    /** 导出值编码：`FLOAT` 转 `Double`，`STRING_SET` 转 `JSONArray`，其余原样（null 转 `JSONObject.NULL`）。 */
    fun encodeExportValue(entry: Entry, value: Any?): Any? = when (entry.type) {
        ValueType.BOOL, ValueType.INT, ValueType.LONG, ValueType.STRING -> value ?: JSONObject.NULL
        ValueType.FLOAT -> (value as? Number)?.toDouble() ?: JSONObject.NULL
        ValueType.STRING_SET -> JSONArray().apply {
            (value as? Iterable<*>)?.forEach { put(it?.toString() ?: "") }
        }
    }

    /**
     * 从导出 JSON 读回一项设置：类型不符抛异常由调用方处理；`STRING_SET` 解析失败返回 null，
     * `FLOAT` 以 `getDouble().toFloat()` 读回，[decodeStringSet] 逐项 `optString` 且跳过空串。
     */
    fun decodeExportValue(entry: Entry, json: JSONObject): Any? {
        val key = entry.exportKey ?: error("setting not exported: ${entry.key}")
        return when (entry.type) {
            ValueType.BOOL -> json.getBoolean(key)
            ValueType.INT -> json.getInt(key)
            ValueType.LONG -> json.getLong(key)
            ValueType.FLOAT -> json.getDouble(key).toFloat()
            ValueType.STRING -> json.getString(key)
            ValueType.STRING_SET -> decodeStringSet(json, key)
        }
    }

    /** `STRING_SET` 的导出解析：非数组/坏数据返回 null，跳过空串。 */
    private fun decodeStringSet(json: JSONObject, key: String): Set<String>? = runCatching {
        val arr = json.getJSONArray(key)
        buildSet {
            for (i in 0 until arr.length()) {
                val v = arr.optString(i, "")
                if (v.isNotEmpty()) add(v)
            }
        }
    }.getOrNull()

    /** `state` 命令 `prefs` 的输出编码：`STRING_SET` 输出 `JSONArray`，null 输出 `JSONObject.NULL`。 */
    fun encodeStateValue(entry: Entry, value: Any?): Any? = when (entry.type) {
        ValueType.STRING_SET -> JSONArray().apply {
            (value as? Iterable<*>)?.forEach { put(it?.toString() ?: "") }
        }
        else -> value ?: JSONObject.NULL
    }
}
