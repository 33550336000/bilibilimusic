package com.tilixibiesi.data

import com.tilixibiesi.bili.BiliAudioQuality
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [SettingsSchema] 的纯 JVM 测试。
 *
 * ### 为什么值得测
 * `SpUtils` / `SettingsStore` / `DebugBridge` 都从这张表派生，表里一个 key 写错就会
 * 静默破坏旧数据：导出 key 改名 = 旧备份恢复不了；存储 key 改名 = 用户设置丢失；
 * debug key 漏一个 = `pref` 命令突然报 unknown。这里不依赖 Android（`Context`/`Build`
 * 都不碰），只测纯映射、默认值与编解码；平台默认通过 [SettingsSchema.defaultValueFor]
 * 把 `sdkInt` 作为参数传入来测。
 */
class SettingsSchemaTest {

    /** 旧 `SettingsStore.saveToFile` 写出的 30 个字段（29 个 schema key + language）。 */
    private val expectedExportKeys = setOf(
        "font_color", "font_size", "background_alpha",
        "default_background_path", "default_background_portrait_path", "default_background_landscape_path",
        "volume_key_switch", "search_mode", "auto_cache",
        "dialog_bg_color", "dialog_font_color", "dialog_alpha",
        "audio_focus_mode", "bili_audio_quality", "show_today_duration",
        "bottom_nav", "liquid_glass", "liquid_glass_cards", "glass_refresh_fps",
        "main_add_button", "main_delete_button", "main_source_bili_zone",
        "auto_check_update", "accept_pre_release_update", "danmaku", "play_mode",
        "search_btn_x", "search_btn_y", "collapsed_sections",
        SettingsSchema.LANGUAGE_EXPORT_KEY
    )

    /** 旧 `DebugBridge.writePref` 能写的 25 个 debug key。 */
    private val expectedDebugKeys = setOf(
        "font_color", "font_size", "background_alpha", "play_mode",
        "dialog_bg_color", "dialog_font_color", "dialog_alpha", "audio_focus_mode",
        "bili_audio_quality", "search_mode", "volume_key_switch", "auto_cache",
        "show_today_duration", "bottom_nav", "liquid_glass", "liquid_glass_cards",
        "glass_refresh_fps", "main_add_button", "main_delete_button",
        "main_source_bili_zone", "auto_check_update", "accept_pre_release_update",
        "auto_load_default", "app_orientation", "danmaku_enabled"
    )

    /** 旧 `DebugBridge.buildState` 里 `prefs` 段的 18 个输出字段，顺序也一致。 */
    private val expectedStatePrefKeys = listOf(
        "font_size", "font_color", "background_alpha", "search_mode",
        "bottom_nav", "liquid_glass", "liquid_glass_cards", "glass_refresh_fps",
        "main_source_bili_zone", "auto_cache", "bili_audio_quality",
        "app_orientation", "play_mode", "last_update_check_at",
        "collapsed_sections", "current_music_name", "search_button_x", "search_button_y"
    )

    // ---- 表结构 ----

    @Test
    fun `存储 key 全部唯一且数量符合预期`() {
        val keys = SettingsSchema.entries.map { it.key }
        assertEquals("存储 key 必须唯一", keys.size, keys.toSet().size)
        // 35 个存储项 = 29 个导出项 + auto_load_default + app_orientation +
        // last_update_check_at + current_music_name + is_playing + bili_cookie
        assertEquals(35, SettingsSchema.entries.size)
    }

    @Test
    fun `导出 key 恰为旧版 29 项加 language`() {
        assertEquals(29, SettingsSchema.exportEntries.size)
        val exportKeys = SettingsSchema.exportEntries.map { it.exportKey!! }
        assertEquals("导出 key 不能重复", exportKeys.size, exportKeys.toSet().size)
        val allExportKeys = exportKeys.toSet() + SettingsSchema.LANGUAGE_EXPORT_KEY
        assertEquals(expectedExportKeys, allExportKeys)
        assertEquals(30, allExportKeys.size)
    }

