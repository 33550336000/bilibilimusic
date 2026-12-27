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
 * Android 5.0（API 21）到最新系统之间的通知 / 前台服务兼容层。
 *
 * 项目 minSdk 降到 21 后，下面这些接口在旧系统上并不存在，直接调用会在 API 21 上抛
 * `NoSuchMethodError` / `NoClassDefFoundError`：
 * - 通知渠道 `NotificationChannel` / `createNotificationChannel`（API 26）
 * - `Notification.Builder(Context, String)` 两参构造（API 26）
 * - `Context.startForegroundService`（API 26）
 * - `Service.startForeground(int, Notification, int)` 三参重载（API 29）
 * - `Service.stopForeground(int)`（API 24）
 * - `Notification.Action.Builder(Icon, ...)` / `Icon.createWithResource`（API 23）
 * - `PendingIntent.FLAG_IMMUTABLE`（API 23，常量内联但在旧系统上无意义）
 *
 * 这里集中所有版本分支，调用点只写一套代码，避免各文件各自判断时漏掉某个入口。
 *
 * 约定：
 * - 所有分支统一用标准的 `Build.VERSION.SDK_INT` if 判断，便于 lint 做版本识别；
 * - 新系统 API 的类型（`NotificationChannel`、`Icon` 等）收在独立的 `private object`
 *   里，旧系统只加载本对象时不会解析这些类；
 * - 平台常量（如 `IMPORTANCE_*`、`FOREGROUND_SERVICE_TYPE_*`）只在本文件里按同值
 *   写字面值，调用点不再出现 API 24/29 的常量引用，避免 lint InlinedApi 与旧系统
 *   上内联常量的语义混淆。
 */
object PlatformCompat {

    /**
     * 通知渠道重要性：与 `NotificationManager.IMPORTANCE_HIGH`（API 24 起）同值。
     * 平台常量虽会被编译器内联、在旧系统上也能用，但直接引用会触发 lint InlinedApi，
     * 且渠道只在 API 26+ 创建，这里用本地常量传参最干净。
     */
    const val IMPORTANCE_HIGH = 4

    /** 与 `NotificationManager.IMPORTANCE_DEFAULT` 同值。 */
    const val IMPORTANCE_DEFAULT = 3

    /** 与 `NotificationManager.IMPORTANCE_LOW` 同值。 */
    const val IMPORTANCE_LOW = 2

    /** 与 `ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC`（API 29）同值。 */
    const val FOREGROUND_TYPE_DATA_SYNC = 1

    /** 与 `ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK`（API 29）同值。 */
    const val FOREGROUND_TYPE_MEDIA_PLAYBACK = 2

    /**
     * 与 `Service.STOP_FOREGROUND_REMOVE`（API 24）同值；旧版本用 `stopForeground(true)` 等价替代。
     * 写成字面量是为了让 API 21 的类不引用 API 24 常量，调用处按 SDK_INT 守卫。
     */
    private const val STOP_FOREGROUND_REMOVE = 1

    /**
     * 创建通知构建器。
     *
     * API 26+ 的通知必须绑定通知渠道，走两参构造；API 21-25 没有渠道概念，
     * 退回已废弃的一参构造，通知自动落到默认优先级（与降级前旧系统行为一致）。
     */
    @Suppress("DEPRECATION")
    fun newNotificationBuilder(context: Context, channelId: String): Notification.Builder {
        if (Build.VERSION.SDK_INT >= 26) {
            return Notification.Builder(context, channelId)
        }
        return Notification.Builder(context)
    }

    /**
     * 创建通知渠道；API 26 以下没有渠道，直接跳过（旧系统通知不经渠道）。
     *
     * @param importance 取值见本对象 [IMPORTANCE_HIGH] / [IMPORTANCE_DEFAULT] / [IMPORTANCE_LOW]
     * @param publicOnLockscreen 是否允许锁屏显示完整内容（仅媒体通知需要）
     * @param silent 是否静音：关闭震动、呼吸灯与提示音（媒体 / 下载渠道需要；用户自建通知不静音）
     * @param showBadge 是否显示角标；null 表示不调用 `setShowBadge`（保持调用方原有默认行为）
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

    /**
     * 启动前台服务。
     *
     * API 29+ 用三参重载声明前台服务类型；API 21-28 用两参重载（类型参数在旧系统不存在，
     * 且 Android 10 之前也没有「必须声明前台服务类型」的要求）。
     */
    fun startForeground(service: Service, id: Int, notification: Notification, type: Int) {
        if (Build.VERSION.SDK_INT >= 29) {
            service.startForeground(id, notification, type)
        } else {
            service.startForeground(id, notification)
        }
    }

    /**
     * 退出前台并移除通知。
     *
     * API 24+ 用 `stopForeground(STOP_FOREGROUND_REMOVE)`；更低版本只有 boolean 重载，
     * `true` 的语义就是「移除通知」，与 `STOP_FOREGROUND_REMOVE` 等价。
     */
    @SuppressLint("WrongConstant")
    fun stopForegroundRemove(service: Service) {
        if (Build.VERSION.SDK_INT >= 24) {
            service.stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            service.stopForeground(true)
        }
    }

    /**
     * 启动前台服务。
     *
     * API 26+ 必须走 `startForegroundService`（后台启动前台服务会被系统拒绝，且服务需在
     * 5 秒内调用 `startForeground`）；API 21-25 没有该接口，退回 `startService`。
     */
    fun startForegroundService(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    /**
     * 给通知构建器加一个带图标的动作。
     *
     * API 23+ 用 `Notification.Action.Builder(Icon, ...)`；API 21-22 还没有 `Icon` 体系，
     * 只能走已废弃的 `addAction(int icon, CharSequence title, PendingIntent intent)`。
     * 两种方式在通知里的 action 顺序保持一致（MediaStyle 紧凑视图靠下标定位）。
     */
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

    /**
     * `PendingIntent` 的不可变标志：API 23 起有 `PendingIntent.FLAG_IMMUTABLE`，低版本传 0。
     *
     * API 31+ 创建 PendingIntent 时必须显式声明可变性，所以高版本这个标志不能省；
     * 用 `SDK_INT` 判断包住平台常量，既满足旧系统又没有 lint InlinedApi 风险。
     */
    fun immutableFlags(): Int {
        if (Build.VERSION.SDK_INT >= 23) {
            return PendingIntent.FLAG_IMMUTABLE
        }
        return 0
    }

    /** 通知渠道相关的 API 26 类型隔离在这里，旧系统加载 [PlatformCompat] 时不会解析。 */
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
            // 本对象只会被外层在 API 26+ 分支调用；@SuppressLint("NewApi") 标明其内部全部是 API 26 接口。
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

    /** 通知动作 `Icon`（API 23）隔离在这里，旧系统不会解析该类型。 */
    @SuppressLint("NewApi")
    private object Api23Action {
        fun addAction(
            context: Context,
            builder: Notification.Builder,
            iconRes: Int,
            title: String,
            pendingIntent: PendingIntent
        ) {
            // 本对象只会被外层在 API 23+ 分支调用；@SuppressLint("NewApi") 标明其内部全部是 API 23 接口。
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
