package com.tilixibiesi.util

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings

import java.io.File

/**
 * 安装 APK：权限判定 + 拉起系统安装器。
 *
 * ## 两个容易踩的点
 *
 * 1. **`REQUEST_INSTALL_PACKAGES` 是"特殊权限"**（AppOps 管理，不是运行时权限），
 *    没法用 `requestPermissions` 申请，只能引导用户去
 *    [Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES] 手动打开。而且它只接收
 *    **`package:` 形式的 data URI**，少了这个 data 会抛 ActivityNotFound。
 *
 * 2. **安装器只接受 `content://`**。直接把 `file://` 塞进 Intent 在
 *    targetSdk >= 24 上会抛 `FileUriExposedException`。所以走 [ApkFileProvider]，
 *    并必须带上 `FLAG_GRANT_READ_URI_PERMISSION`，否则安装器读不到文件，
 *    表现为"打开解析包时出现问题"。
 */
object ApkInstaller {

    private const val TAG = "ApkInstaller"

    /** 是否已获得"安装未知应用"权限。 */
    fun canInstall(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 26) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            // API 26 以下安装 APK 不需要「安装未知应用」权限，始终可装
            true
        }

    /** 跳转到本应用的「安装未知应用」设置页。 */
    fun openInstallSettings(context: Context) {
        // API 26 以下没有「安装未知应用」权限，canInstall 恒为 true、正常不会走到这里；
        // 直接返回，避免在旧系统上打开不存在的设置页（ACTION_MANAGE_UNKNOWN_APP_SOURCES 仅 API 26+ 可用）。
        if (Build.VERSION.SDK_INT < 26) return
        try {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                    data = Uri.parse("package:${context.packageName}")
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
        } catch (e: Exception) {
            AppLog.d(TAG, "无法打开安装权限设置页: ${e.message}")
            // 个别 ROM 砍掉了带 package 的入口，退回应用详情页
            bestEffort {
                context.startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:${context.packageName}")
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            }
        }
    }

    /**
     * 拉起系统安装器。**调用前必须确认 [canInstall] 为 true**，
     * 否则安装器会直接弹「已禁止安装」且没有任何回调，用户会以为按钮失灵。
     */
    fun install(context: Context, apk: File): Boolean {
        if (!apk.isFile || apk.length() == 0L) {
            AppLog.d(TAG, "APK 不存在或为空: ${apk.absolutePath}")
            return false
        }
        val uri = ApkFileProvider.uriFor(context, apk)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, ApkFileProvider.MIME_APK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            context.startActivity(intent)
            true
        } catch (e: Exception) {
            AppLog.d(TAG, "拉起安装器失败: ${e.message}")
            false
        }
    }
}
