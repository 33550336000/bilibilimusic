package com.tilixibiesi.util

import com.tilixibiesi.service.MusicPlayerService

import android.content.Context
import android.content.Intent

/**
 * 向 [MusicPlayerService] 发命令的唯一出口。
 *
 * 本项目和播放服务之间**没有 bindService**，全部靠 `startService(action=...)` 通信，
 * 服务侧对应 [MusicPlayerService.onStartCommand]。UI 侧凡是"播放/暂停/上一首/下一首/
 * 跳转进度"之类的操作都从这里发，不要各自再拼一遍 Intent。
 *
 * [extras] 用 `Pair<String, Any>` 是为了让调用点读起来像具名参数
 * （如 `EXTRA_POSITION to 3`）。只支持 Bundle 能装的几种基础类型；
 * 传入其它类型会打日志并丢弃，不会静默消失。
 */
object MusicServiceCommands {

    private const val TAG = "MusicServiceCommands"

    /**
     * 发一条播放命令。
     *
     * `stopPlay()` 里会 `stopSelf()`，服务销毁后到 UI 侧感知之间有一个窗口；
     * 后台时机（广播回调、定时器回调）在这个窗口里再发命令会抛
     * `IllegalStateException: Not allowed to start service`，直接把 UI 进程崩掉。
     * 所以这里必须兜住，而不是让调用方各自 runCatching。
     */
    fun send(context: Context, action: String, vararg extras: Pair<String, Any>) {
        val intent = Intent(context, MusicPlayerService::class.java).apply {
            this.action = action
            extras.forEach { (key, value) -> putExtraSafely(this, key, value) }
        }
        runCatching { context.startService(intent) }
            .onFailure { AppLog.d(TAG, "发送播放命令失败($action): ${it.message}") }
    }

    /**
     * 通过前台服务入口启动 [MusicPlayerService]。与 [send] 的差异只在启动方式：
     * API 26+ 必须走 `startForegroundService`，调用方不直接构造 Intent。
     */
    fun startForeground(context: Context, action: String? = null, vararg extras: Pair<String, Any>) {
        val intent = Intent(context, MusicPlayerService::class.java).apply {
            if (action != null) this.action = action
            extras.forEach { (key, value) -> putExtraSafely(this, key, value) }
        }
        runCatching { PlatformCompat.startForegroundService(context, intent) }
            .onFailure { AppLog.d(TAG, "前台启动播放服务失败(${action ?: "no-action"}): ${it.message}") }
    }

    private fun putExtraSafely(intent: Intent, key: String, value: Any) {
        when (value) {
            is Boolean -> intent.putExtra(key, value)
            is Int -> intent.putExtra(key, value)
            is Long -> intent.putExtra(key, value)
            is Float -> intent.putExtra(key, value)
            is String -> intent.putExtra(key, value)
            else -> AppLog.d(
                TAG,
                "不支持参数类型 ${value.javaClass.simpleName}（key=$key），该参数已丢弃"
            )
        }
    }
}
