package com.tilixibiesi.bili

import com.tilixibiesi.data.AppPaths
import com.tilixibiesi.data.DataFileUtils
import com.tilixibiesi.data.StoragePaths
import com.tilixibiesi.model.BiliVideo
import com.tilixibiesi.model.MusicBean
import com.tilixibiesi.util.AppLog
import com.tilixibiesi.util.AtomicFileWriter
import org.json.JSONArray
import org.json.JSONObject

object BiliHistoryHelper {
    private const val TAG = "BiliHistoryHelper"
    private const val HISTORY_FILE_REL = AppPaths.APPDATA_REL + "/bilibili/history.json"

    /**
     * 读文件 + 解析的锁。
     *
     * `addEntry` 是"读-改-写"：没有锁时两个 io 线程并发调用会互相覆盖，后写者
     * 把前一条挤掉。搜索页记录历史就是从 [com.tilixibiesi.util.AppExecutors.io]
     * 并发调用的。
     */
    private val lock = Any()

    private fun readJsonArray(): JSONArray {
        val file = StoragePaths.resolveRead(HISTORY_FILE_REL)
        if (!file.exists()) return JSONArray()
        // readText 也可能抛（权限/拔出 SD 卡），旧实现把它放在 try 之外，
        // 会让 IOException 直接冲出整个 loadAll()
        val text = runCatching { file.readText() }.getOrElse {
            AppLog.d(TAG, "读取观看历史失败: ${it.message}")
            return JSONArray()
        }
        if (text.isBlank()) return JSONArray()
        return try {
            JSONArray(text)
        } catch (e: Exception) {
            AppLog.d(TAG, "读取观看历史失败，回退为空列表")
            JSONArray()
        }
    }

    /**
     * 逐条解析，坏记录跳过。
     *
     * 旧实现里 `parseEntry` 用 `getString("title")` / `getString("bvid")`，
     * 历史遗留条目只要缺一个字段就抛 JSONException，而外层没有逐条兜底，
     * 结果是**一条坏记录让整份观看历史变空**。
     */
    private fun parseAll(durationAsSeconds: Boolean): List<MusicBean> {
        val jsonArray = readJsonArray()
        val list = mutableListOf<MusicBean>()
        var skipped = 0
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i)
            if (obj == null) {
                skipped++
                continue
            }
            val parsed = runCatching { parseEntry(obj, durationAsSeconds) }.getOrNull()
            if (parsed == null) skipped++ else list.add(parsed)
        }
        if (skipped > 0) AppLog.d(TAG, "跳过 $skipped 条无法解析的历史记录")
        return list
    }

    fun loadAll(): List<MusicBean> = parseAll(durationAsSeconds = false)

    fun loadAllNormalized(): List<MusicBean> = parseAll(durationAsSeconds = true)

    fun findByDisplayName(displayName: String): MusicBean? {
        val target = DataFileUtils.getDisplayName(displayName)
        val jsonArray = readJsonArray()
        for (i in 0 until jsonArray.length()) {
            val obj = jsonArray.optJSONObject(i) ?: continue
            val title = obj.optString("title", "")
            if (title.isEmpty()) continue
            if (DataFileUtils.getDisplayName(title) == target) {
                return runCatching { parseEntry(obj, durationAsSeconds = true) }.getOrNull()
            }
        }
        return null
    }

    private fun parseEntry(obj: JSONObject, durationAsSeconds: Boolean): MusicBean {
        val title = obj.optString("title", "")
        val bvid = obj.optString("bvid", "")
        // 标题与 bvid 是这份记录存在的前提；缺任意一个就当坏记录
        require(title.isNotEmpty() && bvid.isNotEmpty()) { "history entry missing title/bvid" }
        val rawDuration = obj.optString("duration", "0")
        return MusicBean(title, "").apply {
            isBilibili = true
            this.bvid = bvid
            author = obj.optString("author", "")
            duration = if (durationAsSeconds) parseDurationSeconds(rawDuration) else rawDuration.toIntOrNull() ?: 0
            coverUrl = obj.optString("coverUrl", "").ifEmpty { null }
            musicUrl = ""
        }
    }

    private fun parseDurationSeconds(raw: String): Int = raw.split(":").let { parts ->
        if (parts.size == 2) {
            (parts[0].toIntOrNull() ?: 0) * 60 + (parts[1].toIntOrNull() ?: 0)
        } else {
            parts[0].toIntOrNull() ?: 0
        }
    }

    fun addEntry(video: BiliVideo) {
        synchronized(lock) {
            val dir = StoragePaths.resolveWrite(HISTORY_FILE_REL).parentFile
            if (dir != null && !dir.exists()) dir.mkdirs()
            val jsonArray = readJsonArray()
            for (i in 0 until jsonArray.length()) {
                val existing = jsonArray.optJSONObject(i)?.optString("bvid", "") ?: continue
                if (existing == video.bvid) return
            }
            val newObj = JSONObject().apply {
                put("title", video.title)
                put("bvid", video.bvid)
                put("author", video.author)
                put("duration", video.duration)
                put("coverUrl", video.coverUrl)
            }
            jsonArray.put(newObj)
            AtomicFileWriter.writeText(StoragePaths.resolveWrite(HISTORY_FILE_REL), jsonArray.toString(2))
        }
    }

    fun removeByBvid(bvid: String) {
        synchronized(lock) {
            val jsonArray = readJsonArray()
            val newArray = JSONArray()
            var removed = false
            for (i in 0 until jsonArray.length()) {
                val obj = jsonArray.optJSONObject(i) ?: continue
                if (obj.optString("bvid", "") == bvid) removed = true
                else newArray.put(obj)
            }
            if (removed) {
                AtomicFileWriter.writeText(StoragePaths.resolveWrite(HISTORY_FILE_REL), newArray.toString(2))
            }
        }
    }
}
