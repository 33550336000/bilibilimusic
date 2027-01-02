package com.tilixibiesi.data

import com.tilixibiesi.util.AppExecutors

import android.content.Context
import android.content.pm.ActivityInfo
import android.os.Build

import java.io.File
/**
 * 全部应用设置项的读写门面。底层为 [PrefsManager] 提供的 JSON 文件（[RootPrefs]），
 * `context` 仅用于保持调用点签名一致。key、类型、默认值与导出/debug 映射均在 [SettingsSchema]；
 * 新增设置项须先在 [SettingsSchema] 加 `Entry`，再在此加带默认值的 get/save 一对方法。
 * 歌曲列表不在这里，统一走 `DataFileUtils.saveMusicList/loadMusicList`。
 */
object SpUtils {

    const val AUDIO_FOCUS_CALL_LEVEL = SettingsSchema.AUDIO_FOCUS_CALL_LEVEL
    const val AUDIO_FOCUS_FULL_EXCLUSIVE = SettingsSchema.AUDIO_FOCUS_FULL_EXCLUSIVE
    const val AUDIO_FOCUS_TRANSIENT = SettingsSchema.AUDIO_FOCUS_TRANSIENT

    const val DEFAULT_FONT_COLOR = SettingsSchema.DEFAULT_FONT_COLOR

    /** 偏好读写统一走 [PrefsManager]；context 参数仅保持调用点签名一致，实际未使用。 */
    private fun getSp(@Suppress("UNUSED_PARAMETER") context: Context?): Prefs =
        PrefsManager.main()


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

    /** 布尔项读取：液态玻璃两项未存储时按 [SettingsSchema.defaultValueFor] 取平台默认。 */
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

    /** 供 [SettingsStore] / `DebugBridge` 按 [SettingsSchema.Entry] 表驱动读，与各 `getXxx` 同源。 */
    internal fun readEntry(context: Context, entry: SettingsSchema.Entry): Any? =
        readValue(context, entry)

    /** 供 [SettingsStore] / `DebugBridge` 表驱动写；值类型须与 [SettingsSchema.Entry.type] 匹配。 */
    internal fun writeEntry(context: Context, entry: SettingsSchema.Entry, value: Any?) {
        writeValue(context, entry, value)
    }


    fun savePlayState(context: Context, musicName: String?, isPlaying: Boolean) {
        getSp(context).edit()
            .putString(SettingsSchema.CURRENT_MUSIC_NAME.key, musicName)
            .putBoolean(SettingsSchema.IS_PLAYING.key, isPlaying)
            .apply()
    }

    fun getCurrentMusicName(context: Context): String? =
        readValue(context, SettingsSchema.CURRENT_MUSIC_NAME) as String?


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


    fun getBottomNavEnabled(context: Context): Boolean =
        readValue(context, SettingsSchema.BOTTOM_NAV_ENABLED) as Boolean
    fun setBottomNavEnabled(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.BOTTOM_NAV_ENABLED, enabled)
    }

    fun getDpadNavPriority(context: Context): Boolean =
        readValue(context, SettingsSchema.DPAD_NAV_PRIORITY) as Boolean
    fun saveDpadNavPriority(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.DPAD_NAV_PRIORITY, enabled)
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

    /** 视频背景液态玻璃抓帧节奏（内部自动值，不向用户提供设置项） */
    const val GLASS_FPS_MIN = SettingsSchema.GLASS_FPS_MIN
    const val GLASS_FPS_144 = SettingsSchema.GLASS_FPS_144

    /** 视频背景抓帧目标帧率（fps）；读到的值未必是合法档位，调用方自行 coerce。 */
    fun getGlassRefreshFps(context: Context): Int =
        readValue(context, SettingsSchema.GLASS_REFRESH_FPS) as Int

    fun setGlassRefreshFps(context: Context, fps: Int) {
        writeValue(context, SettingsSchema.GLASS_REFRESH_FPS, fps)
    }

    /** 按 [getGlassRefreshFps] 计算 `TextureView.getBitmap` 节流间隔（ms），下限 4ms 防打满 CPU。 */
    fun glassFrameIntervalMs(context: Context): Long =
        (1000L / getGlassRefreshFps(context).coerceIn(SettingsSchema.GLASS_FPS_MIN, GLASS_FPS_144))
            .coerceAtLeast(4L)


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

    /** 是否接受预发布更新，默认关闭；开启后 `app_Pre-release-` 纳入 [com.tilixibiesi.util.UpdateChecker.pickLatest]。 */
    fun isAcceptPreReleaseUpdate(context: Context): Boolean =
        readValue(context, SettingsSchema.ACCEPT_PRE_RELEASE_UPDATE) as Boolean

    fun setAcceptPreReleaseUpdate(context: Context, enabled: Boolean) {
        writeValue(context, SettingsSchema.ACCEPT_PRE_RELEASE_UPDATE, enabled)
    }

    /** 上次检查更新的时间戳（毫秒）；检查失败也记账，避免网络不通时每次启动都请求 GitHub。 */
    fun getLastUpdateCheckAt(context: Context): Long =
        readValue(context, SettingsSchema.LAST_UPDATE_CHECK_AT) as Long

    fun setLastUpdateCheckAt(context: Context, at: Long) {
        writeValue(context, SettingsSchema.LAST_UPDATE_CHECK_AT, at)
    }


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


    @Suppress("UNCHECKED_CAST")
    fun getCollapsedSections(context: Context): Set<String> =
        readValue(context, SettingsSchema.COLLAPSED_SECTIONS) as Set<String>
    fun setCollapsedSections(context: Context, sections: Set<String>) {
        writeValue(context, SettingsSchema.COLLAPSED_SECTIONS, sections)
    }

    /** 清空所有设置，但保留三个默认背景路径（文件名），避免用户拷入的背景文件成为孤儿。 */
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

    /** 默认背景只存文件名、不存绝对路径，解析统一走 [AppPaths.defaultBackgroundDir]（兼容换存储根与跨设备导出）。 */
    internal fun writeBackgroundName(context: Context, entry: SettingsSchema.Entry, path: String) {
        val name = if (path.contains('/')) File(path).name else path
        writeValue(context, entry, name)
    }

    fun saveDefaultBackgroundPath(context: Context, path: String) {
        writeBackgroundName(context, SettingsSchema.DEFAULT_BACKGROUND_PATH, path)
    }
    fun getDefaultBackgroundPath(context: Context): String =
        readValue(context, SettingsSchema.DEFAULT_BACKGROUND_PATH) as String

    /** 横竖屏默认背景各存文件名，未设置时回落到单张默认背景（见 [writeBackgroundName]）。 */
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

    /** B 站 Cookie：存储已迁到 [BiliCookieStore]。 */

    /**
     * 请求侧 Cookie：登录身份不可用时自动回退游客身份（[BiliCookieStore.get]），
     * 绝大多数 B 站接口用此值；非空不等于已登录，登录态判定用 [BiliCookieStore.isLoginIdentity]。
     */
    fun getBiliCookie(context: Context): String = BiliCookieStore.get(context)

    /** 磁盘上真实的 Cookie，不受降级影响；仅用于「是否已登录」等界面，见 [BiliCookieStore.getRaw]。 */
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
