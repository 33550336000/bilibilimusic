package com.tilixibiesi.util

import com.tilixibiesi.data.LanguageUtils

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context

/**
 * 音乐 / 视频 / 下载等通知与前台服务的公共入口。
 *
 * 具体的 API 版本兼容（通知渠道、两参 Builder、三参 startForeground、API 23 的
 * Icon 动作等）全部收在 [PlatformCompat] 里，本对象只保留业务语义：
 * 「媒体渠道是高优先级、锁屏公开、静音」「媒体前台服务类型是 mediaPlayback」。
 */
object NotificationHelper {

    /** 创建媒体播放通知渠道（同一 id 重复创建是幂等的；API 26 以下为空操作）。 */
    fun createMediaChannel(context: Context, channelId: String, nameRes: Int, descRes: Int) {
        PlatformCompat.createChannel(
            context = context,
            channelId = channelId,
            name = LanguageUtils.getString(context, nameRes),
            description = LanguageUtils.getString(context, descRes),
            importance = PlatformCompat.IMPORTANCE_HIGH,
            publicOnLockscreen = true,
            silent = true,
            showBadge = true
        )
    }

    /** 以 mediaPlayback 类型启动前台服务（API 29 以下退化为两参重载）。 */
    fun startForegroundWithMediaPlayback(service: Service, id: Int, notification: Notification) {
        PlatformCompat.startForeground(
            service = service,
            id = id,
            notification = notification,
            type = PlatformCompat.FOREGROUND_TYPE_MEDIA_PLAYBACK
        )
    }

    /** 给 Notification.Builder 添加一个带图标的动作（API 21-22 退化为 iconRes 重载）。 */
    fun addAction(
        context: Context,
        builder: Notification.Builder,
        icon: Int,
        title: String,
        pendingIntent: PendingIntent
    ) {
        PlatformCompat.addAction(context, builder, icon, title, pendingIntent)
    }
}
