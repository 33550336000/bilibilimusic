package com.tilixibiesi.util

import android.util.Log

object AppLog {

    private const val MAX_ENTRIES = 2000

    private const val DEDUP_WINDOW_MS = 3000L

    private val entries = ArrayDeque<Entry>(MAX_ENTRIES)

    private val lastSeen = HashMap<String, Long>()

    private val timeFormat = java.text.SimpleDateFormat("MM-dd HH:mm:ss.SSS", java.util.Locale.US)

    private class Entry(val time: Long, val tag: String, val message: String)

    /** SimpleDateFormat 非线程安全，导出与调试读取可能并发，统一在此加锁格式化。 */
    private fun formatTime(time: Long): String = synchronized(timeFormat) {
        timeFormat.format(java.util.Date(time))
    }

    fun d(tag: String, message: String): Int {
        record(tag, message)
        return Log.d(tag, message)
    }

    private fun record(tag: String, message: String) {

        synchronized(entries) {
            val now = System.currentTimeMillis()
            val key = tag + ": " + message
            val last = lastSeen[key]
            if (last != null && now - last < DEDUP_WINDOW_MS) return

            if (lastSeen.size >= MAX_ENTRIES) lastSeen.clear()
            lastSeen[key] = now
            if (entries.size >= MAX_ENTRIES) entries.removeFirst()
            entries.addLast(Entry(now, tag, message))
        }
    }

    fun writeTo(out: java.io.OutputStream): Int {
        val snapshot: List<Entry>
        synchronized(entries) {
            snapshot = entries.toList()
        }
        val writer = out.bufferedWriter(Charsets.UTF_8)
        for (e in snapshot) {
            writer.write(formatTime(e.time))
            writer.write("  D  ")
            writer.write(e.tag)
            writer.write(": ")
            writer.write(e.message)
            writer.write("\n")
        }
        writer.flush()
        return snapshot.size
    }

    /**
     * 返回最近 [limit] 条日志，已格式化成单行文本（时间 + tag + 消息）。
     * [tag] 精确匹配（忽略大小写），[keyword] 对消息做包含匹配（忽略大小写），
     * 两者都为 null 时取全部。供调试桥在不导出文件的情况下直接读取。
     */
    fun snapshot(tag: String? = null, keyword: String? = null, limit: Int = 200): List<String> {
        val tagFilter = tag?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        val kwFilter = keyword?.trim()?.takeIf { it.isNotEmpty() }?.lowercase()
        synchronized(entries) {
            return entries.asSequence()
                .filter { tagFilter == null || it.tag.lowercase() == tagFilter }
                .filter { kwFilter == null || it.message.lowercase().contains(kwFilter) }
                .toList()
                .takeLast(limit.coerceAtLeast(0))
                .map { "${formatTime(it.time)}  D  ${it.tag}: ${it.message}" }
        }
    }

    /** 清空内存日志（去重表一并清空，避免清完后相同消息被继续抑制）。 */
    fun clear() {
        synchronized(entries) {
            entries.clear()
            lastSeen.clear()
        }
    }

    fun isEmpty(): Boolean = synchronized(entries) { entries.isEmpty() }

    fun defaultFileName(): String =
        "logcat-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US)
            .format(java.util.Date()) + ".txt"
}
