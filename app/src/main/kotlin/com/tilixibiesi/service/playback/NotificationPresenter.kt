package com.tilixibiesi.service.playback

import com.tilixibiesi.R
import com.tilixibiesi.service.MusicPlayerService
import com.tilixibiesi.ui.MainPagerActivity
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.NotificationHelper

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession

/**
 * 通知栏与前台服务职责。
 *
 * 为什么要把这段逻辑从 [MusicPlayerService] 里抽出来：通知构建是个"大而独立"的纯
 * 组装过程——它只读状态（当前是否在播、当前进度）然后拼出一个 Notification，并不
 * 参与播放状态机。留在服务里会让服务类同时承担"播放控制"和"通知 UI"两件事，
 * 每次调整通知样式都要动一个几万字节的核心类。
 *
 * 本类刻意通过构造参数接收所有外部状态，而不是持有服务引用去反查：
 * - [sessionToken] / [positionMs] 都是取值函数，拿不到就退化为"无会话 / 0 毫秒"，
 *   避免在通知构建期间因为播放器还没 prepare 而抛 IllegalStateException；
 * - [contentText] 由服务侧传入，因为"按歌词切行"需要服务里的歌词对象；
 * - [fallbackTitle] 由服务侧传入，因为文案要走 `LanguageUtils.getString()`，
 *   而 LanguageUtils 需要 Context，本类只拿到 Service，不必为此再依赖语言工具类。
 *
 * 唯一的静态依赖是 [MusicPlayerService] 的 companion 常量（`ACTION_*`）：
 * 通知上的按钮点击本质是给该服务发一个 `startService(Intent(action=...))` 命令，
 * 常量必须与服务的命令总线保持一致。
 *
 * @param service 宿主服务，用于 `Notification.Builder`、PendingIntent 与
 *   `startForeground`；同时充当 Context。
 * @param channelId 媒体通知渠道，由服务创建并传入（本类不建渠道，避免重复创建）。
 * @param notificationId 前台通知 id，服务里所有通知调用必须用同一个 id，
 *   否则会残留多条通知。
 * @param sessionToken 媒体会话 token，用于锁屏/蓝牙的媒体控制样式；可能为 null
 *   （会话尚未初始化），此时只是不挂 MediaStyle 的会话。
 * @param contentText 通知副标题文本：服务侧按当前歌词和进度取一行，取不到就
 *   返回"正在播放/已暂停"。
 * @param positionMs 当前播放进度；播放器未 prepare 时服务侧返回 0。
 * @param fallbackTitle 兜底标题：等价于 `LanguageUtils.getString(service, resId)`，
 *   以函数形式传入是为了让本类不直接依赖 LanguageUtils。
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

    /**
     * 上一次写进通知的副标题。
     *
     * 用来做"歌词没变就不刷通知"的短路：进度回调每秒一次，如果不比对就每秒
     * `notify` 一次，通知栏会持续重绘并产生无谓的 binder 调用。
     */
    private var lastContentText: String? = null

    /**
     * 最近一次的播放状态。
     *
     * [enterForeground] 时服务可能还没走完恢复流程，拿不到"是否在播"，又不能让
     * 进入前台依赖任何异步结果（系统只给 5 秒），所以这里缓存一份最近状态用于构建
     * 占位通知。由 [update] 维护。
     */
    private var lastPlaying: Boolean = false

    /**
     * 立即进入前台。
     *
     * `startForegroundService()` 之后系统只给 5 秒（Android 12+），而恢复播放要查
     * 本地列表、甚至要跑一次 B 站接口——**不能把 `startForeground` 挂在异步结果上**。
     * 所以这里只要被调用就一定真的进入前台，通知内容落后于真实曲名可以接受，
     * 查到了再 [update] 补上。
     */
    fun enterForeground() {
        val name = fallbackTitle(R.string.no_playing)
        val notification = runCatching { build(name, lastPlaying) }
            .onFailure { AppLog.d(TAG, "构建前台通知失败: ${it.message}") }
            .getOrNull()
            ?: buildFallback(name)
        startForeground(notification)
    }

    /**
     * 用完整信息刷新通知栏。
     *
     * 同时把 [isPlaying] 记进 [lastPlaying]：之后若因任何原因再走一次
     * [enterForeground]，占位通知里的播放/暂停按钮状态不会突然跳回"未播放"。
     */
    fun update(musicName: String, isPlaying: Boolean) {
        lastPlaying = isPlaying
        val notification = build(musicName, isPlaying)
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notificationId, notification)
    }

    /**
     * 按进度逐秒校对歌词。
     *
     * 只在"副标题真的要变"时才重发通知：进度回调每秒触发一次，而歌词一行通常
     * 持续数秒，无脑刷新会让通知栏每秒重绘。
     *
     * @param musicName 当前曲名；为 null 表示还没有曲目，直接返回。
     */
    fun tick(musicName: String?, isPlaying: Boolean, positionMs: Long) {
        if (musicName == null) return
        val next = contentText(isPlaying, positionMs)
        if (next == lastContentText) return
        update(musicName, isPlaying)
    }

    /**
     * 清掉副标题缓存。
     *
     * 换歌 / 重新加载歌词时必须调用：新歌词的第一行可能和上一首的最后一行文本
     * 恰好相同，不清缓存的话 [tick] 会误判"没变化"而一直不刷新。
     */
    fun reset() {
        lastContentText = null
    }

    /**
     * 组装通知。
     *
     * 这里的构建顺序与参数刻意保持与原 `buildNotification` 逐行一致：MediaStyle 的
     * 紧凑视图靠 action 的**下标**（0,1,2）定位，顺序一变通知栏按钮就错位。
     */
    private fun build(musicName: String, isPlaying: Boolean): Notification {
        val contentIntent = Intent(service, MainPagerActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainPagerActivity.EXTRA_TARGET_PAGE, MainPagerActivity.PAGE_SONGS)
        }
        val baseFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pendingContentIntent = PendingIntent.getActivity(service, 0, contentIntent, baseFlags)
        val playIntent = Intent(service, MusicPlayerService::class.java).apply {
            action = if (isPlaying) MusicPlayerService.ACTION_PAUSE else MusicPlayerService.ACTION_PLAY
        }
        val piPlay = PendingIntent.getService(service, 1, playIntent, baseFlags)
        val prevIntent = Intent(service, MusicPlayerService::class.java).apply {
            action = MusicPlayerService.ACTION_PREV
        }
        val piPrev = PendingIntent.getService(service, 2, prevIntent, baseFlags)
        val nextIntent = Intent(service, MusicPlayerService::class.java).apply {
            action = MusicPlayerService.ACTION_NEXT
        }
        val piNext = PendingIntent.getService(service, 3, nextIntent, baseFlags)
        val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        sessionToken()?.let { token -> style.setMediaSession(token) }

        val builder: Notification.Builder = Notification.Builder(service, channelId)
        // 副标题只算一次并存档：setContentText 与 lastContentText 必须是同一个值，
        // 否则 tick() 的比对会永远不相等，退化成每秒重发通知。
        val content = contentText(isPlaying, positionMs())
        lastContentText = content
        builder
            .setContentTitle(musicName)
            .setContentText(content)
            .setSmallIcon(R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentIntent(pendingContentIntent)
            .setStyle(style)

        NotificationHelper.addAction(
            service, builder, R.drawable.ic_media_previous,
            fallbackTitle(R.string.previous), piPrev
        )
        val playPauseIcon = if (isPlaying) R.drawable.ic_media_pause else R.drawable.ic_media_play
        val playPauseTitle = fallbackTitle(if (isPlaying) R.string.btn_pause else R.string.btn_play)
        NotificationHelper.addAction(service, builder, playPauseIcon, playPauseTitle, piPlay)
        NotificationHelper.addAction(
            service, builder, R.drawable.ic_media_next,
            fallbackTitle(R.string.next), piNext
        )
        return builder.build()
    }

    /**
     * 通知构建失败时的保底通知。
     *
     * 兜底存在的唯一理由：`startForeground` 必须被调用，否则服务会被系统判为
     * "未在 5 秒内进入前台"直接杀掉。所以这里只放最少的必填字段。
     */
    private fun buildFallback(name: String): Notification =
        Notification.Builder(service, channelId)
            .setContentTitle(name)
            .setSmallIcon(R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

    /**
     * 真正调用 `startForeground`。
     *
     * 全部用 runCatching 包住：前台服务类型不被允许、通知对象异常等情况会让
     * startForeground 抛异常，而调用方（服务的命令总线）不应该因此崩掉进程。
     */
    private fun startForeground(notification: Notification) {
        runCatching {
            NotificationHelper.startForegroundWithMediaPlayback(service, notificationId, notification)
        }.onFailure { AppLog.d(TAG, "进入前台失败: ${it.message}") }
    }
}
