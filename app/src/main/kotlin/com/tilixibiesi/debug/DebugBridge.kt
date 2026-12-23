package com.tilixibiesi.debug

import com.tilixibiesi.bili.BiliAudioQuality
import com.tilixibiesi.bili.BiliRateLimit
import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.data.BiliCookieStore
import com.tilixibiesi.data.BiliProfileStore
import com.tilixibiesi.data.SettingsStore
import com.tilixibiesi.data.SpUtils
import com.tilixibiesi.data.StoragePaths
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.ui.PlaylistDetailActivity
import com.tilixibiesi.ui.SelectMusicActivity
import com.tilixibiesi.ui.page.MoreSettingsPage
import com.tilixibiesi.ui.page.showDefaultBackgroundDialog
import com.tilixibiesi.ui.page.showUnifyDefaultBackgroundDialog
import com.tilixibiesi.ui.page.SongsPage
import com.tilixibiesi.util.ActivityTracker
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.BackgroundHelper
import com.tilixibiesi.util.MusicServiceCommands
import com.tilixibiesi.util.PlaybackStatsWriter
import com.tilixibiesi.util.UpdateChecker

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import org.json.JSONObject

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * ADB 调试桥的命令入口。
 *
 * 通过 `adb shell content call --uri content://com.tilixibiesi.debugbridge/ --method <命令> --arg <参数>`
 * 调用项目内的公开/内部方法，返回 `{"ok":true,"data":...}` 或
 * `{"ok":false,"errorCode":"INVALID_ARG|INVALID_STATE|TIMEOUT|...","error":"..."}`。
 *
 * 线程约定：`ContentProvider.call()` 跑在 binder 线程，所有命令投递到主线程执行并短暂等待；
 * 超时返回 `timeout`，已投递的任务仍会继续执行。命令保持短小，网络请求等慢操作不要直接塞进来。
 *
 * 命令：
 * - `ping`
 * - `state`
 * - `logs [clear] [--tag <tag>] [--keyword <文字>] [--limit <n>]`
 * - `page <playlist|songs|search|me|settings|more_settings|0..5>`
 * - `music <play|pause|toggle|next|prev|stop|seek <ms>|mode <sequence|single_loop|random|0..2>>`（`play` 后可跟下标）
 * - `pref <get|set> <key> [value]`
 * - `bg <state|set <portrait|landscape> <file>|unify <portrait|landscape>>`
 * - `dialog <default-bg|unify-bg>`
 * - `bili`：B 站登录态与限速/降级窗口（只读）
 * - `stats [rawName]`：播放时长统计（只读；参数省略时用当前曲目）
 * - `update`：更新相关本地状态（只读，不触发网络请求）
 * - `storage`：存储根与各缓存目录的文件数/体积（只读）
 */
object DebugBridge {

    private const val TAG = "DebugBridge"

    private const val MAIN_TIMEOUT_MS = 5000L

    fun execute(context: Context?, method: String?, arg: String?): String {
        if (context == null) return fail("context_unavailable", "NO_CONTEXT")
        val command = method?.trim().orEmpty()
        if (command.isEmpty()) return fail("missing_method", "MISSING_METHOD")
        val argText = arg?.trim().orEmpty()
        val result = runOnMain {
            try {
                val data = dispatch(context.applicationContext, command, argText)
                JSONObject().put("ok", true).put("data", data).toString()
            } catch (e: IllegalArgumentException) {
                fail(e.message ?: "invalid argument", "INVALID_ARG")
            } catch (e: IllegalStateException) {
                fail(e.message ?: "invalid state", "INVALID_STATE")
            }
        }
        AppLog.d(TAG, "$command ${argText.take(120)} -> ${result.take(300)}")
        return result
    }

