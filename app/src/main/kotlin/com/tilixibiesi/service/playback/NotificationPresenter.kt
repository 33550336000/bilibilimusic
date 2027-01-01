package com.tilixibiesi.service.playback

import com.tilixibiesi.R
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.MediaNotificationBuilder
import com.tilixibiesi.util.NotificationHelper
import com.tilixibiesi.util.PlatformCompat

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession

/**
 * 通知栏与前台服务职责，由 [MusicPlayerService] 注入状态读取函数（不持有服务引用）。
 *
 * 通知本体（按钮顺序、PendingIntent、MediaStyle）由 [MediaNotificationBuilder] 统一组装，
 * 与视频通知共用约定；按钮点击是对 [MusicPlayerService] 的 `startService(Intent(action=...))` 命令，
 * ACTION_* 常量必须与命令总线一致。本类只负责副标题、渲染快照与发通知/进前台。
 *
 * @param channelId 由服务创建并传入
 * @param notificationId 服务所有通知调用必须用同一个 id
 * @param sessionToken 会话尚未初始化时可为 null
 * @param contentText 服务侧按歌词与进度取一行副标题
 * @param positionMs 播放器未 prepare 时返回 0
 * @param fallbackTitle 兜底标题，等价于 LanguageUtils.getString(service, resId)
 */
class NotificationPresenter(
    private val service: Service,
    private val channelId: String,
    private val notificationId: Int,
    private val sessionToken: () -> MediaSession.Token?,
    private val contentText: (isPlaying: Boolean, positionMs: Long) -> String,
    private val positionMs: () -> Long,
    private val fallbackTitle: (resId: Int) -> String
) {

    private companion object {
        const val TAG = "NotificationPresenter"
    }

    /** 渲染身份：标题 + 播放态 + 副标题，三者整体比较才决定是否重绘。 */
    private data class Rendered(
        val title: String,
        val playing: Boolean,
        val content: String
    )

    /** 上次写入通知的渲染结果；null 表示未渲染过（[reset] 后同样为 null），[build] 是唯一写入点。 */
    private var rendered: Rendered? = null

    /**
     * 同步进入前台并按调用方传入的真实状态渲染。
     *
     * `startForegroundService()` 后系统只给 5 秒，不能等异步恢复；
     * 重入时标题/播放态必须取自服务现成会话，不能用占位文案覆盖通知栏里的真实曲名。
     * 构建失败时退到 [buildFallback]，确保 `startForeground` 一定被调用。
     */
    fun enterForeground(musicName: String?, isPlaying: Boolean) {
        val name = musicName ?: fallbackTitle(R.string.no_playing)
        val notification = runCatching { build(name, isPlaying) }
            .onFailure { AppLog.d(TAG, "构建前台通知失败: ${it.message}") }
            .getOrNull()
            ?: buildFallback(name)
        startForeground(notification)
    }

    /** 用完整信息刷新通知栏。 */
    fun update(musicName: String, isPlaying: Boolean) {
        notify(build(musicName, isPlaying))
    }

    /**
     * 按进度校对通知；仅在 [Rendered] 三者任一变化时重发，避免每秒重绘。
     *
     * 判据与快照写入必须同源：只算一次 `next` 再与快照比，命中则直接返回，
     * 真变化时把同一个 `next` 交给 [build]。
     */
    fun tick(musicName: String?, isPlaying: Boolean, positionMs: Long) {
        if (musicName == null) return
        val next = contentText(isPlaying, positionMs)
        if (Rendered(musicName, isPlaying, next) == rendered) return
        notify(build(musicName, isPlaying, next))
    }

    private fun notify(notification: Notification) {
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notificationId, notification)
    }

    /**
     * 清空渲染快照；换歌 / 重新加载歌词时必须调用，
     * 否则新歌词首行与上一首末行相同时 [tick] 会误判无变化。
     */
    fun reset() {
        rendered = null
    }

    /**
     * 组装通知：算副标题、写回 [rendered] 快照，并把音乐专属 Intent / 资源交给
     * [MediaNotificationBuilder]（与视频通知共用 action 顺序与 requestCode 约定）。
     */
    private fun build(
        musicName: String,
        isPlaying: Boolean,
        content: String = contentText(isPlaying, positionMs())
    ): Notification {
        val contentIntent = Intent(service, MainPagerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainPagerActivity.EXTRA_TARGET_PAGE, MainPagerActivity.PAGE_SONGS)
        }


        rendered = Rendered(musicName, isPlaying, content)

        val playAction = if (isPlaying) MusicPlayerService.ACTION_PAUSE else MusicPlayerService.ACTION_PLAY
        val playPauseIcon = if (isPlaying) R.drawable.ic_media_pause else R.drawable.ic_media_play
        val playPauseLabel = if (isPlaying) R.string.btn_pause else R.string.btn_play
        return MediaNotificationBuilder.buildMediaNotification(
            context = service,
            channelId = channelId,
            title = musicName,
            contentText = content,
            contentIntent = contentIntent,
            targetServiceClass = MusicPlayerService::class.java,
            toggleAction = playAction,
            toggleIconRes = playPauseIcon,
            toggleLabelRes = playPauseLabel,
            prevAction = MusicPlayerService.ACTION_PREV,
            prevIconRes = R.drawable.ic_media_previous,
            prevLabelRes = R.string.previous,
            nextAction = MusicPlayerService.ACTION_NEXT,
            nextIconRes = R.drawable.ic_media_next,
            nextLabelRes = R.string.next,
            sessionToken = sessionToken()
        )
    }

    /** 构建失败时的保底通知：只放必填字段，保证 `startForeground` 不被系统超时杀死。 */
    private fun buildFallback(name: String): Notification =
        PlatformCompat.newNotificationBuilder(service, channelId)
            .setContentTitle(name)
            .setSmallIcon(R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

    /** 包住 startForeground 异常，避免命令总线因前台服务类型受限或通知异常而崩进程。 */
    private fun startForeground(notification: Notification) {
        runCatching {
            NotificationHelper.startForegroundWithMediaPlayback(service, notificationId, notification)
        }.onFailure { AppLog.d(TAG, "进入前台失败: ${it.message}") }
    }
}
