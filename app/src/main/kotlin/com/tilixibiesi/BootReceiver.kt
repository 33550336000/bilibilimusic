package com.tilixibiesi
import com.tilixibiesi.service.MusicPlayerService

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机自启：静默拉起播放服务，恢复上次的播放状态。
 *
 * 走 [MusicPlayerService.startSilentlyFromBoot] 而不是正常启动流程——开机时没有
 * 前台界面，直接 startForeground 会被系统拒绝，因此延迟到用户第一次打开 App 或
 * 通知真正需要时再转前台（见 MusicPlayerService 里的 `foregroundDeferred`）。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            MusicPlayerService.startSilentlyFromBoot(context)
        }
    }
}
