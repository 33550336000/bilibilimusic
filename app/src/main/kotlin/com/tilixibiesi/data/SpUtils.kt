package com.tilixibiesi.data

import com.tilixibiesi.util.AppExecutors

import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build

import java.io.File
/**
 * 全部**应用设置项**的读写门面（名字沿用自早期用 SharedPreferences 的时期）。
 *
 * 每个设置项一对方法：`getXxx(context)` 带默认值，`saveXxx(context, v)` 写入。
 * 底层不是 SharedPreferences，而是 [PrefsManager] 提供的 JSON 文件（见 [RootPrefs]）；
 * `context` 参数只是为了调用点统一，绝大多数方法并不会真的用它。
 *
 * key、类型、默认值、导出/调试映射都在 [SettingsSchema] 一张表里；本类只做带类型的
 * 薄读写与历史上的特殊行为（平台默认、只存文件名、clearAll 保留背景路径等）。
 *
 * ## 加新设置项的步骤
 * 1. 在 [SettingsSchema] 里加一个 `Entry`（含 key、类型、默认值）
 * 2. 在这里加 get/save 一对方法，get 一定给默认值（老版本配置文件里没有这个键）
 * 3. 如果要支持"导出/恢复默认设置"，在表项里填 `exportKey`；
 *    要支持 debug 桥 `pref` 命令，在表项里填 `debug`
 *
 * ## 注意
 * 歌曲列表**不在这里**，已统一到 `DataFileUtils.saveMusicList/loadMusicList`。
 * 旧版把列表写在偏好设置 `music_list` 键里的格式已不再支持（v14 起停用迁移）。
 */
object SpUtils {

    const val AUDIO_FOCUS_CALL_LEVEL = SettingsSchema.AUDIO_FOCUS_CALL_LEVEL
    const val AUDIO_FOCUS_FULL_EXCLUSIVE = SettingsSchema.AUDIO_FOCUS_FULL_EXCLUSIVE
    const val AUDIO_FOCUS_TRANSIENT = SettingsSchema.AUDIO_FOCUS_TRANSIENT

    const val DEFAULT_FONT_COLOR = SettingsSchema.DEFAULT_FONT_COLOR

    /** 偏好读写统一走 [PrefsManager]；context 参数只是为了保持调用点签名一致，实际未使用。 */
    private fun getSp(@Suppress("UNUSED_PARAMETER") context: Context?): Prefs =
        PrefsManager.main()

    // ---- 表驱动的读写底层 ----

    @Suppress("UNCHECKED_CAST")
    private fun asStringSet(value: Any?): Set<String>? = value as? Set<String>

    private fun readValue(context: Context, entry: SettingsSchema.Entry): Any? {
        val sp = getSp(context)
        return when (entry.type) {
            SettingsSchema.ValueType.BOOL -> readBool(context, entry)
            SettingsSchema.ValueType.INT -> sp.getInt(entry.key, entry.defaultValue as Int)
            SettingsSchema.ValueType.LONG -> sp.getLong(entry.key, entry.defaultValue as Long)
            SettingsSchema.ValueType.FLOAT -> sp.getFloat(entry.key, entry.defaultValue as Float)
            SettingsSchema.ValueType.STRING -> {
                val def = entry.defaultValue as String?
                sp.getString(entry.key, def) ?: def
            }
            SettingsSchema.ValueType.STRING_SET -> {
                val def = asStringSet(entry.defaultValue) ?: emptySet()
                sp.getStringSet(entry.key, def) ?: def
            }
        }
    }

    /**
     * 布尔项读取。液态玻璃两项有平台相关默认：
     * - `liquid_glass_enabled` 未存储时默认 API 31+ 开启；
     * - `liquid_glass_cards_enabled` 未存储时回落到 `liquid_glass_enabled` 的当前值。
     */
    private fun readBool(context: Context, entry: SettingsSchema.Entry): Boolean {
        val sp = getSp(context)
        val isPlatformDefault = entry.key == SettingsSchema.KEY_LIQUID_GLASS_ENABLED ||
            entry.key == SettingsSchema.KEY_LIQUID_GLASS_CARDS_ENABLED
        if (isPlatformDefault && !sp.contains(entry.key)) {
            val fallback = SettingsSchema.defaultValueFor(
                entry = entry,
                sdkInt = Build.VERSION.SDK_INT
            ) {
                readBool(context, SettingsSchema.LIQUID_GLASS_ENABLED)
            }
            return fallback as Boolean
        }
        return sp.getBoolean(entry.key, entry.defaultValue as Boolean)
    }