    private fun runOnMain(block: () -> String): String {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).getOrElse { fail(it.message ?: it.javaClass.simpleName, "INTERNAL") }
        }
        val latch = CountDownLatch(1)
        val holder = AtomicReference<String>()
        val handler = Handler(Looper.getMainLooper())
        val posted = handler.post {
            holder.set(runCatching(block).getOrElse { fail(it.message ?: it.javaClass.simpleName, "INTERNAL") })
            latch.countDown()
        }
        if (!posted) return fail("main_thread_post_failed", "INTERNAL")
        val finished = runCatching { latch.await(MAIN_TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) return fail("timeout", "TIMEOUT")
        return holder.get() ?: fail("no_result", "INTERNAL")
    }

    private fun fail(message: String, code: String = "ERROR"): String =
        JSONObject().put("ok", false).put("errorCode", code).put("error", message).toString()

    private fun dispatch(context: Context, command: String, arg: String): Any = when (command) {
        "ping" -> JSONObject()
            .put("pong", true)
            .put("version", UpdateChecker.currentVersionName(context))
        "state" -> buildState(context)
        "logs" -> logsCommand(arg)
        "page" -> switchPage(context, arg)
        "music" -> musicCommand(context, arg)
        "pref" -> prefCommand(context, arg)
        "bg" -> backgroundCommand(context, arg)
        "dialog" -> dialogCommand(arg)
        "bili" -> biliState(context)
        "stats" -> statsCommand(arg)
        "update" -> updateState(context)
        "storage" -> storageState()
        else -> throw IllegalArgumentException("unknown command: $command")
    }

    private fun buildState(context: Context): JSONObject {
        val activity = ActivityTracker.current()
        val state = JSONObject()
            .put("version", UpdateChecker.currentVersionName(context))
            .put("activity", activity?.javaClass?.simpleName ?: "")
            .put("playing", MusicPlayerService.isPlaying)
            .put("track", MusicPlayerService.currentPlayingName ?: "")
            .put("rawTrack", MusicPlayerService.currentPlayingRawName ?: "")
            .put("trackIndex", MusicPlayerService.currentPlayingIndex)
            .put("serviceRunning", MusicPlayerService.isServiceRunning)
            .put("playMode", SpUtils.getPlayMode(context))
            .put("appVisible", MusicPlayerService.appVisible)
        if (activity is MainPagerActivity) {
            val page = activity.debugPageIndex()
            state.put("page", page).put("pageName", pageName(page))
            // 运行时 UI 实际状态：与 prefs 的设置值对照，用于发现"设置改了但界面没刷新"
            val songsPage = activity.debugPageOrNull(MainPagerActivity.PAGE_SONGS) as? SongsPage
            state.put(
                "ui",
                JSONObject()
                    .put("searchButton", songsPage?.debugSearchButtonState() ?: JSONObject.NULL)
            )
        } else {
            state.put("page", -1)
        }
        state.put("background", backgroundState(context))
        state.put("bili", biliState(context))
        state.put("stats", statsCommand(""))
        state.put("update", updateState(context))
        state.put(
            "prefs",
            JSONObject()
                .put("font_size", SpUtils.getFontSize(context))
                .put("font_color", SpUtils.getFontColor(context))
                .put("background_alpha", SpUtils.getBackgroundAlpha(context))
                .put("search_mode", SpUtils.getSearchMode(context))
                .put("bottom_nav", SpUtils.getBottomNavEnabled(context))
                .put("liquid_glass", SpUtils.getLiquidGlassEnabled(context))
                .put("liquid_glass_cards", SpUtils.getLiquidGlassCardsEnabled(context))
                .put("glass_refresh_fps", SpUtils.getGlassRefreshFps(context))
                .put("main_source_bili_zone", SpUtils.isMainSourceBiliZone(context))
                .put("auto_cache", SpUtils.isAutoCacheEnabled(context))
                .put("bili_audio_quality", SpUtils.getBiliAudioQuality(context))
                .put("app_orientation", SpUtils.getAppOrientation(context))
                .put("play_mode", SpUtils.getPlayMode(context))
                .put("last_update_check_at", SpUtils.getLastUpdateCheckAt(context))
                .put("collapsed_sections", org.json.JSONArray(SpUtils.getCollapsedSections(context)))
                .put("current_music_name", SpUtils.getCurrentMusicName(context) ?: JSONObject.NULL)
                .put("search_button_x", SpUtils.getSearchButtonX(context))
                .put("search_button_y", SpUtils.getSearchButtonY(context))
        )
        return state
    }

    /**
     * B 站身份与风控的只读快照。只读取内存/文件状态，不触发任何网络请求。
     * 登录态、降级窗口、限速窗口分开给，便于区分“没登录”“临时降级”“全局停摆”。
     */
    private fun biliState(context: Context): JSONObject {
        val profile = BiliProfileStore.load()
        return JSONObject()
            .put("hasCookie", BiliCookieStore.has(context))
            .put("hasLoginCookie", BiliCookieStore.hasLogin())
            .put("hasGuestCookie", BiliCookieStore.getGuest().isNotEmpty())
            .put("currentIsLogin", BiliCookieStore.isLoginIdentity(BiliCookieStore.get(context)))
            .put("cookieSuspended", BiliCookieStore.isSuspended())
            .put("cookieSuspendRemainingMs", BiliCookieStore.remainingMs())
            .put("rateLimited", BiliRateLimit.isLimited())
            .put("rateLimitRemainingMs", BiliRateLimit.remainingMs())
            .put(
                "profile",
                if (profile == null) JSONObject.NULL else JSONObject()
                    .put("mid", profile.mid)
                    .put("uname", profile.uname)
                    .put("face", profile.face)
                    .put("loginAt", profile.loginAt)
                    .put("complete", profile.isComplete)
            )
    }

    /**
     * 播放时长统计。参数省略时用当前曲目原始名；传 rawName 可读任意曲目。
     * 只做内存快照读取，不触发 load/flush 等落盘动作。
     */
    private fun statsCommand(arg: String): JSONObject {
        val rawName = arg.trim().takeIf { it.isNotEmpty() }
            ?: MusicPlayerService.currentPlayingRawName
        val snapshot = PlaybackStatsWriter.todaySnapshot()
        return JSONObject()
            .put("query", rawName ?: JSONObject.NULL)
            .put("todayTotalSeconds", PlaybackStatsWriter.todayTotalSeconds())
            .put("todaySecondsForQuery", rawName?.let { snapshot[it] } ?: 0L)
            .put("trackedToday", snapshot.size)
    }

    /**
     * 更新相关的本地状态。只读：版本号、上次检查时间、下载目录内容；
     * 不调用 fetchLatest / download，不产生网络流量。
     */
    private fun updateState(context: Context): JSONObject {
        val dir = UpdateChecker.downloadDir()
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        return JSONObject()
            .put("currentVersion", UpdateChecker.currentVersionName(context))
            .put("lastCheckAt", SpUtils.getLastUpdateCheckAt(context))
            .put("downloadDir", dir.absolutePath)
            .put("downloadedApks", org.json.JSONArray(files.map { it.name }))
    }

    /** 存储根与各缓存目录的文件数/体积。只读遍历，不修改任何文件。 */
    private fun storageState(): JSONObject {
        val dirs = listOf(
            "audioCache" to AppPaths.audioCacheDir(),
            "biliAudioCache" to AppPaths.biliAudioCacheDir(),
            "coverCache" to AppPaths.biliCoverDir(),
            "lyricCache" to AppPaths.lyricDir(),
            "update" to AppPaths.updateDir(),
            "defaultBackground" to AppPaths.defaultBackgroundDir(),
            "music" to AppPaths.musicDir(),
            "subtitle" to AppPaths.subtitleDir(),
            "progress" to AppPaths.progressDir()
        )
        val out = JSONObject().put("root", StoragePaths.root())
        for ((name, dir) in dirs) {
            out.put(name, dirStats(dir))
        }
        return out
    }

    /**
     * 只统计直接子文件，不做深层递归：本命令跑在主线程且有 5 秒超时，
     * 缓存目录按约定是扁平的（音频/封面都是 `<目录>/<文件名>`），数一层即可，
     * 避免文件多时卡 UI 或触发 TIMEOUT。
     */
    private fun dirStats(dir: File): JSONObject {
        val files = dir.listFiles()?.filter { it.isFile }.orEmpty()
        return JSONObject()
            .put("path", dir.absolutePath)
            .put("exists", dir.exists())
            .put("fileCount", files.size)
            .put("bytes", files.sumOf { it.length() })
    }

    /**
     * 读取 AppLog 内存日志。参数：`clear` 单独使用清空日志；
     * `--tag <tag>` 精确过滤 tag，`--keyword <文字>` 包含过滤消息，`--limit <n>` 限制条数。
     */
    private fun logsCommand(arg: String): Any {
        val tokens = arg.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.firstOrNull()?.lowercase() == "clear") {
            AppLog.clear()
            return JSONObject().put("cleared", true)
        }
        var tag: String? = null
        var keyword: String? = null
        var limit = 200
        var i = 0
        while (i < tokens.size) {
            when (tokens[i].lowercase()) {
                "--tag" -> tag = tokens.getOrNull(++i)
                    ?: throw IllegalArgumentException("--tag requires a value")
                "--keyword" -> keyword = tokens.getOrNull(++i)
                    ?: throw IllegalArgumentException("--keyword requires a value")
                "--limit" -> limit = tokens.getOrNull(++i)?.toIntOrNull()
                    ?: throw IllegalArgumentException("--limit requires an integer")
                else -> throw IllegalArgumentException("unknown logs option: ${tokens[i]}")
            }
            i++
        }
        val lines = AppLog.snapshot(tag = tag, keyword = keyword, limit = limit)
        return JSONObject()
            .put("count", lines.size)
            .put("lines", org.json.JSONArray(lines))
    }

    private fun switchPage(context: Context, arg: String): Any {
        val target = pageIndex(arg)
        val current = ActivityTracker.current()
        if (current is MainPagerActivity) {
            current.setPage(target, false)
            val actual = current.debugPageIndex()
            return JSONObject()
                .put("requested", target)
                .put("page", actual)
                .put("name", pageName(actual))
                .put("confirmed", actual == target)
        }
        context.startActivity(Intent(context, MainPagerActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainPagerActivity.EXTRA_TARGET_PAGE, target)
        })
        return JSONObject().put("started", true).put("requested", target)
            .put("page", target).put("name", pageName(target))
    }

    private fun pageIndex(arg: String): Int = when (val key = arg.lowercase()) {
        "playlist" -> MainPagerActivity.PAGE_PLAYLIST
        "songs" -> MainPagerActivity.PAGE_SONGS
        "search" -> MainPagerActivity.PAGE_SEARCH
        "me" -> MainPagerActivity.PAGE_ME
        "settings" -> MainPagerActivity.PAGE_SETTINGS
        "more_settings" -> MainPagerActivity.PAGE_MORE_SETTINGS
        else -> key.toIntOrNull()?.takeIf { it in 0..MainPagerActivity.PAGE_MORE_SETTINGS }
            ?: throw IllegalArgumentException("unknown page: $arg")
    }

    private fun pageName(index: Int): String = when (index) {
        MainPagerActivity.PAGE_PLAYLIST -> "playlist"
        MainPagerActivity.PAGE_SONGS -> "songs"
        MainPagerActivity.PAGE_SEARCH -> "search"
        MainPagerActivity.PAGE_ME -> "me"
        MainPagerActivity.PAGE_SETTINGS -> "settings"
        MainPagerActivity.PAGE_MORE_SETTINGS -> "more_settings"
        else -> index.toString()
    }

    private fun musicCommand(context: Context, arg: String): Any {
        val parts = arg.split(Regex("\\s+"), limit = 2)
        val action = parts.firstOrNull()?.lowercase().orEmpty()
        val param = parts.getOrNull(1)?.trim().orEmpty()
        when (action) {
            "play" -> if (param.isEmpty()) {
                MusicServiceCommands.send(context, MusicPlayerService.ACTION_PLAY)
            } else {
                val index = param.toIntOrNull() ?: throw IllegalArgumentException("invalid position: $param")
                MusicServiceCommands.send(
                    context,
                    MusicPlayerService.ACTION_PLAY,
                    MusicPlayerService.EXTRA_POSITION to index
                )
            }
            "pause" -> MusicServiceCommands.send(context, MusicPlayerService.ACTION_PAUSE)
            "toggle" -> if (MusicPlayerService.isPlaying) {
                MusicServiceCommands.send(context, MusicPlayerService.ACTION_PAUSE)
            } else {
                if (MusicPlayerService.currentPlayingName == null) {
                    throw IllegalStateException("no current track")
                }
                MusicServiceCommands.send(context, MusicPlayerService.ACTION_PLAY)
            }
            "next" -> MusicServiceCommands.send(context, MusicPlayerService.ACTION_NEXT)
            "prev" -> MusicServiceCommands.send(context, MusicPlayerService.ACTION_PREV)
            "stop" -> MusicServiceCommands.send(context, MusicPlayerService.ACTION_STOP)
            "seek" -> {
                val ms = param.toIntOrNull() ?: throw IllegalArgumentException("invalid position: $param")
                MusicServiceCommands.send(
                    context,
                    MusicPlayerService.ACTION_SEEK,
                    MusicPlayerService.EXTRA_SEEK_POSITION to ms
                )
                MusicServiceCommands.send(context, MusicPlayerService.ACTION_REQUEST_PROGRESS)
            }
            "mode" -> {
                val ordinal = when (param.lowercase()) {
                    "sequence" -> SpUtils.PlayMode.SEQUENCE.ordinal
                    "single", "single_loop" -> SpUtils.PlayMode.SINGLE_LOOP.ordinal
                    "random" -> SpUtils.PlayMode.RANDOM.ordinal
                    else -> param.toIntOrNull()?.takeIf { it in 0..SpUtils.PlayMode.entries.lastIndex }
                        ?: throw IllegalArgumentException("unknown mode: $param")
                }
                MusicServiceCommands.send(
                    context,
                    MusicPlayerService.ACTION_SWITCH_MODE,
                    MusicPlayerService.EXTRA_MODE to ordinal
                )
            }
            else -> throw IllegalArgumentException("unknown music action: $action")
        }
        // 播放命令通过广播异步生效，此处回读的是"当前"状态，可能比命令晚一个广播周期；
        // accepted 表示命令已投递，playbackState 是读回的实际值，两者分开给 AI 判断。
        return playbackState(context)
            .put("action", action)
            .put("accepted", true)
            .put("readbackMayLag", true)
    }

    private fun playbackState(context: Context): JSONObject = JSONObject()
        .put("playing", MusicPlayerService.isPlaying)
        .put("track", MusicPlayerService.currentPlayingName ?: "")
        .put("rawTrack", MusicPlayerService.currentPlayingRawName ?: "")
        .put("trackIndex", MusicPlayerService.currentPlayingIndex)
        .put("serviceRunning", MusicPlayerService.isServiceRunning)
        .put("playMode", SpUtils.getPlayMode(context))

    private fun prefCommand(context: Context, arg: String): Any {
        val parts = arg.split(Regex("\\s+"), limit = 3)
        val op = parts.getOrNull(0)?.lowercase().orEmpty()
        val key = parts.getOrNull(1)?.lowercase().orEmpty()
        return when (op) {
            "get" -> {
                val value = readPref(context, key) ?: throw IllegalArgumentException("unknown pref: $key")
                JSONObject().put("key", key).put("value", value)
            }
            "set" -> {
                val value = parts.getOrNull(2)?.trim().orEmpty()
                if (value.isEmpty() && key != "dialog_font_color") {
                    throw IllegalArgumentException("missing value for $key")
                }
                writePref(context, key, value)
                afterPrefChanged(context, key)
                JSONObject().put("key", key).put("value", readPref(context, key) ?: "")
            }
            else -> throw IllegalArgumentException("unknown pref action: $op (use get|set)")
        }
    }

    private fun readPref(context: Context, key: String): Any? = when (key) {
        "font_color" -> SpUtils.getFontColor(context)
        "font_size" -> SpUtils.getFontSize(context)
        "background_alpha" -> SpUtils.getBackgroundAlpha(context)
        "play_mode" -> SpUtils.getPlayMode(context)
        "dialog_bg_color" -> SpUtils.getDialogBgColor(context)
        "dialog_font_color" -> SpUtils.getDialogFontColor(context)
        "dialog_alpha" -> SpUtils.getDialogAlpha(context)
        "audio_focus_mode" -> SpUtils.getAudioFocusMode(context)
        "bili_audio_quality" -> SpUtils.getBiliAudioQuality(context)
        "search_mode" -> SpUtils.getSearchMode(context)
        "volume_key_switch" -> SpUtils.getVolumeKeySwitch(context)
        "auto_cache" -> SpUtils.isAutoCacheEnabled(context)
        "show_today_duration" -> SpUtils.isShowTodayDurationEnabled(context)
        "bottom_nav" -> SpUtils.getBottomNavEnabled(context)
        "liquid_glass" -> SpUtils.getLiquidGlassEnabled(context)
        "liquid_glass_cards" -> SpUtils.getLiquidGlassCardsEnabled(context)
        "glass_refresh_fps" -> SpUtils.getGlassRefreshFps(context)
        "main_add_button" -> SpUtils.isMainAddButtonVisible(context)
        "main_delete_button" -> SpUtils.isMainDeleteButtonVisible(context)
        "main_source_bili_zone" -> SpUtils.isMainSourceBiliZone(context)
        "auto_check_update" -> SpUtils.isAutoCheckUpdateEnabled(context)
        "accept_pre_release_update" -> SpUtils.isAcceptPreReleaseUpdate(context)
        "app_orientation" -> SpUtils.getAppOrientation(context)
        "auto_load_default" -> SpUtils.isAutoLoadDefaultEnabled(context)
        "danmaku_enabled" -> SpUtils.isDanmakuEnabled(context)
        else -> null
    }

    private fun writePref(context: Context, key: String, value: String) {
        when (key) {
            "font_color" -> {
                requireColor(value)
                SpUtils.saveFontColor(context, value)
            }
            "font_size" -> SpUtils.saveFontSize(context, parseInt(value, 12..24, key))
            "background_alpha" -> SpUtils.saveBackgroundAlpha(context, parseInt(value, 0..100, key))
            "play_mode" -> SpUtils.savePlayMode(context, parseInt(value, 0..2, key))
            "dialog_bg_color" -> {
                requireColor(value)
                SpUtils.saveDialogBgColor(context, value)
            }
            "dialog_font_color" -> {
                if (value.isNotEmpty()) requireColor(value)
                SpUtils.saveDialogFontColor(context, value)
            }
            "dialog_alpha" -> SpUtils.saveDialogAlpha(context, parseInt(value, 0..100, key))
            "audio_focus_mode" -> SpUtils.saveAudioFocusMode(context, parseInt(value, 0..2, key))
            "bili_audio_quality" -> {
                val id = value.toIntOrNull() ?: throw IllegalArgumentException("invalid $key: $value")
                if (id != 0 && BiliAudioQuality.fromId(id) == null) {
                    throw IllegalArgumentException("unknown bili audio quality: $id")
                }
                SpUtils.saveBiliAudioQuality(context, id)
            }
            "search_mode" -> SpUtils.saveSearchMode(context, parseBool(value))
            "volume_key_switch" -> SpUtils.saveVolumeKeySwitch(context, parseBool(value))
            "auto_cache" -> SpUtils.setAutoCacheEnabled(context, parseBool(value))
            "show_today_duration" -> SpUtils.setShowTodayDurationEnabled(context, parseBool(value))
            "bottom_nav" -> SpUtils.setBottomNavEnabled(context, parseBool(value))
            "liquid_glass" -> SpUtils.setLiquidGlassEnabled(context, parseBool(value))
            "liquid_glass_cards" -> SpUtils.setLiquidGlassCardsEnabled(context, parseBool(value))
            "glass_refresh_fps" -> SpUtils.setGlassRefreshFps(
                context,
                parseInt(value, 1..144, "glass_refresh_fps")
            )
            "main_add_button" -> SpUtils.setMainAddButtonVisible(context, parseBool(value))
            "main_delete_button" -> SpUtils.setMainDeleteButtonVisible(context, parseBool(value))
            "main_source_bili_zone" -> SpUtils.setMainSourceBiliZone(context, parseBool(value))
            "auto_check_update" -> SpUtils.setAutoCheckUpdateEnabled(context, parseBool(value))
            "accept_pre_release_update" -> SpUtils.setAcceptPreReleaseUpdate(context, parseBool(value))
            "app_orientation" -> SpUtils.saveAppOrientation(context, parseInt(value, 0..2, key))
            "auto_load_default" -> SpUtils.setAutoLoadDefaultEnabled(context, parseBool(value))
            "danmaku_enabled" -> SpUtils.setDanmakuEnabled(context, parseBool(value))
            else -> throw IllegalArgumentException("unknown pref: $key")
        }
    }

    private fun afterPrefChanged(context: Context, key: String) {
        val current = ActivityTracker.current()
        when (key) {
            "background_alpha" -> refreshActiveBackground()
            "search_mode", "bottom_nav" -> (current as? MainPagerActivity)?.refreshBottomNav()
            "liquid_glass" -> (current as? MainPagerActivity)?.refreshFloatingPlayerBar()
            "main_source_bili_zone" -> (current as? MainPagerActivity)?.onMainSourceChanged()
            "bili_audio_quality" -> MusicPlayerService.refreshAudioQuality(context)
            "audio_focus_mode" -> if (MusicPlayerService.isServiceRunning) {
                MusicServiceCommands.send(context, MusicPlayerService.ACTION_UPDATE_FOCUS_MODE)
            }
            "play_mode" -> if (MusicPlayerService.isServiceRunning) {
                MusicServiceCommands.send(
                    context,
                    MusicPlayerService.ACTION_SWITCH_MODE,
                    MusicPlayerService.EXTRA_MODE to SpUtils.getPlayMode(context)
                )
            }
            "app_orientation" -> current?.requestedOrientation = SpUtils.getScreenOrientation(context)
        }
    }

    private fun backgroundCommand(context: Context, arg: String): Any {
        val parts = arg.split(Regex("\\s+"), limit = 3)
        val action = parts.getOrNull(0)?.lowercase().orEmpty()
        return when (action) {
            "state" -> backgroundState(context)
            "set" -> {
                val direction = parts.getOrNull(1)?.lowercase().orEmpty()
                val path = parts.getOrNull(2)?.trim().orEmpty()
                if (direction != "portrait" && direction != "landscape") {
                    throw IllegalArgumentException("bg set <portrait|landscape> <file>")
                }
                if (path.isEmpty()) throw IllegalArgumentException("missing file path")
                val source = File(path)
                if (!source.isFile) throw IllegalArgumentException("file not found: $path")
                val prefix = if (direction == "portrait") AppPaths.DEFAULT_BG_PORTRAIT_PREFIX
                else AppPaths.DEFAULT_BG_LANDSCAPE_PREFIX
                val name = SettingsStore.copyDefaultBackgroundFile(context, source, prefix)
                    ?: throw IllegalStateException("copy background failed")
                if (direction == "portrait") SpUtils.saveDefaultBackgroundPortraitPath(context, name)
                else SpUtils.saveDefaultBackgroundLandscapePath(context, name)
                refreshActiveBackground()
                backgroundState(context)
            }
            "unify" -> {
                val direction = parts.getOrNull(1)?.lowercase().orEmpty()
                if (direction != "portrait" && direction != "landscape") {
                    throw IllegalArgumentException("bg unify <portrait|landscape>")
                }
                val newName = BackgroundHelper.unifyDefaultBackground(
                    context,
                    usePortraitForBoth = direction == "portrait"
                ) ?: throw IllegalStateException("source background not set or copy failed")
                refreshActiveBackground()
                backgroundState(context).put("unifiedFrom", direction).put("newName", newName)
            }
            else -> throw IllegalArgumentException("unknown bg action: $action (use state|set|unify)")
        }
    }

    private fun backgroundState(context: Context): JSONObject {
        val portrait = BackgroundHelper.resolveDefaultBackgroundPath(context, landscape = false)
        val landscape = BackgroundHelper.resolveDefaultBackgroundPath(context, landscape = true)
        return JSONObject()
            .put("directory", AppPaths.defaultBackgroundDir().absolutePath)
            .put("portrait", portrait)
            .put("landscape", landscape)
            .put("portraitPref", SpUtils.getDefaultBackgroundPortraitPath(context))
            .put("landscapePref", SpUtils.getDefaultBackgroundLandscapePath(context))
            .put("legacyPref", SpUtils.getDefaultBackgroundPath(context))
    }

    private fun refreshActiveBackground() {
        when (val activity = ActivityTracker.current()) {
            is MainPagerActivity -> activity.refreshBackground()
            is PlaylistDetailActivity -> activity.applyBackground()
            is SelectMusicActivity -> activity.applyBackground()
        }
    }

    private fun dialogCommand(arg: String): Any {
        val name = arg.trim().lowercase()
        val activity = ActivityTracker.current() as? MainPagerActivity
            ?: throw IllegalStateException("MainPagerActivity not in foreground")
        // 默认背景/统一背景的入口已迁到“更多设置”页，这里直接跳到更多设置页。
        activity.setPage(MainPagerActivity.PAGE_MORE_SETTINGS, false)
        val page = activity.debugPageOrNull(MainPagerActivity.PAGE_MORE_SETTINGS) as? MoreSettingsPage
            ?: throw IllegalStateException("more settings page not available")
        if (page.pageView == null) throw IllegalStateException("more settings page not created")
        when (name) {
            "default-bg" -> page.showDefaultBackgroundDialog()
            "unify-bg" -> page.showUnifyDefaultBackgroundDialog()
            else -> throw IllegalArgumentException("unknown dialog: $name (use default-bg|unify-bg)")
        }
        return JSONObject().put("dialog", name)
    }

    private fun requireColor(value: String) {
        try {
            Color.parseColor(value)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("invalid color: $value")
        }
    }

    private fun parseInt(value: String, range: IntRange, key: String): Int {
        val parsed = value.toIntOrNull() ?: throw IllegalArgumentException("invalid $key: $value")
        if (parsed !in range) throw IllegalArgumentException("$key out of range $range: $parsed")
        return parsed
    }

    private fun parseBool(value: String): Boolean = when (value.trim().lowercase()) {
        "1", "true", "on", "yes" -> true
        "0", "false", "off", "no" -> false
        else -> throw IllegalArgumentException("invalid boolean: $value")
    }
}
