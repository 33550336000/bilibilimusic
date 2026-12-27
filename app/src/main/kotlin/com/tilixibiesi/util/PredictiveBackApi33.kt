package com.tilixibiesi.util

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.os.Build
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * [PredictiveBack] 的 API 33/34 实现细节。
 *
 * 这个对象里才会出现 `android.window.*` 类型（API 33/34 才有）。外层
 * [PredictiveBack] 只在 `Build.VERSION.SDK_INT >= 33` 的分支调用它，所以
 * API 21-32 的类加载/校验过程永远不会碰到这里；反过来，本文件的类型也不会
 * 泄漏到外层的字段或方法签名里。
 *
 * 注册成功返回一个不透明 token（实际是 `OnBackInvokedCallback`），注销时再转回去。
 */
@TargetApi(33)
@SuppressLint("NewApi")
internal object PredictiveBackApi33 {

    fun register(
        activity: Activity,
        onInvoke: () -> Unit,
        onProgress: ((Float) -> Unit)?,
        onCancel: (() -> Unit)?
    ): Any {
        val callback: OnBackInvokedCallback =
            if (Build.VERSION.SDK_INT >= 34) {
                // API 34+：OnBackAnimationCallback 能拿到手势进度与取消事件
                object : OnBackAnimationCallback {
                    override fun onBackStarted(backEvent: BackEvent) {
                        onProgress?.invoke(0f)
                    }

                    override fun onBackProgressed(backEvent: BackEvent) {
                        onProgress?.invoke(backEvent.progress.coerceIn(0f, 1f))
                    }

                    override fun onBackCancelled() {
                        onCancel?.invoke()
                    }

                    override fun onBackInvoked() {
                        onInvoke()
                    }
                }
            } else {
                // API 33：只有最基础的 OnBackInvokedCallback
                OnBackInvokedCallback { onInvoke() }
            }

        activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            callback
        )
        return callback
    }

    fun unregister(activity: Activity, token: Any) {
        val callback = token as? OnBackInvokedCallback ?: return
        activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
    }
}