    private fun writeValue(context: Context, entry: SettingsSchema.Entry, value: Any?) {
        val editor = getSp(context).edit()
        val updated = when (entry.type) {
            SettingsSchema.ValueType.BOOL -> editor.putBoolean(entry.key, value as Boolean)
            SettingsSchema.ValueType.INT -> editor.putInt(entry.key, value as Int)
            SettingsSchema.ValueType.LONG -> editor.putLong(entry.key, value as Long)
            SettingsSchema.ValueType.FLOAT -> editor.putFloat(entry.key, value as Float)
            SettingsSchema.ValueType.STRING -> editor.putString(entry.key, value as String?)
            SettingsSchema.ValueType.STRING_SET -> editor.putStringSet(entry.key, asStringSet(value))
        }
        updated.apply()
    }

    /**
     * 供 [SettingsStore] / `DebugBridge` 表驱动读写使用：按 [SettingsSchema.Entry] 读当前值。
     *
     * 与各 `getXxx` 方法完全同源（同一 [readValue]），平台默认、类型转换不会两套。
     */
    internal fun readEntry(context: Context, entry: SettingsSchema.Entry): Any? =
        readValue(context, entry)

    /** 供 [SettingsStore] / `DebugBridge` 表驱动写入使用；值类型须与 [SettingsSchema.Entry.type] 匹配。 */
    internal fun writeEntry(context: Context, entry: SettingsSchema.Entry, value: Any?) {
        writeValue(context, entry, value)
    }

    // ---- 播放状态 ----

    fun savePlayState(context: Context, musicName: String?, isPlaying: Boolean) {
        getSp(context).edit()
            .putString(SettingsSchema.CURRENT_MUSIC_NAME.key, musicName)
            .putBoolean(SettingsSchema.IS_PLAYING.key, isPlaying)
            .apply()
    }

    fun getCurrentMusicName(context: Context): String? =
        readValue(context, SettingsSchema.CURRENT_MUSIC_NAME) as String?

    // ---- 播放模式 / 外观 ----

    fun savePlayMode(context: Context, mode: Int) {
        writeValue(context, SettingsSchema.PLAY_MODE, mode)
    }
    fun getPlayMode(context: Context): Int =
        readValue(context, SettingsSchema.PLAY_MODE) as Int

    fun saveFontColor(context: Context, color: String) {
        writeValue(context, SettingsSchema.FONT_COLOR, color)
    }
    fun getFontColor(context: Context): String =
        readValue(context, SettingsSchema.FONT_COLOR) as String

    fun saveFontSize(context: Context, size: Int) {
        writeValue(context, SettingsSchema.FONT_SIZE, size)
    }
    fun getFontSize(context: Context): Int =
        readValue(context, SettingsSchema.FONT_SIZE) as Int

    fun saveBackgroundAlpha(context: Context, alpha: Int) {
        writeValue(context, SettingsSchema.BACKGROUND_ALPHA, alpha)
    }
    fun getBackgroundAlpha(context: Context): Int =
        readValue(context, SettingsSchema.BACKGROUND_ALPHA) as Int

    // ---- 底部导航 / 液态玻璃 ----

