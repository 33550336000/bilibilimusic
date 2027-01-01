package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.media.session.MediaSession

/** 媒体播放类通知（音乐 / 视频）的共享组装器，供
 * [com.tilixibiesi.service.playback.NotificationPresenter] 与
 * [com.tilixibiesi.service.VideoPlaybackService] 共用。
 *
 * MediaStyle 紧凑视图按 action 下标定位按钮，添加顺序固定 prev → toggle → next；
 * 标题/图标/文案/Intents 全由调用方传入，本函数不读播放状态、不写快照缓存。
 * [sessionToken] 可为 null，此时不绑定媒体会话，基础通知照常展示。
 *
 * 固定约定：PendingIntent flags 为 `FLAG_UPDATE_CURRENT or FLAG_IMMUTABLE`
 * （经 [PlatformCompat.immutableFlags] 兼容 API 23 以下）；
 * requestCode：content=0、toggle=1、prev=2、next=3；所有按钮走 getService 指向 [targetServiceClass]。
 * @param context 用于构建通知、PendingIntent 与解析文案的 Context（服务或 Activity 均可）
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
