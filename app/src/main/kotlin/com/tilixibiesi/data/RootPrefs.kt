package com.tilixibiesi.data

import com.tilixibiesi.util.AppExecutors
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import org.json.JSONArray
import org.json.JSONObject

import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * 用一个 JSON 文件实现的 [Prefs]，替代 SharedPreferences。
 *
 * ## 为什么不用 SharedPreferences
 * 本项目的设置需要跟着"存储根目录"一起迁移（用户可以整个换 SD 卡目录），而且
 * 配置文件要允许用户手动编辑、导出备份。SharedPreferences 文件在 App 私有目录里，
 * 这两点都做不到，所以这里自己实现一份，落在 [PrefsManager.CONFIG_REL_PATH]。
 *
 * ## 文件格式
 * 每个键存成一个带类型标签的对象，避免 JSON 数字类型模糊（Int 和 Long 读回来分不清）：
 * ```json
 * { "font_size": {"t": "i", "v": 15},
 *   "collapsed_sections": {"t": "ss", "v": ["music", "ui"]} }
 * ```
 * 类型标签见 [TAG_STRING] 等常量；遇到未知标签会跳过该项而不是整份失败。
 *
 * ## 一致性
 * - 全量缓存进 [cache]，读操作不加锁
 * - 写操作在 [lock] 内改缓存并异步落盘（[AtomicFileWriter]）
 * - 文件损坏时原地重命名为 `*.bad` 并以空配置启动，不会让 App 起不来
 * - [isExternallyModified] 用 修改时间×31 + 长度 做指纹，检测用户手动改文件，
 *   由 MyApplication 在进入前台时调用 [reload]
 */