    @Test
    fun `导出字段顺序与旧版 saveToFile 一致`() {
        // language 由 SettingsStore 在 show_today_duration 之后单独写入，
        // 这里把它插到对应位置，核对整份导出 JSON 的字段顺序与旧实现相同。
        val ordered = SettingsSchema.exportEntries.map { it.exportKey!! }.toMutableList()
        ordered.add(ordered.indexOf("show_today_duration") + 1, SettingsSchema.LANGUAGE_EXPORT_KEY)
        assertEquals(
            listOf(
                "font_color", "font_size", "background_alpha",
                "default_background_path", "default_background_portrait_path", "default_background_landscape_path",
                "volume_key_switch", "search_mode", "auto_cache",
                "dialog_bg_color", "dialog_font_color", "dialog_alpha",
                "audio_focus_mode", "bili_audio_quality", "show_today_duration",
                "language",
                "bottom_nav", "liquid_glass", "liquid_glass_cards", "glass_refresh_fps",
                "main_add_button", "main_delete_button", "main_source_bili_zone",
                "auto_check_update", "accept_pre_release_update", "danmaku", "play_mode",
                "search_btn_x", "search_btn_y", "collapsed_sections"
            ),
            ordered
        )
    }

    @Test
    fun `导出 key 与存储 key 不同的恰为六项 其余同名`() {
        val renamed = SettingsSchema.exportEntries
            .filter { it.exportKey != it.key }
            .associate { it.key to it.exportKey }
        // 以旧 SettingsStore.saveToFile 的实际写法为准：除了任务描述里提到的 4 项，
        // liquid_glass_cards_enabled 与 main_delete_button_visible 的导出名也去掉了 _enabled/_visible。
        assertEquals(
            mapOf(
                "bottom_nav_enabled" to "bottom_nav",
                "liquid_glass_enabled" to "liquid_glass",
                "liquid_glass_cards_enabled" to "liquid_glass_cards",
                "main_add_button_visible" to "main_add_button",
                "main_delete_button_visible" to "main_delete_button",
                "danmaku_enabled" to "danmaku"
            ),
            renamed
        )
        // 其余导出项的导出 key 必须与存储 key 同名（防止手滑改名）
        assertTrue(
            SettingsSchema.exportEntries
                .filter { it.key !in renamed }
                .all { it.exportKey == it.key }
        )
    }

    @Test
    fun `search_btn_x_y 默认 -1f 且导出为 double`() {
        assertEquals(-1f, SettingsSchema.SEARCH_BUTTON_X.defaultValue)
        assertEquals(-1f, SettingsSchema.SEARCH_BUTTON_Y.defaultValue)
        assertEquals("search_btn_x", SettingsSchema.SEARCH_BUTTON_X.exportKey)
        assertEquals("search_btn_y", SettingsSchema.SEARCH_BUTTON_Y.exportKey)
        assertEquals(SettingsSchema.ValueType.FLOAT, SettingsSchema.SEARCH_BUTTON_X.type)
        assertEquals(SettingsSchema.ValueType.FLOAT, SettingsSchema.SEARCH_BUTTON_Y.type)

        val encoded = SettingsSchema.encodeExportValue(SettingsSchema.SEARCH_BUTTON_X, -1f)
        assertTrue("浮点导出必须是 Double 以匹配旧版 toDouble()", encoded is Double)
        assertEquals(-1.0, encoded as Double, 0.0)
    }

    // ---- 默认值 / 平台默认 ----

    @Test
    fun `液态玻璃的平台默认按 SDK 31 分界`() {
        assertFalse(SettingsSchema.liquidGlassDefault(30))
        assertTrue(SettingsSchema.liquidGlassDefault(31))
        assertTrue(SettingsSchema.liquidGlassDefault(36))

        assertFalse(
            SettingsSchema.defaultValueFor(
                SettingsSchema.LIQUID_GLASS_ENABLED,
                sdkInt = 30,
                liquidGlassEnabled = { error("开关项不应回落到自身") }
            ) as Boolean
        )
        assertTrue(
            SettingsSchema.defaultValueFor(
                SettingsSchema.LIQUID_GLASS_ENABLED,
                sdkInt = 31,
                liquidGlassEnabled = { error("开关项不应回落到自身") }
            ) as Boolean
        )
    }

