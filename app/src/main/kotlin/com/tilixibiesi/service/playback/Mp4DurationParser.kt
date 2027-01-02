package com.tilixibiesi.service.playback

/**
 * 从媒体源头部字节解析 ISO BMFF（MP4 / M4A / 分段 MP4）总时长（毫秒）。
 * 顺序：moov/mvhd → mvex/mehd（mvhd 时长为 0 的分段文件）→ 顶层 sidx 各分片时长求和。
 * 只解析从起点连续的 box（要求 moov/sidx 位于读取到的头部窗口内），无法判定时返回 0。
 */
object Mp4DurationParser {

    private const val HEADER_LIMIT = 64 * 1024

    fun parseDurationMs(data: ByteArray, length: Int = data.size): Long {
        val end = minOf(length, data.size, HEADER_LIMIT)
        var offset = 0
        var sidxMs = 0L
        while (offset + 8 <= end) {
            var boxSize = u32(data, offset)
            val type = boxType(data, offset + 4)
            var headerSize = 8
            if (boxSize == 1L) {
                if (offset + 16 > end) break
                boxSize = u64(data, offset + 8)
                headerSize = 16
            } else if (boxSize == 0L) {
                boxSize = (end - offset).toLong()
            }
            if (boxSize < headerSize || offset + boxSize > end) break
            val boxEnd = (offset + boxSize).toInt()
            when (type) {
                "moov" -> {
                    val ms = parseMoov(data, offset + headerSize, boxEnd)
                    if (ms > 0L) return ms
                }
                "sidx" -> {
                    val ms = parseSidx(data, offset, boxEnd)
                    if (ms > 0L) sidxMs += ms
                }
            }
            offset = boxEnd
        }
        return sidxMs
    }

    private fun parseMoov(data: ByteArray, start: Int, end: Int): Long {
        var movieMs = 0L
        var movieTimescale = 0L
        var fragmentDuration = 0L
        var offset = start
        while (offset + 8 <= end) {
            val rawSize = u32(data, offset)
            val boxSize = if (rawSize == 0L) (end - offset).toLong() else rawSize
            if (boxSize < 8 || offset + boxSize > end) break
            val boxEnd = (offset + boxSize).toInt()
            when (boxType(data, offset + 4)) {
                "mvhd" -> {
                    val payload = offset + 8
                    if (payload + 4 <= boxEnd) {
                        val version = data[payload].toInt() and 0xFF
                        if (version == 1) {
                            if (payload + 32 <= boxEnd) {
                                movieTimescale = u32(data, payload + 20)
                                val dur = u64(data, payload + 24)
                                if (movieTimescale > 0L && dur > 0L && dur != -1L) {
                                    movieMs = dur * 1000L / movieTimescale
                                }
                            }
                        } else if (payload + 20 <= boxEnd) {
                            movieTimescale = u32(data, payload + 12)
                            val dur = u32(data, payload + 16)
                            if (movieTimescale > 0L && dur > 0L && dur != 0xFFFFFFFFL) {
                                movieMs = dur * 1000L / movieTimescale
                            }
                        }
                    }
                }
                "mvex" -> {
                    var child = offset + 8
                    while (child + 8 <= boxEnd) {
                        val childSize = u32(data, child)
                        if (childSize < 8 || child + childSize > boxEnd) break
                        if (boxType(data, child + 4) == "mehd") {
                            val payload = child + 8
                            if (payload + 8 <= child + childSize) {
                                val version = data[payload].toInt() and 0xFF
                                fragmentDuration = if (version == 1 && payload + 12 <= child + childSize) {
                                    u64(data, payload + 4)
                                } else {
                                    u32(data, payload + 4)
                                }
                            }
                        }
                        child += childSize.toInt()
                    }
                }
            }
            offset = boxEnd
        }
        if (movieMs > 0L) return movieMs
        if (movieTimescale > 0L && fragmentDuration > 0L && fragmentDuration != 0xFFFFFFFFL) {
            return fragmentDuration * 1000L / movieTimescale
        }
        return 0L
    }

    private fun parseSidx(data: ByteArray, boxStart: Int, boxEnd: Int): Long {
        if (boxStart + 32 > boxEnd) return 0L
        val version = data[boxStart + 8].toInt() and 0xFF
        val timescale = u32(data, boxStart + 16)
        if (timescale <= 0L) return 0L
        val entriesStart: Int
        val count: Int
        if (version == 1) {
            if (boxStart + 40 > boxEnd) return 0L
            entriesStart = boxStart + 40
            count = u16(data, boxStart + 38)
        } else {
            entriesStart = boxStart + 32
            count = u16(data, boxStart + 30)
        }
        var total = 0L
        var offset = entriesStart
        for (i in 0 until count) {
            if (offset + 12 > boxEnd) break
            total += u32(data, offset + 4)
            offset += 12
        }
        if (total <= 0L) return 0L
        return total * 1000L / timescale
    }

    private fun u16(data: ByteArray, offset: Int): Int =
        ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun u32(data: ByteArray, offset: Int): Long =
        ((data[offset].toLong() and 0xFF) shl 24) or
            ((data[offset + 1].toLong() and 0xFF) shl 16) or
            ((data[offset + 2].toLong() and 0xFF) shl 8) or
            (data[offset + 3].toLong() and 0xFF)

    private fun u64(data: ByteArray, offset: Int): Long =
        (u32(data, offset) shl 32) or u32(data, offset + 4)

    private fun boxType(data: ByteArray, offset: Int): String =
        String(data, offset, 4, Charsets.US_ASCII)
}
