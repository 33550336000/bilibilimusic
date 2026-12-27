package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context

/**
 * 下载通知栏：所有下载共用一个低优先级渠道，进度条通知由 [DownloadService] 以
 * 前台服务形式发出，完成通知随后可自动清除。
 *
 * 注意：通知 ID 由「下载任务 key」派生而不是固定值，所以同一首歌缓存与更新包
 * 下载不会互相覆盖；同一任务的进度通知与完成通知使用不同 ID，避免完成通知
 * 把 `ongoing` 的进度通知顶掉后留下一条永久通知。
 */
object DownloadNotifier {

    const val CHANNEL_ID = "download_channel"

    /** 下载服务的常驻前台通知 ID。 */
    const val SERVICE_NOTIFICATION_ID = 2000

    private const val NOTIFY_ID_BASE = 2100
    private const val NOTIFY_ID_COMPLETE_BASE = 3100
    private const val ID_SPAN = 900

    /** 进度通知 ID，取模范围与常驻通知 ID 错开。 */
    fun notifyId(key: String): Int =
        NOTIFY_ID_BASE + Math.abs(key.hashCode() % ID_SPAN)

    fun completeId(key: String): Int =
        NOTIFY_ID_COMPLETE_BASE + Math.abs(key.hashCode() % ID_SPAN)

    fun ensureChannel(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            LanguageUtils.getString(context, R.string.download_channel),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = LanguageUtils.getString(context, R.string.download_channel_desc)
            enableVibration(false)
            enableLights(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    /** 前台服务通知：一条静态的「正在下载」，具体进度看各任务的进度通知。 */
    fun buildServiceNotification(context: Context): Notification =
        Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(LanguageUtils.getString(context, R.string.download_channel))
            .setContentText(LanguageUtils.getString(context, R.string.download_downloading))
            .setOngoing(true)
            .setProgress(0, 0, true)
            .build()

    /** 带进度条的下载通知。安装系统要求 Android 8+ 必须走 [CHANNEL_ID]。 */
    fun showProgress(context: Context, notifyId: Int, title: String, content: String, progress: Int) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification: Notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress.coerceIn(0, 100), false)
            .build()
        manager.notify(notifyId, notification)
    }

    fun finish(context: Context, key: String, title: String, content: String) {
        cancel(context, notifyId(key))
        showComplete(context, completeId(key), title, content)
    }

    fun showComplete(context: Context, notifyId: Int, title: String, content: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val notification: Notification = Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_download_done)
            .setContentTitle(title)
            .setContentText(content)
            .setOngoing(false)
            .setAutoCancel(true)
            .setProgress(0, 0, false)
            .build()
        manager.notify(notifyId, notification)
    }

    fun cancel(context: Context, notifyId: Int) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.cancel(notifyId)
    }
}