    @Test
    fun `液态玻璃卡片未存储时回落到液态玻璃开关`() {
        assertEquals(
            true,
            SettingsSchema.defaultValueFor(
                SettingsSchema.LIQUID_GLASS_CARDS_ENABLED,
                sdkInt = 30,
                liquidGlassEnabled = { true }
            )
        )
        assertEquals(
            false,
            SettingsSchema.defaultValueFor(
                SettingsSchema.LIQUID_GLASS_CARDS_ENABLED,
                sdkInt = 31,
                liquidGlassEnabled = { false }
            )
        )
    }

    @Test
    fun `普通项默认值不随 SDK 变化`() {
        val entry = SettingsSchema.FONT_SIZE
        val sdk30 = SettingsSchema.defaultValueFor(entry, 30) { error("不应求值液态玻璃回落") }
        val sdk36 = SettingsSchema.defaultValueFor(entry, 36) { error("不应求值液态玻璃回落") }
        assertEquals(15, sdk30)
        assertEquals(15, sdk36)
        assertEquals(15, entry.defaultValue)
    }

    @Test
    fun `各项默认值与旧实现一致`() {
        // SpUtils.PlayMode 的声明顺序是 SEQUENCE, SINGLE_LOOP, RANDOM，默认档是 SINGLE_LOOP（ordinal 1）。
        assertEquals(1, SettingsSchema.DEFAULT_PLAY_MODE)
        assertEquals(SettingsSchema.DEFAULT_PLAY_MODE, SettingsSchema.PLAY_MODE.defaultValue)
        assertEquals("#1A1B21", SettingsSchema.FONT_COLOR.defaultValue)
        assertEquals(15, SettingsSchema.FONT_SIZE.defaultValue)
        assertEquals(100, SettingsSchema.BACKGROUND_ALPHA.defaultValue)
        assertEquals("", SettingsSchema.DEFAULT_BACKGROUND_PATH.defaultValue)
        assertEquals("", SettingsSchema.DEFAULT_BACKGROUND_PORTRAIT_PATH.defaultValue)
        assertEquals("", SettingsSchema.DEFAULT_BACKGROUND_LANDSCAPE_PATH.defaultValue)
        assertEquals(false, SettingsSchema.VOLUME_KEY_SWITCH.defaultValue)
        assertEquals(true, SettingsSchema.SEARCH_MODE.defaultValue)
        assertEquals(true, SettingsSchema.AUTO_CACHE.defaultValue)
        assertEquals("#FFFFFF", SettingsSchema.DIALOG_BG_COLOR.defaultValue)
        assertEquals("", SettingsSchema.DIALOG_FONT_COLOR.defaultValue)
        assertEquals(100, SettingsSchema.DIALOG_ALPHA.defaultValue)
        assertEquals(1, SettingsSchema.AUDIO_FOCUS_MODE.defaultValue)
        assertEquals(0, SettingsSchema.BILI_AUDIO_QUALITY.defaultValue)
        assertEquals(false, SettingsSchema.SHOW_TODAY_DURATION.defaultValue)
        assertEquals(false, SettingsSchema.BOTTOM_NAV_ENABLED.defaultValue)
        assertEquals(false, SettingsSchema.LIQUID_GLASS_ENABLED.defaultValue)
        assertEquals(false, SettingsSchema.LIQUID_GLASS_CARDS_ENABLED.defaultValue)
        assertEquals(30, SettingsSchema.GLASS_REFRESH_FPS.defaultValue)
        assertEquals(true, SettingsSchema.MAIN_ADD_BUTTON_VISIBLE.defaultValue)
        assertEquals(true, SettingsSchema.MAIN_DELETE_BUTTON_VISIBLE.defaultValue)
        assertEquals(true, SettingsSchema.MAIN_SOURCE_BILI_ZONE.defaultValue)
        assertEquals(true, SettingsSchema.AUTO_CHECK_UPDATE.defaultValue)
        assertEquals(false, SettingsSchema.ACCEPT_PRE_RELEASE_UPDATE.defaultValue)
        assertEquals(true, SettingsSchema.DANMAKU_ENABLED.defaultValue)
        assertEquals(1, SettingsSchema.PLAY_MODE.defaultValue)
        assertEquals(emptySet<String>(), SettingsSchema.COLLAPSED_SECTIONS.defaultValue)
        assertEquals(0L, SettingsSchema.LAST_UPDATE_CHECK_AT.defaultValue)
        assertEquals(0, SettingsSchema.APP_ORIENTATION.defaultValue)
        assertEquals("", SettingsSchema.BILI_COOKIE.defaultValue)
        assertNull(SettingsSchema.CURRENT_MUSIC_NAME.defaultValue)
        assertEquals(false, SettingsSchema.IS_PLAYING.defaultValue)
        assertEquals(true, SettingsSchema.AUTO_LOAD_DEFAULT.defaultValue)
    }

