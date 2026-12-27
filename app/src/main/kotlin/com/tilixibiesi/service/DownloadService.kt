package com.tilixibiesi.service

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.DownloadNotifier
import com.tilixibiesi.util.bestEffort

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder

/**
 * 下载前台服务：只要有音乐缓存、手动下载或更新包下载在进行，本服务就保持前台，
 * 系统在后台杀进程的概率显著降低；所有下载结束时自动 `stopSelf()`。
 *
 * 用 `startService` 提交任务、每个任务结束时调用 [DownloadService.finish]，
 * 服务内以引用计数管理活跃任务数，归零才退出前台并停止服务，避免多路下载互相
 * 提前把服务停掉。
 *
 * 类型选 `dataSync`：Android 10+ 对前台服务类型有硬性要求，下载属于数据同步，
 * 不能借用 `mediaPlayback`（那个类型只有播放器服务可用）。
 */
class DownloadService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeTasks = 0
        DownloadNotifier.ensureChannel(this)
        startForegroundInternal()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_BEGIN -> activeTasks++
            ACTION_FINISH -> finish()
            else -> {
                // 兼容直接启动（未带 action）：按一个任务计，调用方必须 finish。
                activeTasks++
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // 进程/系统回收服务时清掉常驻通知，避免留下一条"正在下载"的僵尸通知。
        bestEffort { stopForeground(STOP_FOREGROUND_REMOVE) }
        super.onDestroy()
    }

    private fun startForegroundInternal() {
        val notification = DownloadNotifier.buildServiceNotification(this)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(
                DownloadNotifier.SERVICE_NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(DownloadNotifier.SERVICE_NOTIFICATION_ID, notification)
        }
    }

    private fun finish() {
        if (activeTasks > 0) activeTasks--
        if (activeTasks <= 0) {
            activeTasks = 0
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    companion object {
        private const val TAG = "DownloadService"
        private const val ACTION_BEGIN = "com.tilixibiesi.DOWNLOAD_BEGIN"
        private const val ACTION_FINISH = "com.tilixibiesi.DOWNLOAD_FINISH"

        @Volatile
        private var activeTasks = 0

        /** 开启一次下载任务；同一次下载 begin/finish 必须成对。 */
        fun begin(context: Context) {
            runCatching {
                context.startForegroundService(Intent(context, DownloadService::class.java).setAction(ACTION_BEGIN))
            }.onFailure {
                AppLog.d(TAG, "启动下载前台服务失败: ${it.message}")
            }
        }

        /** 结束一次下载任务；活跃任务归零时服务自动停止。 */
        fun end(context: Context) {
            runCatching {
                context.startService(Intent(context, DownloadService::class.java).setAction(ACTION_FINISH))
            }.onFailure {
                AppLog.d(TAG, "结束下载前台服务失败: ${it.message}")
            }
        }

        fun title(context: Context): String =
            LanguageUtils.getString(context, R.string.download_downloading)
    }
}
