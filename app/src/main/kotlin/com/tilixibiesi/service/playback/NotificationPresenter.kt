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
     * 上一次写进通知的完整"身份"：标题 + 播放态。
     *
     * 与 [lastContentText]（副标题）合起来构成 [tick] 的重绘判据。早先只比对副标题，
     * 于是"标题变了但副标题恰好没变"的情况会被判成没变化而不重绘 —— 例如从外部
     * 恢复了一首歌、副标题仍是"已暂停"，标题却该从上一首换成新曲名。
     */
    private var lastTitle: String? = null
    private var lastPlayingState: Boolean? = null

    /**
     * 上一次写进通知的副标题。
     *
     * 用来做"歌词没变就不刷通知"的短路：进度回调每秒一次，如果不比对就每秒
     * `notify` 一次，通知栏会持续重绘并产生无谓的 binder 调用。
     */
    private var lastContentText: String? = null

    /**
     * 进入前台，并**用调用方传入的真实状态**渲染通知。
     *
     * `startForegroundService()` 之后系统只给 5 秒（Android 12+），而恢复播放要查
     * 本地列表、甚至要跑一次 B 站接口——**不能把 `startForeground` 挂在异步结果上**。
     * 所以这里必须同步进入前台，不能等异步恢复。
     *
     * ### 为什么标题必须由调用方传进来（这曾是一个真实 bug）
     * 旧签名是无参的，内部固定用 `R.string.no_playing`（"无播放"）当标题，理由是
     * "占位内容落后于真实曲名可以接受，查到了再 update 补上"。这个前提在**服务冷启动**
     * 时成立，但在**服务还活着的重入路径**上不成立：
     *
     * 应用内暂停 → 退出应用（服务因 `stopWithTask="false"` 存活）→ 重新进入，
     * `SongsPage` 会 `startForegroundService` 一个无 action 的 Intent，于是
     * [MusicPlayerService.onStartCommand] 第一行又调到这里，把通知标题改写成"无播放"。
     * 而随后的 `restorePlayState()` 因为 `restoreDone` 已经是 true 直接返回，
     * 播放器处于暂停态也没有 tick 循环——**再也没有任何代码把标题改回来**。
     * 结果就是系统通知栏显示"无播放"，应用内播放栏却正常显示曲名（它读的是服务静态字段）。
     *
     * 现在状态由调用方传入：重入时它就是服务里现成的会话状态，天然是对的；
     * 冷启动时 `musicName == null`，仍然落到"无播放"占位，语义不变。
     *
     * @param musicName 当前曲目展示名；null 表示确实没有曲目，用占位文案
     * @param isPlaying 当前是否在播放，决定播放/暂停按钮与副标题
     */
    fun enterForeground(musicName: String?, isPlaying: Boolean) {
        val name = musicName ?: fallbackTitle(R.string.no_playing)
        val notification = runCatching { build(name, isPlaying) }
            .onFailure { AppLog.d(TAG, "构建前台通知失败: ${it.message}") }
            .getOrNull()
            ?: buildFallback(name)
        startForeground(notification)
    }

    /**
     * 用完整信息刷新通知栏。
     */
    fun update(musicName: String, isPlaying: Boolean) {
        val notification = build(musicName, isPlaying)
        val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(notificationId, notification)
    }

    /**
     * 按进度逐秒校对通知内容。
     *
     * 只在**真的会改变通知外观**时才重发：进度回调每秒触发一次，而歌词一行通常
     * 持续数秒，无脑刷新会让通知栏每秒重绘。
     *
     * 判据是三者任一变化：标题、播放态、副标题。
     * 早先只比副标题，于是"标题/播放态变了但副标题恰好没变"会被误判成没变化：
     * 通知栏停在上一首的曲名，或暂停后按钮仍是"暂停"——这正是"系统通知栏与应用内
     * 不同步"的一类来源。三个字段的写入点统一在 [build] 里，不会漏更新。
     *
     * @param musicName 当前曲名；为 null 表示还没有曲目，直接返回。
     */
    fun tick(musicName: String?, isPlaying: Boolean, positionMs: Long) {
        if (musicName == null) return
        val next = contentText(isPlaying, positionMs)
        if (next == lastContentText &&
            musicName == lastTitle &&
            isPlaying == lastPlayingState
        ) {
            return
        }
        update(musicName, isPlaying)
    }

    /**
     * 清掉内容缓存。
     *
     * 换歌 / 重新加载歌词时必须调用：新歌词的第一行可能和上一首的最后一行文本
     * 恰好相同，不清缓存的话 [tick] 会误判"没变化"而一直不刷新。
     */
    fun reset() {
        lastContentText = null
        lastTitle = null
        lastPlayingState = null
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
        //
        // 三个"已渲染"快照都只在这里写入 —— build() 是唯一真正组装通知的地方，
        // enterForeground() 与 update() 都经由它，因此不会出现"某条路径没更新快照"。
        val content = contentText(isPlaying, positionMs())
        lastContentText = content
        lastTitle = musicName
        lastPlayingState = isPlaying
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
