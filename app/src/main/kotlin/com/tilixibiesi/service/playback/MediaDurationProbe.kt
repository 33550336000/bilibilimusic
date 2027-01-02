package com.tilixibiesi.service.playback

import com.tilixibiesi.util.AppLog

import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 直接读媒体源头部解析真实时长（毫秒），用于纠正部分机型播放器对 MP4/M4A 只回报首个分片时长的问题。
 * 仅解析 [Mp4DurationParser] 支持的 ISO BMFF 头；本地文件读头部，网络源带 Range 读前 64KB。
 * 阻塞执行，调用方须放 io 线程；失败或非 MP4 返回 0。
 */
object MediaDurationProbe {

    private const val TAG = "MediaDurationProbe"
    private const val HEADER_BYTES = 64 * 1024
    private const val CONNECT_TIMEOUT_MS = 3000
    private const val READ_TIMEOUT_MS = 3000

    fun probe(path: String, headers: Map<String, String>): Long = runCatching {
        val head = if (path.startsWith("http")) {
            readRemoteHead(path, headers)
        } else {
            readLocalHead(path)
        }
        if (head == null || head.size < 8) 0L else Mp4DurationParser.parseDurationMs(head, head.size)
    }.getOrElse {
        AppLog.d(TAG, "探测时长失败: ${it.message}")
        0L
    }

    private fun readLocalHead(path: String): ByteArray? {
        val file = File(path)
        if (!file.isFile) return null
        return runCatching {
            file.inputStream().use { readUpTo(it) }
        }.getOrNull()
    }

    private fun readRemoteHead(path: String, headers: Map<String, String>): ByteArray? {
        var connection: HttpURLConnection? = null
        return try {
            val conn = (URL(path).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Range", "bytes=0-${HEADER_BYTES - 1}")
                headers.forEach { (key, value) -> setRequestProperty(key, value) }
            }
            connection = conn
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { readUpTo(it) }
        } catch (e: Exception) {
            AppLog.d(TAG, "读取网络源头部失败: ${e.message}")
            null
        } finally {
            runCatching { connection?.disconnect() }
        }
    }

    private fun readUpTo(input: InputStream): ByteArray {
        val buffer = ByteArray(HEADER_BYTES)
        var total = 0
        while (total < HEADER_BYTES) {
            val read = input.read(buffer, total, HEADER_BYTES - total)
            if (read <= 0) break
            total += read
        }
        return buffer.copyOf(total)
    }
}
