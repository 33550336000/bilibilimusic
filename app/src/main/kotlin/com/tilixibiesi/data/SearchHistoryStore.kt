package com.tilixibiesi.data

import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import org.json.JSONArray

/**
 * 搜索历史（最多 [LIMIT] 条）。
 *
 * 读的是 `/sdcard` 上的 JSON，而 [load] 会被"弹出搜索历史"这类 UI 动作直接调用。
 * 用一个进程内缓存把读盘收敛到一次：首次读之后都以内存为准，写入同时更新缓存与文件。
 * 缓存写坏了最多是这一条历史丢失，重开 App 即从文件恢复，可接受。
 */
object SearchHistoryStore {
    private const val TAG = "SearchHistoryStore"

    private const val HISTORY_FILE_REL =
        AppPaths.APPDATA_REL + "/history/search_history.json"

    private const val LIMIT = 20

    /** null 表示"还没读过盘"。只在主线程与 io 线程都会访问，用对象锁保护。 */
    private var cached: List<String>? = null

    private fun readArray(): JSONArray {
        val file = StoragePaths.resolveRead(HISTORY_FILE_REL)
        if (!file.exists()) return JSONArray()
        val text = try {
            file.readText()
        } catch (e: Exception) {
            AppLog.d(TAG, "读取搜索历史失败，回退为空")
            return JSONArray()
        }
        if (text.isBlank()) return JSONArray()
        return try {
            JSONArray(text)
        } catch (e: Exception) {
            AppLog.d(TAG, "解析搜索历史失败，回退为空")
            JSONArray()
        }
    }

    private fun writeArray(array: JSONArray) {
        AtomicFileWriter.writeText(StoragePaths.resolveWrite(HISTORY_FILE_REL), array.toString(2))
    }

    fun load(): List<String> = synchronized(this) {
        cached?.let { return it }
        val array = readArray()
        val list = mutableListOf<String>()
        for (i in 0 until array.length()) {
            val word = array.optString(i, "").trim()
            if (word.isNotEmpty()) list.add(word)
        }
        cached = list
        list
    }

    fun add(keyword: String) {
        val word = keyword.trim()
        if (word.isEmpty()) return
        synchronized(this) {
            val updated = (listOf(word) + load().filter { it != word }).take(LIMIT)
            cached = updated
            writeArray(JSONArray(updated))
        }
    }

    fun remove(keyword: String) {
        val word = keyword.trim()
        if (word.isEmpty()) return
        synchronized(this) {
            val updated = load().filter { it != word }
            cached = updated
            writeArray(JSONArray(updated))
        }
    }

    /** 换存储根之后缓存会指向旧文件，必须显式失效。 */
    fun invalidate() {
        synchronized(this) { cached = null }
    }
}
