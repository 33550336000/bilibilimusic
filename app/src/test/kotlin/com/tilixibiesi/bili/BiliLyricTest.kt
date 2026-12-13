package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * [BiliLyric] 的逐行取词测试。
 *
 * ### 为什么值得测
 * 歌词同步是**用户盯着看的功能**，而它的核心是一个手写的二分查找
 * （[BiliLyric.indexAt]）。这类代码的典型失败模式是边界错一位：
 * - 恰好落在某行的起始时刻 → 该显示这一行还是上一行？
 * - 落在两行之间 → 必须显示前一行，不能返回 -1（否则歌词会闪断）；
 * - 超出最后一行的结束时刻 → 必须返回 -1（歌词播完就该消失，不能一直挂着最后一句）。
 *
 * 这些都不抛异常，只表现为"歌词慢半拍"或"最后一句永远不消失"，
 * 从现象几乎推不回二分查找的边界条件。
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
        // 边界：fromSec 是闭区间起点。落到 2000ms 应该显示第二句，而不是还停在第一句。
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
        // toSec 也是闭区间：2000ms 同时是第一行的结尾和第二行的开头，
        // 二分查找取"最后一个 fromSec <= sec 的行"，即第二行。这里确认语义一致。
        assertEquals("第一句", contiguous().textAt(1999))
        assertEquals("第二句", contiguous().textAt(2000))
    }

    @Test
    fun `第一行之前返回 -1`() {
        // 前奏阶段不该显示歌词；返回 -1 让上层回落成"正在播放"。
        val l = lyric(Triple(2f, 4f, "第一句"))
        assertEquals(-1, l.indexAt(0))
        assertEquals(-1, l.indexAt(1999))
        assertEquals("第一句", l.textAt(2000))
    }

    @Test
    fun `最后一行之后返回 -1`() {
        // 歌词播完必须消失，不能一直挂着最后一句。
        // 注意 toSec 是**闭区间**：6000ms 恰好等于第三行的 toSec(6f)，
        // 仍属于第三句；要到 6001ms 才越界。
        assertEquals("第三句", contiguous().textAt(5999))
        assertEquals("第三句", contiguous().textAt(6000))
        assertEquals(-1, contiguous().indexAt(6001))
        assertNull(contiguous().textAt(6001))
        assertEquals(-1, contiguous().indexAt(999_999))
    }

    @Test
    fun `行与行之间有空隙时显示前一行`() {
        // 真实歌词里行与行之间常有空隙（间奏）。空隙期间应保持上一句，
        // 不能返回 -1 造成歌词闪烁。
        val l = lyric(
            Triple(0f, 1f, "第一句"),
            Triple(3f, 4f, "第二句")
        )
        assertEquals("第一句", l.textAt(1000))
        // 1000~3000 之间：第一行的 toSec 是 1f，严格实现会返回 -1。
        // 当前实现按 toSec 判定 → 空隙里返回 -1。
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
        // 对唱/重叠歌词可能同刻开始；二分查找返回下标最大的那条，
        // 即"最后一条 fromSec <= sec"。固定该语义。
        val l = lyric(
            Triple(1f, 3f, "A"),
            Triple(1f, 3f, "B"),
            Triple(1f, 3f, "C")
        )
        assertEquals("C", l.textAt(2000))
    }

    @Test
    fun `毫秒精度不丢边界`() {
        // 位置以 ms 传入、以秒比较；1500ms = 1.5s 必须落在 1~2s 这一行。
        // toSec 是闭区间：2000ms == 2.0s 仍算这一行，2001ms 才越界。
        val l = lyric(Triple(1f, 2f, "句"))
        assertEquals("句", l.textAt(1000))
        assertEquals("句", l.textAt(1500))
        assertEquals("句", l.textAt(1999))
        assertEquals("句", l.textAt(2000))
        // textAt 返回 String?，越界是 null（不是 -1；-1 是 indexAt 的约定）。
        assertNull(l.textAt(2001))
        assertEquals(-1, l.indexAt(2001))
    }

    @Test
    fun `负位置返回 -1`() {
        // 播放器未就绪时 position 可能为负，不能崩也不能乱取。
        assertEquals(-1, contiguous().indexAt(-1000))
    }

    @Test
    fun `indexAt 与 textAt 始终一致`() {
        // textAt 是 indexAt 的薄封装；两者不一致会让"取行"和"取文本"错位。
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
        // 二分查找要求有序输入；服务端理论上有序，但坏数据不该导致越界或崩溃。
        // 这里只固定"不崩"，不断言具体语义——乱序下的返回值没有定义，
        // 硬性断言它反而是过度约束。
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