class RootPrefs(
    private val fileProvider: () -> File
) : Prefs {

    companion object {
        private const val TAG = "RootPrefs"

        private const val TAG_STRING = "s"
        private const val TAG_INT = "i"
        private const val TAG_LONG = "l"
        private const val TAG_FLOAT = "f"
        private const val TAG_BOOL = "b"
        private const val TAG_STRING_SET = "ss"

        private val writeSeq = AtomicLong(0)

        private const val MAX_FILE_BYTES = 4L * 1024 * 1024
    }

    private val lock = Any()

    @Volatile
    private var loadedStamp: Long = -1L

    @Volatile
    private var cache: MutableMap<String, Any?> = load()

    init {
        loadedStamp = currentStamp()
    }

    private fun file(): File = fileProvider()

    private fun load(): MutableMap<String, Any?> {
        val result = mutableMapOf<String, Any?>()
        val target = runCatching { file() }.getOrNull() ?: return result
        if (!target.isFile || target.length() <= 0L) return result
        if (target.length() > MAX_FILE_BYTES) {
            AppLog.d(TAG, "配置文件过大(${target.length()} 字节)，跳过读取: ${target.absolutePath}")
            return result
        }
        return try {
            val root = JSONObject(target.readText())
            val keys = root.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val entry = root.optJSONObject(key) ?: continue
                decode(entry)?.let { result[key] = it.value }
            }
            result
        } catch (e: Exception) {
            AppLog.d(TAG, "配置文件解析失败，将使用空配置: ${e.message}")
            runCatching {
                val backup = File(target.parentFile, target.name + ".bad")
                if (backup.exists()) backup.delete()
                target.renameTo(backup)
            }.onFailure { AppLog.d(TAG, "备份损坏配置失败: ${it.message}") }
            mutableMapOf()
        }
    }

    private class Decoded(val value: Any?)

    private fun decode(entry: JSONObject): Decoded? {
        val type = entry.optString("t")
        return when (type) {
            TAG_STRING -> Decoded(entry.optString("v"))
            TAG_INT -> Decoded(entry.optInt("v"))
            TAG_LONG -> Decoded(entry.optLong("v"))
            TAG_FLOAT -> Decoded(entry.optDouble("v").toFloat())
            TAG_BOOL -> Decoded(entry.optBoolean("v"))
            TAG_STRING_SET -> {
                val arr = entry.optJSONArray("v") ?: JSONArray()
                val set = mutableSetOf<String>()
                for (i in 0 until arr.length()) set.add(arr.optString(i))
                Decoded(set)
            }
            else -> {
                AppLog.d(TAG, "未知的类型标签 '$type'，已跳过该项")
                null
            }
        }
    }

    override fun getString(key: String, defValue: String?): String? =
        cache[key] as? String ?: defValue

    override fun getInt(key: String, defValue: Int): Int = cache[key] as? Int ?: defValue

    override fun getLong(key: String, defValue: Long): Long = cache[key] as? Long ?: defValue

    override fun getFloat(key: String, defValue: Float): Float = cache[key] as? Float ?: defValue

    override fun getBoolean(key: String, defValue: Boolean): Boolean =
        cache[key] as? Boolean ?: defValue

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValue: Set<String>?): Set<String>? =
        (cache[key] as? Set<String>) ?: defValue

    override fun contains(key: String): Boolean = cache.containsKey(key)

    override fun edit(): Prefs.Editor = Editor()

    private inner class Editor : Prefs.Editor {

        private val pending = LinkedHashMap<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clearAll = false

        override fun putString(key: String, value: String?) = applyOp(key, value)
        override fun putInt(key: String, value: Int) = applyOp(key, value)
        override fun putLong(key: String, value: Long) = applyOp(key, value)
        override fun putFloat(key: String, value: Float) = applyOp(key, value)
        override fun putBoolean(key: String, value: Boolean) = applyOp(key, value)
        override fun putStringSet(key: String, values: Set<String>?) = applyOp(key, values)

        private fun applyOp(key: String, value: Any?): Prefs.Editor {
            pending[key] = value
            removals.remove(key)
            return this
        }

        override fun remove(key: String): Prefs.Editor {
            pending.remove(key)
            removals.add(key)
            return this
        }

        override fun clear(): Prefs.Editor {
            pending.clear()
            removals.clear()
            clearAll = true
            return this
        }

        override fun apply() {
            synchronized(lock) {
                val next = if (clearAll) mutableMapOf() else HashMap(cache)
                for (key in removals) next.remove(key)
                for ((key, value) in pending) {
                    if (value == null) next.remove(key) else next[key] = value
                }
                cache = next
                persistAsync(next)
            }
        }

        override fun commit(): Boolean {
            synchronized(lock) {
                var next = if (clearAll) mutableMapOf() else HashMap(cache)
                for (key in removals) next.remove(key)
                for ((key, value) in pending) {
                    if (value == null) next.remove(key) else next[key] = value
                }
                val seq = writeSeq.incrementAndGet()
                return persist(next, seq).also { ok ->
                    if (ok) cache = next
                }
            }
        }
    }

    private val lastPersistedSeq = AtomicLong(0)

    /**
     * 把 [lastPersistedSeq] 推进到 `max(旧值, seq)`。
     *
     * 不用 `AtomicLong.updateAndGet`：它是 API 24+。这里用 compareAndSet 循环
     * 保持完全相同的"只增不减取最大值"语义——若发现当前值已经 >= seq，
     * 说明别的线程已经写过更大的序号，直接返回即可。
     */
    private fun advanceLastPersistedSeq(seq: Long) {
        while (true) {
            val prev = lastPersistedSeq.get()
            if (prev >= seq) return
            if (lastPersistedSeq.compareAndSet(prev, seq)) return
        }
    }

    private fun persistAsync(snapshot: Map<String, Any?>) {
        val seq = writeSeq.incrementAndGet()
        AppExecutors.io.execute { persist(snapshot, seq) }
    }

    private fun persist(snapshot: Map<String, Any?>, seq: Long): Boolean {
        val target = runCatching { file() }.getOrNull() ?: return false
        if (seq < lastPersistedSeq.get()) {
            AppLog.d(TAG, "丢弃迟到的旧快照(seq=$seq)：已有 ${lastPersistedSeq.get()} 落盘")
            return true
        }
        return try {
            val root = JSONObject()
            for ((key, value) in snapshot) {
                if (key.length < 3) {
                    AppLog.d(TAG, "拒绝写入可疑键名 '$key' -> ${value}，请排查写入来源")
                    continue
                }
                encode(value)?.let { root.put(key, it) }
            }
            val ok = AtomicFileWriter.writeText(target, root.toString(), sync = false)
            if (ok) {
                advanceLastPersistedSeq(seq)
                loadedStamp = currentStamp()
            } else {
                AppLog.d(TAG, "配置文件写入失败(seq=$seq): ${target.absolutePath}")
            }
            ok
        } catch (e: Exception) {
            AppLog.d(TAG, "配置文件写入异常(seq=$seq): ${e.message}")
            false
        }
    }

    private fun encode(value: Any?): JSONObject? = when (value) {
        null -> null
        is String -> JSONObject().put("t", TAG_STRING).put("v", value)
        is Int -> JSONObject().put("t", TAG_INT).put("v", value)
        is Long -> JSONObject().put("t", TAG_LONG).put("v", value)
        is Float -> JSONObject().put("t", TAG_FLOAT).put("v", value.toDouble())
        is Boolean -> JSONObject().put("t", TAG_BOOL).put("v", value)
        is Set<*> -> {
            val arr = JSONArray()
            for (item in value) arr.put(item?.toString() ?: "")
            JSONObject().put("t", TAG_STRING_SET).put("v", arr)
        }
        else -> {
            AppLog.d(TAG, "不支持的类型 ${value::class.java.simpleName}，已跳过")
            null
        }
    }

    fun reload() {
        synchronized(lock) {
            cache = load()
            loadedStamp = currentStamp()
        }
    }

    private fun currentStamp(): Long {
        val f = runCatching { file() }.getOrNull() ?: return -1L
        return if (f.isFile) f.lastModified() * 31 + f.length() else -1L
    }

    fun isExternallyModified(): Boolean {
        val stamp = currentStamp()
        if (stamp < 0L) return false
        return stamp != loadedStamp
    }
}
