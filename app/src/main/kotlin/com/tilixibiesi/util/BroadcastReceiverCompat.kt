package com.tilixibiesi.util

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Build

/** `registerReceiver` 的 API 33 兼容封装，供 BaseActivity / BasePage / PlaybackBar 共用。
 * API 33+ 必须显式声明 [Context.RECEIVER_EXPORTED] / RECEIVER_NOT_EXPORTED，
 * 否则抛 SecurityException；低版本无带 flag 的重载，走原重载并由 [SuppressLint] 统一豁免。
 */
object BroadcastReceiverCompat {

    /** 以导出（exported）方式注册广播接收器；API 33+ 带 RECEIVER_EXPORTED，低版本不带 flag。 */
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun registerExported(context: Context, receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
    }
}
