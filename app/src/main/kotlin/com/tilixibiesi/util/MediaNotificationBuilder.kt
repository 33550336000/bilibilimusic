package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession

/**
 * 媒体播放类通知（音乐 / 视频）的共享组装器。
 *
 * 为什么抽出来：音乐通知（[com.tilixibiesi.service.playback.NotificationPresenter]）与
 * 视频通知（[com.tilixibiesi.service.VideoPlaybackService]）的按钮语义完全一致——
 * 三个 action 依次是「上一首/上一集 → 播放/暂停 → 下一首/下一集」，MediaStyle 的
 * 紧凑视图又靠 action 的**下标**（0,1,2）定位，谁先加、谁后加直接决定通知栏按钮
 * 是否错位。以前两处各拼一遍，改一处漏一处就会让两种通知的按钮顺序不一致。
 *
 * 本函数只负责「组装」，不读任何播放状态，也不写调用方的快照缓存：
 * - 标题、副标题、按钮图标/文案资源、action、目标服务、内容点击 Intent 全部由调用方
 *   算好传入，通知内容始终与调用方当前状态一致；
 * - [sessionToken] 允许为 null（音乐侧媒体会话可能尚未初始化），此时只是不把
 *   MediaStyle 绑定到会话，基础通知照常展示。
 *
 * 固定约定（与历史实现保持一致，改动前先核对）：
 * - PendingIntent flags 一律 `FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE`（API 23 以下
 *   `FLAG_IMMUTABLE` 不存在，经 [PlatformCompat.immutableFlags] 退化为 0，见该函数说明）；
 * - requestCode：content=0、toggle=1、prev=2、next=3；
 * - 所有按钮都走 `PendingIntent.getService` 指向 [targetServiceClass]；
 * - action 添加顺序固定为 prev → toggle → next。
 *
 * @param context 用于构建通知、PendingIntent 与解析文案的 Context（服务或 Activity 均可）。
 * @param channelId 已创建好的通知渠道 id；本函数不建渠道。
 * @param title 通知标题（曲名 / 视频名）。
 * @param contentText 通知副标题（歌词行 / 视频副标题），调用方已按当前进度算好。
 * @param contentIntent 点击通知内容时拉起的 Activity Intent，由调用方设置页面与 flags。
 * @param targetServiceClass 三个控制按钮要发往的服务类（音乐/视频播放服务）。
 * @param toggleAction 播放/暂停按钮的 action。
 * @param toggleIconRes 播放/暂停按钮图标（按播放态由调用方二选一）。
 * @param toggleLabelRes 播放/暂停按钮文案资源（按播放态由调用方二选一）。
 * @param prevAction 上一首/上一集按钮的 action。
 * @param prevIconRes 上一首/上一集图标。
 * @param prevLabelRes 上一首/上一集文案资源。
 * @param nextAction 下一首/下一集按钮的 action。
 * @param nextIconRes 下一首/下一集图标。
 * @param nextLabelRes 下一首/下一集文案资源。
 * @param sessionToken 媒体会话 token；非空时绑定到 MediaStyle。
 */
object MediaNotificationBuilder {

    private const val REQUEST_CONTENT = 0
    private const val REQUEST_TOGGLE = 1
    private const val REQUEST_PREV = 2
    private const val REQUEST_NEXT = 3

    fun buildMediaNotification(
        context: Context,
        channelId: String,
        title: String,
        contentText: String,
        contentIntent: Intent,
        targetServiceClass: Class<out Service>,
        toggleAction: String,
        toggleIconRes: Int,
        toggleLabelRes: Int,
        prevAction: String,
        prevIconRes: Int,
        prevLabelRes: Int,
        nextAction: String,
        nextIconRes: Int,
        nextLabelRes: Int,
        sessionToken: MediaSession.Token? = null
    ): Notification {
        val baseFlags = PendingIntent.FLAG_UPDATE_CURRENT or PlatformCompat.immutableFlags()
        val pendingContentIntent =
            PendingIntent.getActivity(context, REQUEST_CONTENT, contentIntent, baseFlags)
        val piToggle = servicePendingIntent(
            context, REQUEST_TOGGLE, targetServiceClass, toggleAction, baseFlags
        )
        val piPrev = servicePendingIntent(
            context, REQUEST_PREV, targetServiceClass, prevAction, baseFlags
        )
        val piNext = servicePendingIntent(
            context, REQUEST_NEXT, targetServiceClass, nextAction, baseFlags
        )
        val style = Notification.MediaStyle().setShowActionsInCompactView(0, 1, 2)
        sessionToken?.let { token -> style.setMediaSession(token) }

        val builder: Notification.Builder = PlatformCompat.newNotificationBuilder(context, channelId)
            .setContentTitle(title)
            .setContentText(contentText)
            .setSmallIcon(R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setContentIntent(pendingContentIntent)
            .setStyle(style)

        // 顺序即 MediaStyle 紧凑视图的下标：0=prev、1=toggle、2=next，不可调换。
        NotificationHelper.addAction(
            context, builder, prevIconRes, LanguageUtils.getString(context, prevLabelRes), piPrev
        )
        NotificationHelper.addAction(
            context, builder, toggleIconRes, LanguageUtils.getString(context, toggleLabelRes), piToggle
        )
        NotificationHelper.addAction(
            context, builder, nextIconRes, LanguageUtils.getString(context, nextLabelRes), piNext
        )
        return builder.build()
    }

    private fun servicePendingIntent(
        context: Context,
        requestCode: Int,
        targetServiceClass: Class<out Service>,
        action: String,
        flags: Int
    ): PendingIntent = PendingIntent.getService(
        context,
        requestCode,
        Intent(context, targetServiceClass).apply { this.action = action },
        flags
    )
}
