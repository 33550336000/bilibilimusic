package com.tilixibiesi.util

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build

/**
 * API 21 到最新系统的通知 / 前台服务兼容层，集中所有版本分支，调用方只写一套代码。
 * 约定：统一用 `Build.VERSION.SDK_INT` if 判断以便 lint 识别；新系统类型（`NotificationChannel`、
 * `Icon`）收在独立私有 object 中避免旧系统加载时解析；平台常量在本文件按同值写字面量，
 * 调用点不直接引用高版本常量（避 lint InlinedApi）。
 */
object PlatformCompat {

    /** 与 `NotificationManager.IMPORTANCE_HIGH` 同值；渠道仅在 API 26+ 创建，避免引用平台常量触发 lint InlinedApi。 */
    const val IMPORTANCE_HIGH = 4

    /** 与 `NotificationManager.IMPORTANCE_DEFAULT` 同值。 */
    const val IMPORTANCE_DEFAULT = 3

    /** 与 `NotificationManager.IMPORTANCE_LOW` 同值。 */
    const val IMPORTANCE_LOW = 2

    /** 与 `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC`（API 29）同值。 */
    const val FOREGROUND_TYPE_DATA_SYNC = 1

    /** 与 `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK`（API 29）同值。 */
    const val FOREGROUND_TYPE_MEDIA_PLAYBACK = 2

    /** 与 `Service.STOP_FOREGROUND_REMOVE`（API 24）同值；API 21-23 以 `stopForeground(true)` 等价替代。 */
    private const val STOP_FOREGROUND_REMOVE = 1

    /** 创建通知构建器：API 26+ 绑定渠道走两参构造，API 21-25 退回一参构造。 */
    @Suppress("DEPRECATION")
    fun newNotificationBuilder(context: Context, channelId: String): Notification.Builder {
        if (Build.VERSION.SDK_INT >= 26) {
            return Notification.Builder(context, channelId)
        }
        return Notification.Builder(context)
    }

    /**
     * 创建通知渠道；API 26 以下跳过。
     * @param importance 见 [IMPORTANCE_HIGH] / [IMPORTANCE_DEFAULT] / [IMPORTANCE_LOW]
     * @param publicOnLockscreen 锁屏显示完整内容（仅媒体通知）
     * @param silent 关闭震动、呼吸灯与提示音
     * @param showBadge 为 null 时不调用 `setShowBadge`
     */
    fun createChannel(
        context: Context,
        channelId: String,
        name: String,
        description: String?,
        importance: Int,
        publicOnLockscreen: Boolean = false,
        silent: Boolean = true,
        showBadge: Boolean? = null
    ) {
        if (Build.VERSION.SDK_INT >= 26) {
            Api26Channel.create(
                context, channelId, name, description, importance,
                publicOnLockscreen, silent, showBadge
            )
        }
    }

    /** 启动前台服务：API 29+ 用三参重载声明服务类型，API 21-28 用两参重载。 */
    fun startForeground(service: Service, id: Int, notification: Notification, type: Int) {
        if (Build.VERSION.SDK_INT >= 29) {
            service.startForeground(id, notification, type)
        } else {
            service.startForeground(id, notification)
        }
    }

    /** 退出前台并移除通知：API 24+ 用 `stopForeground(STOP_FOREGROUND_REMOVE)`，更低版本用 `stopForeground(true)`。 */
    @SuppressLint("WrongConstant")
    fun stopForegroundRemove(service: Service) {
        if (Build.VERSION.SDK_INT >= 24) {
            service.stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            service.stopForeground(true)
        }
    }

    /** 启动前台服务：API 26+ 用 `startForegroundService`（服务需 5 秒内调 `startForeground`），API 21-25 用 `startService`。 */
    fun startForegroundService(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    /** 给通知构建器加带图标的动作：API 23+ 用 `Icon`，更低版本用资源 id 重载；两种方式 action 顺序一致。 */
    @Suppress("DEPRECATION")
    fun addAction(
        context: Context,
        builder: Notification.Builder,
        iconRes: Int,
        title: String,
        pendingIntent: PendingIntent
    ) {
        if (Build.VERSION.SDK_INT >= 23) {
            Api23Action.addAction(context, builder, iconRes, title, pendingIntent)
        } else {
            builder.addAction(iconRes, title, pendingIntent)
        }
    }

    /** `PendingIntent` 不可变标志：API 23+ 用 `FLAG_IMMUTABLE`（API 31+ 必须显式声明可变性），低版本返回 0。 */
    fun immutableFlags(): Int {
        if (Build.VERSION.SDK_INT >= 23) {
            return PendingIntent.FLAG_IMMUTABLE
        }
        return 0
    }

    /** API 26 通知渠道类型隔离在此，旧系统加载 [PlatformCompat] 时不会解析。 */
    @SuppressLint("NewApi")
    private object Api26Channel {
        fun create(
            context: Context,
            channelId: String,
            name: String,
            description: String?,
            importance: Int,
            publicOnLockscreen: Boolean,
            silent: Boolean,
            showBadge: Boolean?
        ) {
            val manager =
                context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(channelId, name, importance).apply {
                if (description != null) this.description = description
                if (publicOnLockscreen) {
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                if (showBadge != null) {
                    setShowBadge(showBadge)
                }
                if (silent) {
                    enableVibration(false)
                    enableLights(false)
                    setSound(null, null)
                }
            }
            manager.createNotificationChannel(channel)
        }
    }

    /** API 23 通知动作 `Icon` 隔离在此，旧系统不会解析该类型。 */
    @SuppressLint("NewApi")
    private object Api23Action {
        fun addAction(
            context: Context,
            builder: Notification.Builder,
            iconRes: Int,
            title: String,
            pendingIntent: PendingIntent
        ) {
            builder.addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(context, iconRes),
                    title,
                    pendingIntent
                ).build()
            )
        }
    }
}
