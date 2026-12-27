package com.tilixibiesi.util

import com.tilixibiesi.R
import com.tilixibiesi.data.LanguageUtils
import com.tilixibiesi.data.StoragePaths

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.Settings

/**
 * 启动时的权限引导。
 *
 * - Android 13+ 申请通知权限（`POST_NOTIFICATIONS`）。
 * - 默认存储根在外部存储（`/sdcard/...`）：API 21/22 靠安装时授予的读写权限；
 *   API 23-28 运行时申请 READ/WRITE_EXTERNAL_STORAGE；API 30+ 引导「所有文件访问权限」。
 * - 存储根被运行期切到应用私有目录（`/data/data/com.tilixibiesi`，见
 *   [StoragePaths.isAppPrivateRoot]）时不需要任何存储权限。
 * - API 21/22 没有运行时权限模型，安装时授权即可，整段直接跳过。
 */

object AppPermissions {
    private const val PERMISSION_REQUEST_CODE = 100

    fun requestPermissions(activity: Activity) {
        // API 21/22 没有运行时权限 API，读写外部存储靠安装时授权，直接进入特殊权限检查。
        if (Build.VERSION.SDK_INT < 23) {
            checkSpecialPermissions(activity)
            return
        }
        val runtimePermissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            runtimePermissions.add("android.permission.POST_NOTIFICATIONS")
        }
        // API 23-28 写默认外部根需要运行时申请读写权限；切到应用私有目录后无需申请。
        if (Build.VERSION.SDK_INT < 29 && !StoragePaths.isAppPrivateRoot(activity)) {
            runtimePermissions.add("android.permission.READ_EXTERNAL_STORAGE")
            runtimePermissions.add("android.permission.WRITE_EXTERNAL_STORAGE")
        }
        val required = runtimePermissions.toTypedArray()
        val need = required.filter {
            activity.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED
        }.toTypedArray()
        if (need.isNotEmpty()) {
            activity.requestPermissions(need, PERMISSION_REQUEST_CODE)
        } else {
            checkSpecialPermissions(activity)
        }
    }

    fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
        activity: Activity
    ) {
        if (requestCode == PERMISSION_REQUEST_CODE) {
            if (grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
                checkSpecialPermissions(activity)
            } else {
                ToastUtils.show(activity, LanguageUtils.getString(activity, R.string.perm_partial))
            }
        }
    }

    private fun checkSpecialPermissions(activity: Activity) {
        // 应用私有根：不弹任何存储权限框。
        if (StoragePaths.isAppPrivateRoot(activity)) return
        // 只有外部存储根才需要全盘文件访问；API 30 之前外部存储由运行时/安装时权限兜底
        // （API 29 受 scoped storage 限制，外部根不可任意写，必要时切到应用私有目录）。
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) {
            requestAllFilesPermission(activity)
        }
    }

    private fun requestAllFilesPermission(activity: Activity) {
        // 所有文件访问权限与对应设置页都是 API 30+；同方法内再守一次，避免 InlinedApi
        if (Build.VERSION.SDK_INT < 30) return
        showMaterialDialog(
            activity,
            AlertDialog.Builder(activity, R.style.TransparentDialog)
                .setTitle(LanguageUtils.getString(activity, R.string.perm_need))
                .setMessage(LanguageUtils.getString(activity, R.string.perm_msg))
                .setPositiveButton(LanguageUtils.getString(activity, R.string.perm_go_settings)) { _, _ ->
                    activity.startActivity(
                        Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                            data = Uri.parse("package:${activity.packageName}")
                        }
                    )
                }
                .setNegativeButton(LanguageUtils.getString(activity, R.string.btn_cancel), null)
        )
    }

    private fun showMaterialDialog(activity: Activity, builder: AlertDialog.Builder): AlertDialog {
        return DialogHelper.createStyledDialog(activity, builder, boldItalicAllViews = true)
    }
}
