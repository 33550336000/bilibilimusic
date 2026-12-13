package com.tilixibiesi.util

import com.tilixibiesi.data.AppPaths

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor

import java.io.File
import java.io.FileNotFoundException

/**
 * 把下载好的更新 APK 以 `content://` 暴露给系统安装器。
 *
 * ## 为什么必须自己写一个 Provider
 * `targetSdk` 从 24 起就禁止把 `file://` 交给别的应用（StrictMode 会直接抛
 * `FileUriExposedException`），安装 APK 必须走 `content://` + 临时读授权。
 * 项目零第三方依赖、也没引 androidx，用不了 `androidx.core.content.FileProvider`，
 * 所以这里按 [LogFileProvider] 的同一套路自己实现一个最小 Provider。
 *
 * ## 安全边界
 * - `exported="false"`：外部应用不能直接读
 * - 只允许 `r` 模式
 * - 只服务 [AppPaths.updateDir] 下的 `.apk`，用文件名做白名单，杜绝路径穿越
 *   （`../` 之类会被 [File.getName] 归一后再比对，不可能跳出目录）
 */
class ApkFileProvider : ContentProvider() {

    companion object {
        private const val AUTHORITY_SUFFIX = ".apkfiles"

        const val MIME_APK = "application/vnd.android.package-archive"

        private const val TAG = "ApkFileProvider"

        fun uriFor(context: Context, file: File): Uri = Uri.Builder()
            .scheme("content")
            .authority(context.packageName + AUTHORITY_SUFFIX)
            .appendPath(file.name)
            .build()
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw UnsupportedOperationException("只支持只读打开: $mode")
        if (context == null) throw FileNotFoundException("Provider 尚未初始化")
        val name = uri.lastPathSegment ?: throw FileNotFoundException("缺少文件名")
        // 只认 update 目录下的 .apk，且文件名必须与规范化后的结果一致：
        // 任何带路径分隔符或 .. 的输入都会在这里被拒。
        if (!name.endsWith(".apk", ignoreCase = true) || File(name).name != name) {
            AppLog.d(TAG, "拒绝非法请求: $name")
            throw FileNotFoundException("不允许的文件: $name")
        }
        val file = File(AppPaths.updateDir(), name)
        if (!file.isFile) throw FileNotFoundException("文件不存在: $name")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String = MIME_APK

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
