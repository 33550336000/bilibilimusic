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
 * - 默认存储根是应用私有目录（`/data/data/com.tilixibiesi`），不需要任何存储权限；
 *   只有用户把存储根显式切到外部存储时，才在 API 30+ 引导「所有文件访问权限」。
 * - API 21/22 没有运行时权限模型，安装时授权即可，整段直接跳过。
 */

object AppPermissions {
    private const val PERMISSION_REQUEST_CODE = 100

    fun requestPermissions(activity: Activity) {
        // API 21/22 没有运行时权限 API；API 23-32 没有需要动态申请的运行时权限
        // （存储权限在 API 30 之前属于安装时授权），直接进入特殊权限检查。
        if (Build.VERSION.SDK_INT < 23) {
            checkSpecialPermissions(activity)
            return
        }
        val runtimePermissions = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            runtimePermissions.add("android.permission.POST_NOTIFICATIONS")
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
        // 默认私有根：不弹任何存储权限框（这是 API 21 能安静启动的关键之一）。
        if (StoragePaths.isAppPrivateRoot(activity)) return
        // 只有外部存储根才需要全盘文件访问；API 30 之前外部存储由安装时权限兜底。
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
