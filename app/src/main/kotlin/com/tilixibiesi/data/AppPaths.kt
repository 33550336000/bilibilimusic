package com.tilixibiesi.data

import java.io.File

/**
 * 全部应用数据目录的唯一来源。
 *
 * 所有相对路径都以 [ANDROID_REL] 为共同前缀，最终会由 [StoragePaths] 拼到当前存储根
 * （默认 `/sdcard/.Path`）之下。新增目录时请只在这里加一个常量或函数，
 * 不要在业务代码里再写 "system/axeron/long/Android/..." 这样的字面量——
 * 否则切换存储根时会出现"只迁了一半数据"的问题。
 *
 * 本对象只负责"路径长什么样"，不负责创建目录、不做 IO。
 */
object AppPaths {

    /** 数据区相对路径前缀，所有子目录都挂在它下面。 */
    const val ANDROID_REL = "system/axeron/long/Android/"

    /** 本地音乐目录（用户可直接访问的原始音频文件）。 */
    const val MUSIC_DIR_REL = ANDROID_REL + "TilixiBiesiMusic"

    /** 默认背景图目录，竖屏与横屏各一张（`default_portrait.*` / `default_landscape.*`），兼容旧的 `default_background.*`。 */
    const val DEFAULT_BG_REL = ANDROID_REL + "default_bg/"

    const val DEFAULT_BG_PORTRAIT_PREFIX = "default_portrait"
    const val DEFAULT_BG_LANDSCAPE_PREFIX = "default_landscape"
    const val DEFAULT_BG_LEGACY_PREFIX = "default_background"

    /** 远程语言包目录。 */
    const val LANG_DIR_REL = ANDROID_REL + "language/"

    /** 各类缓存根目录。 */
    const val CACHE_REL = ANDROID_REL + "cache"

    /** B 站音频缓存目录。 */
    const val BILI_CACHE_REL = ANDROID_REL + "cache/bilibili"

    /** 视频封面缓存目录。 */
    const val COVER_CACHE_REL = ANDROID_REL + "cache/Videocover"

    /** 歌词缓存目录。 */
    const val LYRIC_CACHE_REL = ANDROID_REL + "cache/Lyric"

    /** 结构化数据（歌单、屏蔽词、播放记录等）根目录。 */
    const val APPDATA_REL = ANDROID_REL + "Appdata"

    /** B 站账号 Cookie 目录。 */
    const val COOKIE_DIR_REL = APPDATA_REL + "/cookie"

    /** B 站视频播放进度目录。 */
    const val PROGRESS_REL = APPDATA_REL + "/progress"

    /** 应用自更新的 APK 暂存目录。 */
    const val UPDATE_REL = APPDATA_REL + "/update"

    fun mp4DownloadDir(): File = StoragePaths.resolveWrite(ANDROID_REL + "mp4/")

    fun progressDir(): File = StoragePaths.resolveWrite(PROGRESS_REL)

    fun updateDir(): File = StoragePaths.resolveWrite(UPDATE_REL)

    fun subtitleDir(): File = StoragePaths.resolveWrite(ANDROID_REL + "subtitle/")

    fun audioCacheDir(): File = StoragePaths.resolveWrite(CACHE_REL)

    fun biliAudioCacheDir(): File = StoragePaths.resolveWrite(BILI_CACHE_REL)

    fun biliCoverDir(): File = StoragePaths.resolveWrite(COVER_CACHE_REL)

    fun lyricDir(): File = StoragePaths.resolveWrite(LYRIC_CACHE_REL)

    fun defaultBackgroundDir(): File = StoragePaths.resolveWrite(DEFAULT_BG_REL)

    fun musicDir(): File = StoragePaths.resolveWrite(MUSIC_DIR_REL)

    private val ILLEGAL_FILE_CHARS = Regex("[\\\\/:*?\"<>|]")

    private const val MAX_NAME_LENGTH = 100

    fun sanitizeName(name: String): String {
        val cleaned = name.replace(ILLEGAL_FILE_CHARS, "_").trim().trimEnd('.')
        val limited = if (cleaned.length > MAX_NAME_LENGTH) cleaned.substring(0, MAX_NAME_LENGTH) else cleaned
        return limited.trimEnd('.', ' ').ifEmpty { "unnamed" }
    }
}
