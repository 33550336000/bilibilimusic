package com.tilixibiesi.util

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Build

/**
 * `registerReceiver` 的 API 33 兼容封装。
 *
 * Android 13（API 33）起，targetSdk >= 33 的应用注册广播接收器必须显式声明
 * `RECEIVER_EXPORTED` / `RECEIVER_NOT_EXPORTED`，否则系统直接抛
 * `SecurityException`；但 minSdk 30 的旧系统上又没有这个带 flag 的重载。
 * 于是此前 BaseActivity / BasePage / PlaybackBar 三处各写了一遍
 * `if (Build.VERSION.SDK_INT >= 33) ... else ...` 的同构分支。
 *
 * 本封装保留完全一致的行为：API 33+ 走 [Context.RECEIVER_EXPORTED]，
 * 旧系统走不带 flag 的重载；后者在 lint 上由 [SuppressLint] 统一豁免
 * （`UnspecifiedRegisterReceiverFlag` 只在缺 flag 的那条调用上触发）。
 */
object BroadcastReceiverCompat {

    /**
     * 以导出（exported）方式注册广播接收器。
     *
     * 与原先各处内联分支逐字等价：
     * - `Build.VERSION.SDK_INT >= 33`：`registerReceiver(receiver, filter, RECEIVER_EXPORTED)`
     * - 否则：`registerReceiver(receiver, filter)`
     */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun registerExported(context: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }
}
