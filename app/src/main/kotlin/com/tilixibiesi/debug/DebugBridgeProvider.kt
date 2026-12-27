package com.tilixibiesi.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.Process

import java.io.FileNotFoundException

/**
 * ADB 调试桥的 ContentProvider 壳，只做权限校验与转发，命令实现在 [DebugBridge]。
 *
 * 用 `exported="true"` 让 ADB shell 能调用，但入口处严格校验调用者 UID：
 * 只允许 shell、root 与本应用自身，其它应用调用直接抛 SecurityException。
 */
class DebugBridgeProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle =
        handleCall(method, arg)

    override fun call(authority: String, method: String, arg: String?, extras: Bundle?): Bundle =
        handleCall(method, arg)

    private fun handleCall(method: String, arg: String?): Bundle {
        requireAllowedCaller()
        val result = DebugBridge.execute(context, method, arg)
        return Bundle().apply { putString(RESULT_KEY, result) }
    }

    private fun requireAllowedCaller() {
        val uid = Binder.getCallingUid()
        // Process.SHELL_UID / ROOT_UID 是 API 29+ 的常量；这里直接写字面量，
        // 语义完全一致：SHELL_UID = 2000，ROOT_UID = 0。
        val shellUid = 2000
        val rootUid = 0
        if (uid != shellUid && uid != rootUid && uid != Process.myUid()) {
            throw SecurityException("debug bridge denied: uid=$uid")
        }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        requireAllowedCaller()
        return null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        requireAllowedCaller()
        return null
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        requireAllowedCaller()
        return 0
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int {
        requireAllowedCaller()
        return 0
    }

    override fun getType(uri: Uri): String? = null

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireAllowedCaller()
        throw FileNotFoundException("debug bridge does not expose files")
    }

    companion object {
        private const val RESULT_KEY = "result"
    }
}
