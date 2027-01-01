package com.tilixibiesi.data

import com.tilixibiesi.util.AppPermissions
import com.tilixibiesi.util.ContextUtils

import android.content.Context

object AppPermissionsBridge {

    fun request(context: Context) {
        val activity = ContextUtils.unwrapActivity(context) ?: return
        AppPermissions.requestPermissions(activity)
    }

    fun onResult(
        context: Context,
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        val activity = ContextUtils.unwrapActivity(context) ?: return
        AppPermissions.onRequestPermissionsResult(requestCode, permissions, grantResults, activity)
    }
}
