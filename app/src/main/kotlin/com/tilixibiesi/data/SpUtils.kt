package com.tilixibiesi.data

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog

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
 * ## 加新设置项的步骤
 * 1. 在这里加一个 `KEY_*` 常量
 * 2. 加 get/save 一对方法，get 一定给默认值（老版本配置文件里没有这个键）
 * 3. 如果要支持"导出/恢复默认设置"，再去 [SettingsStore] 的
 *    `saveToFile` / `applyJson` 里各加一行映射
 *
 * ## 注意
 * 歌曲列表**不在这里**，已统一到 `DataFileUtils.saveMusicList/loadMusicList`。
 * 旧版把列表写在偏好设置 `music_list` 键里的格式已不再支持（v14 起停用迁移）。
 */
object SpUtils {

    private const val TAG = "SpUtils"
    private const val KEY_CURRENT_MUSIC_NAME = "current_music_name"
    private const val KEY_IS_PLAYING = "is_playing"
    private const val KEY_PLAY_MODE = "play_mode"
    private const val KEY_FONT_COLOR = "font_color"
    private const val KEY_FONT_SIZE = "font_size"
    private const val KEY_BACKGROUND_ALPHA = "background_alpha"
    private const val KEY_AUDIO_FOCUS_MODE = "audio_focus_mode"
    private const val KEY_DEFAULT_BACKGROUND = "default_background_path"
    private const val KEY_DEFAULT_BACKGROUND_PORTRAIT = "default_background_portrait_path"
    private const val KEY_DEFAULT_BACKGROUND_LANDSCAPE = "default_background_landscape_path"
    private const val KEY_AUTO_CACHE = "auto_cache"
    private const val KEY_BILI_AUDIO_QUALITY = "bili_audio_quality"
    private const val KEY_SHOW_TODAY_DURATION = "show_today_duration"
    private const val KEY_BILI_COOKIE = "bili_cookie"
    private const val KEY_DIALOG_BG_COLOR = "dialog_bg_color"
    private const val KEY_DIALOG_FONT_COLOR = "dialog_font_color"
    private const val KEY_DIALOG_ALPHA = "dialog_alpha"
    private const val KEY_AUTO_LOAD_DEFAULT = "auto_load_default"
    private const val KEY_BOTTOM_NAV_ENABLED = "bottom_nav_enabled"
    private const val KEY_LIQUID_GLASS_ENABLED = "liquid_glass_enabled"
    private const val KEY_LIQUID_GLASS_CARDS_ENABLED = "liquid_glass_cards_enabled"
    private const val KEY_GLASS_REFRESH_FPS = "glass_refresh_fps"
    private const val KEY_MAIN_ADD_BUTTON_VISIBLE = "main_add_button_visible"
    private const val KEY_MAIN_DELETE_BUTTON_VISIBLE = "main_delete_button_visible"
    private const val KEY_MAIN_SOURCE_BILI_ZONE = "main_source_bili_zone"
    private const val KEY_AUTO_CHECK_UPDATE = "auto_check_update"
    private const val KEY_ACCEPT_PRE_RELEASE_UPDATE = "accept_pre_release_update"
    private const val KEY_LAST_UPDATE_CHECK_AT = "last_update_check_at"

    private const val KEY_APP_ORIENTATION = "app_orientation"
    private const val KEY_COLLAPSED_SECTIONS = "collapsed_sections"
    private const val KEY_DANMAKU_ENABLED = "danmaku_enabled"
    const val AUDIO_FOCUS_CALL_LEVEL = 0
    const val AUDIO_FOCUS_FULL_EXCLUSIVE = 1
    const val AUDIO_FOCUS_TRANSIENT = 2

    const val DEFAULT_FONT_COLOR = "#1A1B21"

    /** 偏好读写统一走 [PrefsManager]；context 参数只是为了保持调用点签名一致，实际未使用。 */
    private fun getSp(@Suppress("UNUSED_PARAMETER") context: Context?): Prefs =
        PrefsManager.main()

    fun savePlayState(context: Context, musicName: String?, isPlaying: Boolean) {
        getSp(context).edit()
            .putString(KEY_CURRENT_MUSIC_NAME, musicName)
            .putBoolean(KEY_IS_PLAYING, isPlaying)
            .apply()
    }

    fun getCurrentMusicName(context: Context): String? {
        return getSp(context).getString(KEY_CURRENT_MUSIC_NAME, null)
    }

    fun savePlayMode(context: Context, mode: Int) {
        getSp(context).edit().putInt(KEY_PLAY_MODE, mode).apply()
    }
    fun getPlayMode(context: Context): Int =
        getSp(context).getInt(KEY_PLAY_MODE, PlayMode.SINGLE_LOOP.ordinal)