    @Test
    fun `默认播放模式跟随 PlayMode 枚举`() {
        // 旧默认值是 PlayMode.SINGLE_LOOP.ordinal；枚举顺序若被调整，这里会立刻失败。
        // 只引用嵌套枚举类，不触发 SpUtils 的 Android 依赖（Context/Build 都不会被加载）。
        assertEquals(SpUtils.PlayMode.SINGLE_LOOP.ordinal, SettingsSchema.DEFAULT_PLAY_MODE)
        assertEquals(SpUtils.PlayMode.SINGLE_LOOP.ordinal, SettingsSchema.PLAY_MODE.defaultValue)
    }

    // ---- 导出编解码 ----

    @Test
    fun `导出值编解码往返覆盖所有类型`() {
        for (entry in SettingsSchema.exportEntries) {
            val json = JSONObject()
            val encoded = SettingsSchema.encodeExportValue(entry, entry.defaultValue)
            json.put(entry.exportKey!!, encoded)
            // 经过字符串序列化再解析，确保写出的 JSON 形态也能读回
            val reparsed = JSONObject(json.toString())
            val decoded = SettingsSchema.decodeExportValue(entry, reparsed)
            assertEquals("${entry.key} 默认值往返不一致", entry.defaultValue, decoded)
        }
    }

    @Test
    fun `布尔整数长整数颜色路径导出往返`() {
        val json = JSONObject()
            .put("font_color", "#123456")
            .put("font_size", 22)
            .put("background_alpha", 55)
            .put("default_background_path", "default_background.jpg")
            .put("bottom_nav", true)
            .put("liquid_glass", false)
            .put("play_mode", 2)
            .put("search_mode", false)
        assertEquals("#123456", SettingsSchema.decodeExportValue(SettingsSchema.FONT_COLOR, json))
        assertEquals(22, SettingsSchema.decodeExportValue(SettingsSchema.FONT_SIZE, json))
        assertEquals(55, SettingsSchema.decodeExportValue(SettingsSchema.BACKGROUND_ALPHA, json))
        assertEquals("default_background.jpg", SettingsSchema.decodeExportValue(SettingsSchema.DEFAULT_BACKGROUND_PATH, json))
        assertEquals(true, SettingsSchema.decodeExportValue(SettingsSchema.BOTTOM_NAV_ENABLED, json))
        assertEquals(false, SettingsSchema.decodeExportValue(SettingsSchema.LIQUID_GLASS_ENABLED, json))
        assertEquals(2, SettingsSchema.decodeExportValue(SettingsSchema.PLAY_MODE, json))
        assertEquals(false, SettingsSchema.decodeExportValue(SettingsSchema.SEARCH_MODE, json))
        // 导出 key 名与存储 key 不同的项必须按导出 key 读取
        assertTrue(json.has("bottom_nav"))
        assertFalse(json.has("bottom_nav_enabled"))
    }

    @Test
    fun `collapsed_sections 编码为 JSONArray 且空串跳过`() {
        val entry = SettingsSchema.COLLAPSED_SECTIONS
        val encoded = SettingsSchema.encodeExportValue(entry, linkedSetOf("music", "ui"))
        assertTrue(encoded is JSONArray)
        val arr = encoded as JSONArray
        assertEquals(2, arr.length())
        assertEquals("music", arr.getString(0))
        assertEquals("ui", arr.getString(1))

        val json = JSONObject().put("collapsed_sections", JSONArray().put("").put("ui").put("").put("music"))
        assertEquals(setOf("ui", "music"), SettingsSchema.decodeExportValue(entry, json))

        // 空集合仍导出一个空数组，读回为空集合（与旧版一致）
        val empty = JSONObject().put("collapsed_sections", JSONArray())
        assertEquals(emptySet<String>(), SettingsSchema.decodeExportValue(entry, empty))
    }

