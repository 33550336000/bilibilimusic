package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [BiliLyric.indexAt] / [BiliLyric.textAt] 的时间边界契约：fromSec/toSec 均为闭区间，
 * 落入行首显示该行，播完最后一行的 toSec 返回 -1/null；相同起点取最后一条。
 */
class BiliLyricTest {

    private fun lyric(vararg lines: Triple<Float, Float, String>) = BiliLyric(
        lines = lines.map { LyricLine(it.first, it.second, it.third) },
        source = BiliLyric.Source.LOCAL
    )

    /** 三行：0-2s / 2-4s / 4-6s，行与行首尾相接。 */
    private fun contiguous() = lyric(
        Triple(0f, 2f, "第一句"),
        Triple(2f, 4f, "第二句"),
        Triple(4f, 6f, "第三句")
    )

    @Test
    fun `空歌词返回 null 与 -1`() {
        val empty = BiliLyric(emptyList(), BiliLyric.Source.LOCAL)
        assertEquals(-1, empty.indexAt(0))
        assertEquals(-1, empty.indexAt(5000))
        assertNull(empty.textAt(0))
    }

    @Test
    fun `行首时刻显示该行`() {
        // fromSec 是闭区间起点。
        assertEquals("第二句", contiguous().textAt(2000))
    }

    @Test
    fun `行内中间时刻显示该行`() {
        assertEquals("第一句", contiguous().textAt(1000))
        assertEquals("第二句", contiguous().textAt(3000))
        assertEquals("第三句", contiguous().textAt(5000))
    }

    @Test
    fun `行尾时刻仍显示该行`() {
        // indexAt 取最后一个 fromSec <= sec 的行。
        assertEquals("第一句", contiguous().textAt(1999))
        assertEquals("第二句", contiguous().textAt(2000))
    }

    @Test
    fun `第一行之前返回 -1`() {
        // 首行之前返回 -1。
        val l = lyric(Triple(2f, 4f, "第一句"))
        assertEquals(-1, l.indexAt(0))
        assertEquals(-1, l.indexAt(1999))
        assertEquals("第一句", l.textAt(2000))
    }

    @Test
    fun `最后一行之后返回 -1`() {
        // toSec 为闭区间，超出最后一行的 toSec 才返回 -1/null。
        assertEquals("第三句", contiguous().textAt(5999))
        assertEquals("第三句", contiguous().textAt(6000))
        assertEquals(-1, contiguous().indexAt(6001))
        assertNull(contiguous().textAt(6001))
        assertEquals(-1, contiguous().indexAt(999_999))
    }

    @Test
    fun `行与行之间有空隙时显示前一行`() {
        // 空隙期间按 toSec 判定，返回 -1。
        val l = lyric(
            Triple(0f, 1f, "第一句"),
            Triple(3f, 4f, "第二句")
        )
        assertEquals("第一句", l.textAt(1000))

        assertEquals(-1, l.indexAt(2000))
        assertEquals("第二句", l.textAt(3000))
    }

    @Test
    fun `单行歌词的整个区间`() {
        val l = lyric(Triple(5f, 8f, "唯一"))
        assertEquals(-1, l.indexAt(4999))
        assertEquals("唯一", l.textAt(5000))
        assertEquals("唯一", l.textAt(6500))
        assertEquals("唯一", l.textAt(8000))
        assertEquals(-1, l.indexAt(8001))
    }

    @Test
    fun `同一时刻有多行时取最后一条`() {
        // 同刻起始取下标最大的一条。
        val l = lyric(
            Triple(1f, 3f, "A"),
            Triple(1f, 3f, "B"),
            Triple(1f, 3f, "C")
        )
        assertEquals("C", l.textAt(2000))
    }

    @Test
    fun `毫秒精度不丢边界`() {
        // 位置以 ms 传入、以秒比较。
        val l = lyric(Triple(1f, 2f, "句"))
        assertEquals("句", l.textAt(1000))
        assertEquals("句", l.textAt(1500))
        assertEquals("句", l.textAt(1999))
        assertEquals("句", l.textAt(2000))
        // textAt 越界返回 null，indexAt 越界返回 -1。
        assertNull(l.textAt(2001))
        assertEquals(-1, l.indexAt(2001))
    }

    @Test
    fun `负位置返回 -1`() {
        // 负位置不崩。
        assertEquals(-1, contiguous().indexAt(-1000))
    }

    @Test
    fun `indexAt 与 textAt 始终一致`() {
        // textAt 基于 indexAt 取文本，两者须一致。
        val l = contiguous()
        for (ms in -1000L..7000L step 137) {
            val idx = l.indexAt(ms)
            val text = l.textAt(ms)
            if (idx < 0) assertNull("ms=$ms 应为 null", text)
            else assertEquals("ms=$ms", l.lines[idx].text, text)
        }
    }

    @Test
    fun `乱序输入不抛异常`() {
        // 乱序输入只要求不抛异常，返回值未定义。
        val l = lyric(
            Triple(5f, 6f, "后"),
            Triple(1f, 2f, "前")
        )
        l.indexAt(3000)
        l.textAt(3000)
        l.indexAt(0)
        l.indexAt(99_999)
    }
}
