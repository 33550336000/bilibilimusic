package com.tilixibiesi.service.playback

import org.junit.Assert.assertEquals
import org.junit.Test

import java.io.ByteArrayOutputStream

/** [Mp4DurationParser]：mvhd 时长、分段文件 mehd 兜底、sidx 分片求和与非法输入。 */
class Mp4DurationParserTest {

    @Test
    fun `mvhd 时长优先`() {
        val bytes = mp4(
            box("ftyp", ByteArray(4)),
            box("moov", box("mvhd", mvhdV0(1000, 29205)))
        )
        assertEquals(29205L, Mp4DurationParser.parseDurationMs(bytes))
    }

    @Test
    fun `mvhd 时长为零时用 mvex mehd 分片总时长`() {
        val bytes = mp4(
            box("ftyp", ByteArray(4)),
            box(
                "moov",
                box("mvhd", mvhdV0(1000, 0)),
                box("mvex", box("mehd", mehdV0(29205)))
            )
        )
        assertEquals(29205L, Mp4DurationParser.parseDurationMs(bytes))
    }

    @Test
    fun `无 moov 时长时汇总顶层 sidx 分片`() {
        val entries = intArrayOf(239616, 201712)
        val bytes = mp4(box("sidx", sidxV0(48000, entries)))
        assertEquals(9194L, Mp4DurationParser.parseDurationMs(bytes))
    }

    @Test
    fun `非 mp4 数据返回零`() {
        val bytes = "ID3\u0004\u0000\u0000\u0000\u0000".toByteArray(Charsets.ISO_8859_1)
        assertEquals(0L, Mp4DurationParser.parseDurationMs(bytes))
    }

    private fun mp4(vararg boxes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        boxes.forEach { out.write(it) }
        return out.toByteArray()
    }

    private fun box(type: String, vararg payloads: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val payload = payloads.fold(ByteArray(0)) { acc, bytes -> acc + bytes }
        val size = 8 + payload.size
        out.write(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()))
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun mvhdV0(timescale: Int, duration: Int): ByteArray {
        val payload = ByteArray(100)
        writeU32(payload, 12, timescale)
        writeU32(payload, 16, duration)
        return payload
    }

    private fun mehdV0(duration: Int): ByteArray {
        val payload = ByteArray(8)
        writeU32(payload, 4, duration)
        return payload
    }

    private fun sidxV0(timescale: Int, entries: IntArray): ByteArray {
        val payload = ByteArray(24 + entries.size * 12)
        writeU32(payload, 8, timescale)
        writeU16(payload, 22, entries.size)
        entries.forEachIndexed { index, duration ->
            writeU32(payload, 24 + index * 12 + 4, duration)
        }
        return payload
    }

    private fun writeU16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 8).toByte()
        target[offset + 1] = value.toByte()
    }

    private fun writeU32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value ushr 24).toByte()
        target[offset + 1] = (value ushr 16).toByte()
        target[offset + 2] = (value ushr 8).toByte()
        target[offset + 3] = value.toByte()
    }
}
