package com.tilixibiesi.util

import android.app.Activity
import android.os.Build

import java.util.WeakHashMap

/**
 * 拦截 Android 13+ 的"预测性返回"手势，让页面可以自己做返回动画。
 *
 * 每个需要处理的界面用 [TAG_PAGER] / [TAG_NOW_PLAYING] 之类的标签注册一个回调，
 * 按栈的顺序（后注册的先处理）询问"这次返回你消费吗"。返回 true 表示已处理，
 * 手势到此为止；都不处理则交还系统默认行为。
 *
 * ## API 隔离
 * `android.window.OnBackInvokedCallback` / `OnBackAnimationCallback` / `BackEvent`
 * 都是 API 33/34 才有的类型，API 21 上这些类根本不存在。为避免旧系统在类加载/
 * 校验阶段解析到它们，本文件**不出现任何 `android.window.*` 类型的字段、方法签名
 * 或 import**：真正的注册/注销实现放在 [PredictiveBackApi33] 里，只在
 * `Build.VERSION.SDK_INT >= 33` 的分支被调用（届时才加载这个 helper 类）。
 * 句柄以 `Any` 形式暂存在 [registered] 中，调用方完全不需要知道它的具体类型。
 *
 * Activity 销毁时必须 [clearAll]，否则会持有已销毁界面的引用。
 */
object PredictiveBack {

    private const val TAG = "PredictiveBack"

    const val TAG_PAGER = "pager"
    const val TAG_NOW_PLAYING = "now_playing"
    const val TAG_FULLSCREEN_VIDEO = "fullscreen_video"
    const val TAG_LOGIN = "login"

    private class Handler {
        var onInvoke: () -> Unit = {}
        var onProgress: ((Float) -> Unit)? = null
        var onCancel: (() -> Unit)? = null

        var cancelled = false
    }

    /**
     * 已注册回调的不透明句柄：每个 tag 对应一个 [PredictiveBackApi33] 返回的 token，
     * 真实类型（`OnBackInvokedCallback`）只存在于 helper 内部。
     */
    private val registered = WeakHashMap<Activity, MutableMap<String, Any>>()
    private val handlers = WeakHashMap<Activity, MutableMap<String, Handler>>()

    fun register(
        activity: Activity,
        tag: String,
        onInvoke: () -> Unit,
        onProgress: ((Float) -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ) {
        if (Build.VERSION.SDK_INT < 33) return

        if (activity.isDestroyed) return

        handlers[activity]?.get(tag)?.let { existing ->
            existing.onInvoke = onInvoke
            existing.onProgress = onProgress
            existing.onCancel = onCancel
            if (registered[activity]?.containsKey(tag) != true) {
                existing.cancelled = false
                registerNow(activity, tag, existing)
            }
            return
        }

        val handler = Handler().apply {
            this.onInvoke = onInvoke
            this.onProgress = onProgress
            this.onCancel = onCancel
        }

        val decor = activity.window?.decorView
        if (decor != null && !decor.isAttachedToWindow) {
            handlers.getOrPut(activity) { HashMap() }[tag] = handler
            decor.post {
                if (!handler.cancelled) registerNow(activity, tag, handler)
            }
            return
        }
        registerNow(activity, tag, handler)
    }

    private fun registerNow(activity: Activity, tag: String, handler: Handler) {
        if (Build.VERSION.SDK_INT < 33) return
        if (handler.cancelled) return
        if (registered[activity]?.containsKey(tag) == true) return

        val token = PredictiveBackApi33.register(
            activity = activity,
            onInvoke = handler.onInvoke,
            onProgress = handler.onProgress,
            onCancel = handler.onCancel
        )
        registered.getOrPut(activity) { HashMap() }[tag] = token
        handlers.getOrPut(activity) { HashMap() }[tag] = handler
    }

    fun unregister(activity: Activity, tag: String) {
        if (Build.VERSION.SDK_INT < 33) return

        handlers[activity]?.let { h ->
            h.remove(tag)?.cancelled = true
            if (h.isEmpty()) handlers.remove(activity)
        }

        registered[activity]?.let { map ->
            map.remove(tag)?.let { token ->
                if (map.isEmpty()) registered.remove(activity)
                runCatching {
                    PredictiveBackApi33.unregister(activity, token)
                }.onFailure { AppLog.d(TAG, "注销返回回调失败(tag=${tag}): ${it.message}") }
            }
        }
    }

    fun clearAll(activity: Activity) {
        if (Build.VERSION.SDK_INT < 33) return

        handlers.remove(activity)?.let { map ->
            for (h in map.values) h.cancelled = true
        }
        val map = registered.remove(activity) ?: return
        for (token in map.values) {
            runCatching {
                PredictiveBackApi33.unregister(activity, token)
            }.onFailure { AppLog.d(TAG, "批量注销返回回调失败: ${it.message}") }
        }
    }
}
