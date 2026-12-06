package com.tilixibiesi.util

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Build
import android.window.BackEvent
import android.window.OnBackAnimationCallback
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

import java.util.WeakHashMap

/**
 * 拦截 Android 13+ 的"预测性返回"手势，让页面可以自己做返回动画。
 *
 * 每个需要处理的界面用 [TAG_PAGER] / [TAG_NOW_PLAYING] 之类的标签注册一个回调，
 * 按栈的顺序（后注册的先处理）询问"这次返回你消费吗"。返回 true 表示已处理，
 * 手势到此为止；都不处理则交还系统默认行为。
 *
 * Activity 销毁时必须 [clearAll]，否则会持有已销毁界面的引用。
 */
object PredictiveBack {

    private const val TAG = "PredictiveBack"

    const val TAG_PAGER = "pager"
    const val TAG_NOW_PLAYING = "now_playing"
    const val TAG_FULLSCREEN_VIDEO = "fullscreen_video"
    const val TAG_LOGIN = "login"

    /** 歌单详情页里的"正在播放"浮层。 */
    const val TAG_DETAIL_NOW_PLAYING = "detail_now_playing"

    private class Handler {
        var onInvoke: () -> Unit = {}
        var onProgress: ((Float) -> Unit)? = null
        var onCancel: (() -> Unit)? = null

        var cancelled = false
    }

    private val registered =
        WeakHashMap<Activity, MutableMap<String, OnBackInvokedCallback>>()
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

    @SuppressLint("NewApi")
    private fun registerNow(activity: Activity, tag: String, handler: Handler) {
        if (handler.cancelled) return
        if (registered[activity]?.containsKey(tag) == true) return

        val callback: OnBackInvokedCallback =
            if (Build.VERSION.SDK_INT >= 34) {
                object : OnBackAnimationCallback {
                    override fun onBackStarted(backEvent: BackEvent) {
                        handler.onProgress?.invoke(0f)
                    }

                    override fun onBackProgressed(backEvent: BackEvent) {
                        handler.onProgress?.invoke(backEvent.progress.coerceIn(0f, 1f))
                    }

                    override fun onBackCancelled() {
                        handler.onCancel?.invoke()
                    }

                    override fun onBackInvoked() {
                        handler.onInvoke()
                    }
                }
            } else {
                OnBackInvokedCallback { handler.onInvoke() }
            }

        activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            callback
        )
        registered.getOrPut(activity) { HashMap() }[tag] = callback
        handlers.getOrPut(activity) { HashMap() }[tag] = handler
    }

    fun unregister(activity: Activity, tag: String) {
        if (Build.VERSION.SDK_INT < 33) return

        handlers[activity]?.let { h ->
            h.remove(tag)?.cancelled = true
            if (h.isEmpty()) handlers.remove(activity)
        }

        registered[activity]?.let { map ->
            map.remove(tag)?.let { callback ->
                if (map.isEmpty()) registered.remove(activity)
                runCatching {
                    activity.onBackInvokedDispatcher
                        .unregisterOnBackInvokedCallback(callback)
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
        for (callback in map.values) {
            runCatching {
                activity.onBackInvokedDispatcher
                    .unregisterOnBackInvokedCallback(callback)
            }.onFailure { AppLog.d(TAG, "批量注销返回回调失败: ${it.message}") }
        }
    }
}