    fun saveFontColor(context: Context, color: String) {
        getSp(context).edit().putString(KEY_FONT_COLOR, color).apply()
    }
    fun getFontColor(context: Context): String =
        getSp(context).getString(KEY_FONT_COLOR, DEFAULT_FONT_COLOR) ?: DEFAULT_FONT_COLOR

    fun saveFontSize(context: Context, size: Int) {
        getSp(context).edit().putInt(KEY_FONT_SIZE, size).apply()
    }
    fun getFontSize(context: Context): Int =
        getSp(context).getInt(KEY_FONT_SIZE, 15)

    fun saveBackgroundAlpha(context: Context, alpha: Int) {
        getSp(context).edit().putInt(KEY_BACKGROUND_ALPHA, alpha).apply()
    }
    fun getBackgroundAlpha(context: Context): Int =
        getSp(context).getInt(KEY_BACKGROUND_ALPHA, 100)

    fun getBottomNavEnabled(context: Context): Boolean =
        getSp(context).getBoolean(KEY_BOTTOM_NAV_ENABLED, false)
    fun setBottomNavEnabled(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_BOTTOM_NAV_ENABLED, enabled).apply()
    }

    fun getLiquidGlassEnabled(context: Context): Boolean {
        val sp = getSp(context)
        if (!sp.contains(KEY_LIQUID_GLASS_ENABLED)) return Build.VERSION.SDK_INT >= 31
        return sp.getBoolean(KEY_LIQUID_GLASS_ENABLED, false)
    }
    fun setLiquidGlassEnabled(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_LIQUID_GLASS_ENABLED, enabled).apply()
    }

    fun getLiquidGlassCardsEnabled(context: Context): Boolean {
        val sp = getSp(context)
        if (!sp.contains(KEY_LIQUID_GLASS_CARDS_ENABLED)) return getLiquidGlassEnabled(context)
        return sp.getBoolean(KEY_LIQUID_GLASS_CARDS_ENABLED, false)
    }
    fun setLiquidGlassCardsEnabled(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_LIQUID_GLASS_CARDS_ENABLED, enabled).apply()
    }

    fun migrateLiquidGlassCardsSetting(context: Context) {
        val sp = getSp(context)
        if (sp.contains(KEY_LIQUID_GLASS_CARDS_ENABLED)) return
        sp.edit()
            .putBoolean(KEY_LIQUID_GLASS_CARDS_ENABLED, getLiquidGlassEnabled(context))
            .apply()
    }

    // ---- 液态玻璃视频背景刷新率 ----
    // 抓帧节流档位；值即目标 fps。30 为默认（观感流畅且开销可控）。
    const val GLASS_FPS_MIN = 1
    const val GLASS_FPS_10 = 10
    const val GLASS_FPS_30 = 30
    const val GLASS_FPS_60 = 60
    const val GLASS_FPS_120 = 120
    const val GLASS_FPS_144 = 144
    private const val GLASS_FPS_DEFAULT = GLASS_FPS_30

    /** 目标刷新率（fps）。读到的值不一定是合法档位，调用方自行 coerce。 */
    fun getGlassRefreshFps(context: Context): Int =
        getSp(context).getInt(KEY_GLASS_REFRESH_FPS, GLASS_FPS_DEFAULT)

    fun setGlassRefreshFps(context: Context, fps: Int) {
        getSp(context).edit().putInt(KEY_GLASS_REFRESH_FPS, fps).apply()
    }

    /**
     * 一帧的时间间隔（ms）：**抓视频帧**与**玻璃背景重采**共用这一节奏。
     *
     * 单一设置 [getGlassRefreshFps] 同时驱动两条链路，避免"用户调高抓帧率、
     * 玻璃却按渲染帧率无限重采"造成的主线程过载。下限 4ms 防极端值打满 CPU。
     */
    fun glassFrameIntervalMs(context: Context): Long =
        (1000L / getGlassRefreshFps(context).coerceIn(1, GLASS_FPS_144))
            .coerceAtLeast(4L)

    fun isMainAddButtonVisible(context: Context): Boolean =
        getSp(context).getBoolean(KEY_MAIN_ADD_BUTTON_VISIBLE, true)

    fun setMainAddButtonVisible(context: Context, visible: Boolean) {
        getSp(context).edit().putBoolean(KEY_MAIN_ADD_BUTTON_VISIBLE, visible).apply()
    }

    fun isMainDeleteButtonVisible(context: Context): Boolean =
        getSp(context).getBoolean(KEY_MAIN_DELETE_BUTTON_VISIBLE, true)

    fun setMainDeleteButtonVisible(context: Context, visible: Boolean) {
        getSp(context).edit().putBoolean(KEY_MAIN_DELETE_BUTTON_VISIBLE, visible).apply()
    }

    fun isMainSourceBiliZone(context: Context): Boolean =
        getSp(context).getBoolean(KEY_MAIN_SOURCE_BILI_ZONE, true)

    fun setMainSourceBiliZone(context: Context, biliZone: Boolean) {
        getSp(context).edit().putBoolean(KEY_MAIN_SOURCE_BILI_ZONE, biliZone).apply()
    }

    /** 自动检查更新开关，默认开启。 */
    fun isAutoCheckUpdateEnabled(context: Context): Boolean =
        getSp(context).getBoolean(KEY_AUTO_CHECK_UPDATE, true)

    fun setAutoCheckUpdateEnabled(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_AUTO_CHECK_UPDATE, enabled).apply()
    }

    /**
     * 是否接受预发布版更新，**默认关闭**。
     *
     * 预发布包来自 test 分支的自动构建，没有经过正式发布前的真机验证。
     * 默认不接受，用户显式开启后才会把 `app_Pre-release-` 也纳入更新判定
     * （见 [com.tilixibiesi.util.UpdateChecker.pickLatest]）。
     */
    fun isAcceptPreReleaseUpdate(context: Context): Boolean =
        getSp(context).getBoolean(KEY_ACCEPT_PRE_RELEASE_UPDATE, false)

    fun setAcceptPreReleaseUpdate(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_ACCEPT_PRE_RELEASE_UPDATE, enabled).apply()
    }

    /**
     * 上次检查更新的时间戳（毫秒）。
     *
     * 用"上次检查时间"而不是"上次弹窗时间"：检查失败也得记账，
     * 否则网络不通时每次打开应用都会重新请求一遍 GitHub。
     */
    fun getLastUpdateCheckAt(context: Context): Long =
        getSp(context).getLong(KEY_LAST_UPDATE_CHECK_AT, 0L)

    fun setLastUpdateCheckAt(context: Context, at: Long) {
        getSp(context).edit().putLong(KEY_LAST_UPDATE_CHECK_AT, at).apply()
    }

    const val APP_ORIENTATION_FOLLOW_SYSTEM = 0
    const val APP_ORIENTATION_LANDSCAPE = 1
    const val APP_ORIENTATION_PORTRAIT = 2

    fun getAppOrientation(context: Context): Int =
        getSp(context).getInt(KEY_APP_ORIENTATION, APP_ORIENTATION_FOLLOW_SYSTEM)

    fun saveAppOrientation(context: Context, orientation: Int) {
        getSp(context).edit().putInt(KEY_APP_ORIENTATION, orientation).apply()
    }

    fun getScreenOrientation(context: Context): Int = when (getAppOrientation(context)) {
        APP_ORIENTATION_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        APP_ORIENTATION_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    fun getCollapsedSections(context: Context): Set<String> =
        getSp(context).getStringSet(KEY_COLLAPSED_SECTIONS, emptySet()) ?: emptySet()
    fun setCollapsedSections(context: Context, sections: Set<String>) {
        getSp(context).edit().putStringSet(KEY_COLLAPSED_SECTIONS, sections).apply()
    }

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
        getSp(context).getBoolean("search_mode", true)
    fun saveSearchMode(context: Context, enableSearchPage: Boolean) {
        getSp(context).edit().putBoolean("search_mode", enableSearchPage).apply()
    }

    fun getVolumeKeySwitch(context: Context): Boolean =
        getSp(context).getBoolean("volume_key_switch", false)
    fun saveVolumeKeySwitch(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean("volume_key_switch", enabled).apply()
    }

    fun saveSearchButtonPosition(context: Context, x: Float, y: Float) {
        getSp(context).edit().putFloat("search_btn_x", x).putFloat("search_btn_y", y).apply()
    }
    fun getSearchButtonX(context: Context): Float =
        getSp(context).getFloat("search_btn_x", -1f)
    fun getSearchButtonY(context: Context): Float =
        getSp(context).getFloat("search_btn_y", -1f)

    /**
     * 默认背景只存**文件名**（如 `default_background.jpg`），不存绝对路径。
     *
     * 绝对路径绑死了当时的存储根：用户换根之后它会指向旧目录（图就"没了"），
     * 导出到别的设备上也还原不了。解析统一走 [AppPaths.defaultBackgroundDir]。
     */
    fun saveDefaultBackgroundPath(context: Context, path: String) {
        val name = if (path.contains('/')) File(path).name else path
        getSp(context).edit().putString(KEY_DEFAULT_BACKGROUND, name).apply()
    }
    fun getDefaultBackgroundPath(context: Context): String =
        getSp(context).getString(KEY_DEFAULT_BACKGROUND, "") ?: ""

    /** 竖屏 / 横屏默认背景各自存文件名，未单独设置时回落到旧的单张默认背景。 */
    fun saveDefaultBackgroundPortraitPath(context: Context, path: String) {
        val name = if (path.contains('/')) File(path).name else path
        getSp(context).edit().putString(KEY_DEFAULT_BACKGROUND_PORTRAIT, name).apply()
    }
    fun getDefaultBackgroundPortraitPath(context: Context): String =
        getSp(context).getString(KEY_DEFAULT_BACKGROUND_PORTRAIT, "") ?: ""

    fun saveDefaultBackgroundLandscapePath(context: Context, path: String) {
        val name = if (path.contains('/')) File(path).name else path
        getSp(context).edit().putString(KEY_DEFAULT_BACKGROUND_LANDSCAPE, name).apply()
    }
    fun getDefaultBackgroundLandscapePath(context: Context): String =
        getSp(context).getString(KEY_DEFAULT_BACKGROUND_LANDSCAPE, "") ?: ""

    fun getAudioFocusMode(context: Context): Int =
        getSp(context).getInt(KEY_AUDIO_FOCUS_MODE, AUDIO_FOCUS_FULL_EXCLUSIVE)
    fun saveAudioFocusMode(context: Context, mode: Int) {
        getSp(context).edit().putInt(KEY_AUDIO_FOCUS_MODE, mode).apply()
    }

    fun isAutoCacheEnabled(context: Context): Boolean =
        getSp(context).getBoolean(KEY_AUTO_CACHE, true)
    fun setAutoCacheEnabled(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_AUTO_CACHE, enabled).apply()
    }

    fun getBiliAudioQuality(context: Context): Int =
        getSp(context).getInt(KEY_BILI_AUDIO_QUALITY, 0)
    fun saveBiliAudioQuality(context: Context, qualityId: Int) {
        getSp(context).edit().putInt(KEY_BILI_AUDIO_QUALITY, qualityId).apply()
    }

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
        getSp(context).getString(KEY_BILI_COOKIE, "") ?: ""

    internal fun saveLegacyBiliCookie(context: Context, cookie: String) {
        getSp(context).edit().putString(KEY_BILI_COOKIE, cookie).apply()
    }

    internal fun clearLegacyBiliCookie(context: Context) {
        getSp(context).edit().remove(KEY_BILI_COOKIE).apply()
    }

    enum class PlayMode { SEQUENCE, SINGLE_LOOP, RANDOM }

    fun saveDialogBgColor(context: Context, color: String) {
        getSp(context).edit().putString(KEY_DIALOG_BG_COLOR, color).apply()
    }
    fun getDialogBgColor(context: Context): String =
        getSp(context).getString(KEY_DIALOG_BG_COLOR, "#FFFFFF") ?: "#FFFFFF"

    fun isShowTodayDurationEnabled(context: Context): Boolean =
        getSp(context).getBoolean(KEY_SHOW_TODAY_DURATION, false)
    fun setShowTodayDurationEnabled(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_SHOW_TODAY_DURATION, enabled).apply()
    }

    fun isDanmakuEnabled(context: Context): Boolean =
        getSp(context).getBoolean(KEY_DANMAKU_ENABLED, true)

    fun setDanmakuEnabled(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_DANMAKU_ENABLED, enabled).apply()
    }

    fun isAutoLoadDefaultEnabled(context: Context): Boolean =
        getSp(context).getBoolean(KEY_AUTO_LOAD_DEFAULT, true)

    fun setAutoLoadDefaultEnabled(context: Context, enabled: Boolean) {
        getSp(context).edit().putBoolean(KEY_AUTO_LOAD_DEFAULT, enabled).apply()
    }

    fun saveDialogFontColor(context: Context, color: String) {
        getSp(context).edit().putString(KEY_DIALOG_FONT_COLOR, color).apply()
    }
    fun getDialogFontColor(context: Context): String =
        getSp(context).getString(KEY_DIALOG_FONT_COLOR, "") ?: ""

    fun saveDialogAlpha(context: Context, alpha: Int) {
        getSp(context).edit().putInt(KEY_DIALOG_ALPHA, alpha).apply()
    }
    fun getDialogAlpha(context: Context): Int =
        getSp(context).getInt(KEY_DIALOG_ALPHA, 100)
    fun clearCacheFilesOnly(context: Context) {
        AppExecutors.io.execute {
            WebViewMetricsCleaner.purgeWebViewArtifacts(context.applicationContext)
        }
    }
}