    fun getBottomNavEnabled(context: Context): Boolean =
        readValue(context, SettingsSchema.BOTTOM_NAV_ENABLED) as Boolean
    fun setBottomNavEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.BOTTOM_NAV_ENABLED, enabled)
    }

    fun getLiquidGlassEnabled(context: Context): Boolean =
        readBool(context, SettingsSchema.LIQUID_GLASS_ENABLED)
    fun setLiquidGlassEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.LIQUID_GLASS_ENABLED, enabled)
    }

    fun getLiquidGlassCardsEnabled(context: Context): Boolean =
        readBool(context, SettingsSchema.LIQUID_GLASS_CARDS_ENABLED)
    fun setLiquidGlassCardsEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.LIQUID_GLASS_CARDS_ENABLED, enabled)
    }

    fun migrateLiquidGlassCardsSetting(context: Context) {
        val sp = getSp(context)
        if (sp.contains(SettingsSchema.LIQUID_GLASS_CARDS_ENABLED.key)) return
        sp.edit()
            .putBoolean(
                SettingsSchema.LIQUID_GLASS_CARDS_ENABLED.key,
                getLiquidGlassEnabled(context)
            )
            .apply()
    }

    // ---- 液态玻璃视频背景刷新率 ----
    // 抓帧节流档位；值即目标 fps。30 为默认（观感流畅且开销可控）。
    const val GLASS_FPS_MIN = SettingsSchema.GLASS_FPS_MIN
    const val GLASS_FPS_10 = SettingsSchema.GLASS_FPS_10
    const val GLASS_FPS_30 = SettingsSchema.GLASS_FPS_30
    const val GLASS_FPS_60 = SettingsSchema.GLASS_FPS_60
    const val GLASS_FPS_120 = SettingsSchema.GLASS_FPS_120
    const val GLASS_FPS_144 = SettingsSchema.GLASS_FPS_144

    /** 目标刷新率（fps）。读到的值不一定是合法档位，调用方自行 coerce。 */
    fun getGlassRefreshFps(context: Context): Int =
        readValue(context, SettingsSchema.GLASS_REFRESH_FPS) as Int

    fun setGlassRefreshFps(context: Context, fps: Int) {
        writeValue(context, SettingsSchema.GLASS_REFRESH_FPS, fps)
    }

    /**
     * 一帧的时间间隔（ms）：**抓视频帧**与**玻璃背景重采**共用这一节奏。
     *
     * 单一设置 [getGlassRefreshFps] 同时驱动两条链路，避免"用户调高抓帧率、
     * 玻璃却按渲染帧率无限重采"造成的主线程过载。下限 4ms 防极端值打满 CPU。
     */
    fun glassFrameIntervalMs(context: Context): Long =
        (1000L / getGlassRefreshFps(context).coerceIn(SettingsSchema.GLASS_FPS_MIN, GLASS_FPS_144))
            .coerceAtLeast(4L)

    // ---- 主界面按钮 / 数据源 / 更新 ----

    fun isMainAddButtonVisible(context: Context): Boolean =
        readValue(context, SettingsSchema.MAIN_ADD_BUTTON_VISIBLE) as Boolean

    fun setMainAddButtonVisible(context: Context, visible: Boolean) {
        writeValue(context, SettingsSchema.MAIN_ADD_BUTTON_VISIBLE, visible)
    }

    fun isMainDeleteButtonVisible(context: Context): Boolean =
        readValue(context, SettingsSchema.MAIN_DELETE_BUTTON_VISIBLE) as Boolean

    fun setMainDeleteButtonVisible(context: Context, visible: Boolean) {
        writeValue(context, SettingsSchema.MAIN_DELETE_BUTTON_VISIBLE, visible)
    }

    fun isMainSourceBiliZone(context: Context): Boolean =
        readValue(context, SettingsSchema.MAIN_SOURCE_BILI_ZONE) as Boolean

    fun setMainSourceBiliZone(context: Context, biliZone: Boolean) {
        writeValue(context, SettingsSchema.MAIN_SOURCE_BILI_ZONE, biliZone)
    }

    /** 自动检查更新开关，默认开启。 */
    fun isAutoCheckUpdateEnabled(context: Context): Boolean =
        readValue(context, SettingsSchema.AUTO_CHECK_UPDATE) as Boolean

    fun setAutoCheckUpdateEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.AUTO_CHECK_UPDATE, enabled)
    }

    /**
     * 是否接受预发布版更新，**默认关闭**。
     *
     * 预发布包来自 test 分支的自动构建，没有经过正式发布前的真机验证。
     * 默认不接受，用户显式开启后才会把 `app_Pre-release-` 也纳入更新判定
     * （见 [com.tilixibiesi.util.UpdateChecker.pickLatest]）。
     */
    fun isAcceptPreReleaseUpdate(context: Context): Boolean =
        readValue(context, SettingsSchema.ACCEPT_PRE_RELEASE_UPDATE) as Boolean

    fun setAcceptPreReleaseUpdate(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.ACCEPT_PRE_RELEASE_UPDATE, enabled)
    }

    /**
     * 上次检查更新的时间戳（毫秒）。
     *
     * 用"上次检查时间"而不是"上次弹窗时间"：检查失败也得记账，
     * 否则网络不通时每次打开应用都会重新请求一遍 GitHub。
     */
    fun getLastUpdateCheckAt(context: Context): Long =
        readValue(context, SettingsSchema.LAST_UPDATE_CHECK_AT) as Long

    fun setLastUpdateCheckAt(context: Context, at: Long) {
        writeValue(context, SettingsSchema.LAST_UPDATE_CHECK_AT, at)
    }

    // ---- 屏幕方向 ----

    const val APP_ORIENTATION_FOLLOW_SYSTEM = SettingsSchema.APP_ORIENTATION_FOLLOW_SYSTEM
    const val APP_ORIENTATION_LANDSCAPE = SettingsSchema.APP_ORIENTATION_LANDSCAPE
    const val APP_ORIENTATION_PORTRAIT = SettingsSchema.APP_ORIENTATION_PORTRAIT

    fun getAppOrientation(context: Context): Int =
        readValue(context, SettingsSchema.APP_ORIENTATION) as Int

    fun saveAppOrientation(context: Context, orientation: Int) {
        writeValue(context, SettingsSchema.APP_ORIENTATION, orientation)
    }

    fun getScreenOrientation(context: Context): Int = when (getAppOrientation(context)) {
        APP_ORIENTATION_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        APP_ORIENTATION_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    // ---- 折叠分区 / 搜索 ----

    @Suppress("UNCHECKED_CAST")
    fun getCollapsedSections(context: Context): Set<String> =
        readValue(context, SettingsSchema.COLLAPSED_SECTIONS) as Set<String>
    fun setCollapsedSections(context: Context, sections: Set<String>) {
        writeValue(context, SettingsSchema.COLLAPSED_SECTIONS, sections)
    }

    /**
     * 清空所有设置，但**保留三个默认背景路径**（文件名）。
     *
     * 背景文件本身是用户拷进来的资源，未被要求清理；如果一次"恢复默认"把路径也清掉，
     * 文件就成孤儿了。
     */
    fun clearAll(context: Context) {
        val defaultBg = getDefaultBackgroundPath(context)
        val portraitBg = getDefaultBackgroundPortraitPath(context)
        val landscapeBg = getDefaultBackgroundLandscapePath(context)
        getSp(context).edit().clear().apply()
        if (defaultBg.isNotEmpty()) saveDefaultBackgroundPath(context, defaultBg)
        if (portraitBg.isNotEmpty()) saveDefaultBackgroundPortraitPath(context, portraitBg)
        if (landscapeBg.isNotEmpty()) saveDefaultBackgroundLandscapePath(context, landscapeBg)
    }

    fun getSearchMode(context: Context): Boolean =
        readValue(context, SettingsSchema.SEARCH_MODE) as Boolean
    fun saveSearchMode(context: Context, enableSearchPage: Boolean) {
        writeValue(context, SettingsSchema.SEARCH_MODE, enableSearchPage)
    }

    fun getVolumeKeySwitch(context: Context): Boolean =
        readValue(context, SettingsSchema.VOLUME_KEY_SWITCH) as Boolean
    fun saveVolumeKeySwitch(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.VOLUME_KEY_SWITCH, enabled)
    }

    fun saveSearchButtonPosition(context: Context, x: Float, y: Float) {
        getSp(context).edit()
            .putFloat(SettingsSchema.SEARCH_BUTTON_X.key, x)
            .putFloat(SettingsSchema.SEARCH_BUTTON_Y.key, y)
            .apply()
    }
    fun getSearchButtonX(context: Context): Float =
        readValue(context, SettingsSchema.SEARCH_BUTTON_X) as Float
    fun getSearchButtonY(context: Context): Float =
        readValue(context, SettingsSchema.SEARCH_BUTTON_Y) as Float

    /**
     * 默认背景只存**文件名**（如 `default_background.jpg`），不存绝对路径。
     *
     * 绝对路径绑死了当时的存储根：用户换根之后它会指向旧目录（图就"没了"），
     * 导出到别的设备上也还原不了。解析统一走 [AppPaths.defaultBackgroundDir]。
     */
    internal fun writeBackgroundName(context: Context, entry: SettingsSchema.Entry, path: String) {
        val name = if (path.contains('/')) File(path).name else path
        writeValue(context, entry, name)
    }

    fun saveDefaultBackgroundPath(context: Context, path: String) {
        writeBackgroundName(context, SettingsSchema.DEFAULT_BACKGROUND_PATH, path)
    }
    fun getDefaultBackgroundPath(context: Context): String =
        readValue(context, SettingsSchema.DEFAULT_BACKGROUND_PATH) as String

    /** 竖屏 / 横屏默认背景各自存文件名，未单独设置时回落到旧的单张默认背景。 */
    fun saveDefaultBackgroundPortraitPath(context: Context, path: String) {
        writeBackgroundName(context, SettingsSchema.DEFAULT_BACKGROUND_PORTRAIT_PATH, path)
    }
    fun getDefaultBackgroundPortraitPath(context: Context): String =
        readValue(context, SettingsSchema.DEFAULT_BACKGROUND_PORTRAIT_PATH) as String

    fun saveDefaultBackgroundLandscapePath(context: Context, path: String) {
        writeBackgroundName(context, SettingsSchema.DEFAULT_BACKGROUND_LANDSCAPE_PATH, path)
    }
    fun getDefaultBackgroundLandscapePath(context: Context): String =
        readValue(context, SettingsSchema.DEFAULT_BACKGROUND_LANDSCAPE_PATH) as String

    // ---- 音频 / 缓存 ----

    fun getAudioFocusMode(context: Context): Int =
        readValue(context, SettingsSchema.AUDIO_FOCUS_MODE) as Int
    fun saveAudioFocusMode(context: Context, mode: Int) {
        writeValue(context, SettingsSchema.AUDIO_FOCUS_MODE, mode)
    }

    fun isAutoCacheEnabled(context: Context): Boolean =
        readValue(context, SettingsSchema.AUTO_CACHE) as Boolean
    fun setAutoCacheEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.AUTO_CACHE, enabled)
    }

    fun getBiliAudioQuality(context: Context): Int =
        readValue(context, SettingsSchema.BILI_AUDIO_QUALITY) as Int
    fun saveBiliAudioQuality(context: Context, qualityId: Int) {
        writeValue(context, SettingsSchema.BILI_AUDIO_QUALITY, qualityId)
    }

    // ---- B 站 Cookie（存储已迁到 BiliCookieStore） ----

    /**
     * **请求侧** Cookie：登录身份不可用时会自动回退到游客身份（`buvid3`/`buvid4`），
     * 只有连游客身份都还没取到时才返回空串（匿名）。
     *
     * 绝大多数 B 站接口都该用这个——它自带"登录 Cookie 失效就临时降级"的回退语义，
     * 不需要调用点自己判断。见 [BiliCookieStore.get]。
     *
     * 注意返回非空**不等于**"用户已登录"：判断"这次是不是登录身份"请用
     * [BiliCookieStore.isLoginIdentity]。
     */
    fun getBiliCookie(context: Context): String = BiliCookieStore.get(context)

    /**
     * 磁盘上真实的 Cookie，**不受降级影响**。
     *
     * 只给"用户到底有没有登录"这类界面用（我的页、登录流程、退出登录）。
     * 用 [getBiliCookie] 会把降级期误判成"未登录"，把已登录用户显示成掉线。
     */
    fun getRawBiliCookie(context: Context): String = BiliCookieStore.getRaw(context)

    fun saveBiliCookie(context: Context, cookie: String) = BiliCookieStore.save(context, cookie)

    internal fun readLegacyBiliCookie(context: Context): String =
        readValue(context, SettingsSchema.BILI_COOKIE) as String

    internal fun saveLegacyBiliCookie(context: Context, cookie: String) {
        writeValue(context, SettingsSchema.BILI_COOKIE, cookie)
    }

    internal fun clearLegacyBiliCookie(context: Context) {
        getSp(context).edit().remove(SettingsSchema.BILI_COOKIE.key).apply()
    }

    enum class PlayMode { SEQUENCE, SINGLE_LOOP, RANDOM }

    // ---- 弹窗外观 ----

    fun saveDialogBgColor(context: Context, color: String) {
        writeValue(context, SettingsSchema.DIALOG_BG_COLOR, color)
    }
    fun getDialogBgColor(context: Context): String =
        readValue(context, SettingsSchema.DIALOG_BG_COLOR) as String

    fun isShowTodayDurationEnabled(context: Context): Boolean =
        readValue(context, SettingsSchema.SHOW_TODAY_DURATION) as Boolean
    fun setShowTodayDurationEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.SHOW_TODAY_DURATION, enabled)
    }

    fun isDanmakuEnabled(context: Context): Boolean =
        readValue(context, SettingsSchema.DANMAKU_ENABLED) as Boolean

    fun setDanmakuEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.DANMAKU_ENABLED, enabled)
    }

    fun isAutoLoadDefaultEnabled(context: Context): Boolean =
        readValue(context, SettingsSchema.AUTO_LOAD_DEFAULT) as Boolean

    fun setAutoLoadDefaultEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.AUTO_LOAD_DEFAULT, enabled)
    }

    fun saveDialogFontColor(context: Context, color: String) {
        writeValue(context, SettingsSchema.DIALOG_FONT_COLOR, color)
    }
    fun getDialogFontColor(context: Context): String =
        readValue(context, SettingsSchema.DIALOG_FONT_COLOR) as String

    fun saveDialogAlpha(context: Context, alpha: Int) {
        writeValue(context, SettingsSchema.DIALOG_ALPHA, alpha)
    }
    fun getDialogAlpha(context: Context): Int =
        readValue(context, SettingsSchema.DIALOG_ALPHA) as Int

    fun clearCacheFilesOnly(context: Context) {
        AppExecutors.io.execute {
            WebViewMetricsCleaner.purgeWebViewArtifacts(context.applicationContext)
        }
    }
}
