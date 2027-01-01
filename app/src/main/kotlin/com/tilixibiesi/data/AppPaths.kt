package com.tilixibiesi.data

import java.io.File

/**
 * 全部应用数据目录的唯一来源。
 *
 * 所有相对路径都最终会由 [StoragePaths] 拼到当前存储根
 * （默认 `/sdcard/.Path/system/axeron/long/Android`，运行期可切到应用私有目录
 * `/data/data/com.tilixibiesi`）之下。新增目录时请只在这里加一个常量或函数，
 * 不要在业务代码里再写路径字面量——
 * 否则切换存储根时会出现"只迁了一半数据"的问题。
 *
 * 本对象只负责"路径长什么样"，不负责创建目录、不做 IO。
 */
object AppPaths {

    /** 本地音乐目录（用户可直接访问的原始音频文件）。 */
    const val MUSIC_DIR_REL = "TilixiBiesiMusic"

    /** 默认背景图目录，竖屏与横屏各一张（`default_portrait.*` / `default_landscape.*`），兼容旧的 `default_background.*`。 */
    const val DEFAULT_BG_REL = "default_bg/"

    const val DEFAULT_BG_PORTRAIT_PREFIX = "default_portrait"
    const val DEFAULT_BG_LANDSCAPE_PREFIX = "default_landscape"
    const val DEFAULT_BG_LEGACY_PREFIX = "default_background"

    /** 远程语言包目录。 */
    const val LANG_DIR_REL = "language/"

    /**
     * 各类缓存根目录。
     *
     * 用 `caches` 而不用 `cache`：存储根被切到应用私有数据目录
     * `/data/data/com.tilixibiesi` 时，系统的 `context.cacheDir` 正是其中的 `cache/`，
     * 同名会让系统清缓存/低存储回收直接把音频缓存、封面、歌词与音质索引一起删掉。
     */
    const val CACHE_REL = "caches"

    /** B 站音频缓存目录。 */
    const val BILI_CACHE_REL = "$CACHE_REL/bilibili"

    /** 视频封面缓存目录。 */
    const val COVER_CACHE_REL = "$CACHE_REL/Videocover"

    /** 歌词缓存目录。 */
    const val LYRIC_CACHE_REL = "$CACHE_REL/Lyric"

    /** 结构化数据（歌单、屏蔽词、播放记录等）根目录。 */
    const val APPDATA_REL = "Appdata"

    /** B 站账号 Cookie 目录。 */
    const val COOKIE_DIR_REL = APPDATA_REL + "/cookie"

    /** B 站视频播放进度目录。 */
    const val PROGRESS_REL = APPDATA_REL + "/progress"

    /** 应用自更新的 APK 暂存目录。 */
    const val UPDATE_REL = APPDATA_REL + "/update"

    fun mp4DownloadDir(): File = StoragePaths.resolveWrite("mp4/")

    fun progressDir(): File = StoragePaths.resolveWrite(PROGRESS_REL)

    fun updateDir(): File = StoragePaths.resolveWrite(UPDATE_REL)

    fun subtitleDir(): File = StoragePaths.resolveWrite("subtitle/")

    fun audioCacheDir(): File = StoragePaths.resolveWrite(CACHE_REL)

    fun biliAudioCacheDir(): File = StoragePaths.resolveWrite(BILI_CACHE_REL)

    fun biliCoverDir(): File = StoragePaths.resolveWrite(COVER_CACHE_REL)

    fun lyricDir(): File = StoragePaths.resolveWrite(LYRIC_CACHE_REL)

    fun defaultBackgroundDir(): File = StoragePaths.resolveWrite(DEFAULT_BG_REL)

    fun musicDir(): File = StoragePaths.resolveWrite(MUSIC_DIR_REL)

    private val ILLEGAL_FILE_CHARS = Regex("[\\\\/:*?\"<>|]")

    private const val MAX_NAME_LENGTH = 100

    /** 只替换 FAT/Windows 非法文件名字符，不改变其它字符或长度。 */
    fun replaceIllegalFileChars(name: String): String = name.replace(ILLEGAL_FILE_CHARS, "_")

    fun sanitizeName(name: String): String {
        val cleaned = replaceIllegalFileChars(name).trim().trimEnd('.')
        val limited = if (cleaned.length > MAX_NAME_LENGTH) cleaned.substring(0, MAX_NAME_LENGTH) else cleaned
        return limited.trimEnd('.', ' ').ifEmpty { "unnamed" }
    }
}