    @Test
    fun `collapsed_sections 字段不是数组时解码返回 null`() {
        val json = JSONObject().put("collapsed_sections", "not-an-array")
        assertNull(SettingsSchema.decodeExportValue(SettingsSchema.COLLAPSED_SECTIONS, json))
    }

    @Test
    fun `search_btn 浮点导出为 double 读回为 float`() {
        val json = JSONObject()
            .put("search_btn_x", 123.5)
            .put("search_btn_y", 456.25)
        assertEquals(123.5f, SettingsSchema.decodeExportValue(SettingsSchema.SEARCH_BUTTON_X, json))
        assertEquals(456.25f, SettingsSchema.decodeExportValue(SettingsSchema.SEARCH_BUTTON_Y, json))

        // 导出 JSON 实际序列化后（123.5 可能写成 123.5）仍能读回
        val reparsed = JSONObject(json.toString())
        assertEquals(123.5f, SettingsSchema.decodeExportValue(SettingsSchema.SEARCH_BUTTON_X, reparsed))
        assertEquals(456.25f, SettingsSchema.decodeExportValue(SettingsSchema.SEARCH_BUTTON_Y, reparsed))
    }

    @Test
    fun `导出字段类型异常时抛异常供 applyJson 整体判失败`() {
        val badInt = JSONObject().put("font_size", "abc")
        var threw = false
        try {
            SettingsSchema.decodeExportValue(SettingsSchema.FONT_SIZE, badInt)
        } catch (_: Exception) {
            threw = true
        }
        assertTrue("非数字 font_size 应抛异常", threw)

        val badBool = JSONObject().put("search_mode", "not-bool")
        threw = false
        try {
            SettingsSchema.decodeExportValue(SettingsSchema.SEARCH_MODE, badBool)
        } catch (_: Exception) {
            threw = true
        }
        assertTrue("非法布尔字段应抛异常", threw)
    }

    // ---- debug 映射 ----

    @Test
    fun `debug key 恰为 25 个且唯一`() {
        val keys = SettingsSchema.debugEntries.map { it.debug!!.key }
        assertEquals(25, keys.size)
        assertEquals("debug key 必须唯一", keys.size, keys.toSet().size)
        assertEquals(expectedDebugKeys, keys.toSet())
    }

    @Test
    fun `debug key 可反查到对应表项且映射关系不变`() {
        for (expected in expectedDebugKeys) {
            val entry = SettingsSchema.debugEntry(expected)
                ?: error("缺少 debug key: $expected")
            assertEquals(expected, entry.debug!!.key)
        }
        // 导出名与存储名不同的 6 项里，debug 桥用的是导出名（旧实现如此），
        // 只有 danmaku 例外：debug 用存储名 danmaku_enabled 而不是导出名 danmaku
        assertEquals(SettingsSchema.BOTTOM_NAV_ENABLED, SettingsSchema.debugEntry("bottom_nav"))
        assertEquals(SettingsSchema.LIQUID_GLASS_ENABLED, SettingsSchema.debugEntry("liquid_glass"))
        assertEquals(SettingsSchema.LIQUID_GLASS_CARDS_ENABLED, SettingsSchema.debugEntry("liquid_glass_cards"))
        assertEquals(SettingsSchema.MAIN_ADD_BUTTON_VISIBLE, SettingsSchema.debugEntry("main_add_button"))
        assertEquals(SettingsSchema.MAIN_DELETE_BUTTON_VISIBLE, SettingsSchema.debugEntry("main_delete_button"))
        assertEquals(SettingsSchema.DANMAKU_ENABLED, SettingsSchema.debugEntry("danmaku_enabled"))
        // danmaku（导出名）不是 debug key
        assertNull(SettingsSchema.debugEntry("danmaku"))
        // 带 _visible/_enabled 的存储 key 本身也不是 debug key
        assertNull(SettingsSchema.debugEntry("bottom_nav_enabled"))
        assertNull(SettingsSchema.debugEntry("liquid_glass_enabled"))
        // 未知 key 返回 null，由 DebugBridge 报 unknown pref
        assertNull(SettingsSchema.debugEntry("no_such_key"))
    }

    @Test
    fun `debug 校验范围与旧实现一致`() {
        assertEquals(12..24, SettingsSchema.FONT_SIZE.debug!!.range)
        assertEquals(0..100, SettingsSchema.BACKGROUND_ALPHA.debug!!.range)
        assertEquals(0..2, SettingsSchema.PLAY_MODE.debug!!.range)
        assertEquals(0..100, SettingsSchema.DIALOG_ALPHA.debug!!.range)
        assertEquals(0..2, SettingsSchema.AUDIO_FOCUS_MODE.debug!!.range)
        assertEquals(1..144, SettingsSchema.GLASS_REFRESH_FPS.debug!!.range)
        assertEquals(0..2, SettingsSchema.APP_ORIENTATION.debug!!.range)

        assertEquals(SettingsSchema.DebugKind.COLOR, SettingsSchema.FONT_COLOR.debug!!.kind)
        assertEquals(SettingsSchema.DebugKind.COLOR, SettingsSchema.DIALOG_BG_COLOR.debug!!.kind)
        assertEquals(SettingsSchema.DebugKind.OPTIONAL_COLOR, SettingsSchema.DIALOG_FONT_COLOR.debug!!.kind)
        assertEquals(SettingsSchema.DebugKind.BOOL, SettingsSchema.SEARCH_MODE.debug!!.kind)

        val quality = SettingsSchema.BILI_AUDIO_QUALITY.debug!!
        assertEquals(SettingsSchema.DebugKind.INT_ALLOWED, quality.kind)
        assertTrue(0 in quality.allowed)
        for (q in BiliAudioQuality.entries) {
            assertTrue("缺少音质档位 ${q.id}", q.id in quality.allowed)
        }
        // 不在枚举里的 id（如 30250）必须被拒绝，否则会存进无法识别的档位
        assertFalse(30250 in quality.allowed)
        assertEquals("unknown bili audio quality: ", quality.allowedErrorPrefix)
    }

    // ---- state prefs ----

    @Test
    fun `state prefs 恰为 18 个字段且顺序不变`() {
        val keys = SettingsSchema.statePrefs.map { it.jsonKey }
        assertEquals(expectedStatePrefKeys, keys)
        assertEquals(18, keys.size)
        assertEquals("state 字段不能重复", keys.size, keys.toSet().size)
        assertTrue(SettingsSchema.statePrefs.all { it.entry in SettingsSchema.entries })
    }

    @Test
    fun `state 输出编码处理集合 可空字符串与浮点`() {
        val collapsed = SettingsSchema.encodeStateValue(
            SettingsSchema.COLLAPSED_SECTIONS,
            linkedSetOf("ui", "music")
        )
        assertTrue(collapsed is JSONArray)
        val arr = collapsed as JSONArray
        assertEquals(
            setOf("ui", "music"),
            (0 until arr.length()).map { arr.getString(it) }.toSet()
        )

        val nullMusic = SettingsSchema.encodeStateValue(SettingsSchema.CURRENT_MUSIC_NAME, null)
        assertSame(JSONObject.NULL, nullMusic)

        val music = SettingsSchema.encodeStateValue(SettingsSchema.CURRENT_MUSIC_NAME, "song")
        assertEquals("song", music)

        val x = SettingsSchema.encodeStateValue(SettingsSchema.SEARCH_BUTTON_X, 12.5f)
        assertTrue("search_button_x 应保持 Float（JSONObject 接受）", x is Float)
        assertEquals(12.5f, x as Float)

        val size = SettingsSchema.encodeStateValue(SettingsSchema.FONT_SIZE, 18)
        assertEquals(18, size)
    }

    // ---- 兜底断言 ----

    @Test
    fun `查表函数对未知 key 行为明确`() {
        assertNull(SettingsSchema.entryOrNull("no_such_key"))
        assertEquals(SettingsSchema.FONT_SIZE, SettingsSchema.entry("font_size"))
        var threw = false
        try {
            SettingsSchema.entry("no_such_key")
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue("entry() 未知 key 应抛 IllegalStateException", threw)
    }
}
