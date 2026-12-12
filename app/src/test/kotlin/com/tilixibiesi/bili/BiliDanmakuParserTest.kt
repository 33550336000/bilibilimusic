package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliDanmakuParser] 的弹幕解析测试。
 *
 * ### 为什么值得测
 * 它是纯文本解析，参数来自服务端拼成的一条逗号分隔串（`p="时间,模式,字号,颜色,..."`）。
 * 这类解析的失败模式全是**静默的**：
 * - 时间解析失败 → 整个 `<d>` 被跳过，表现为"这条弹幕不见了"；
 * - 字号/颜色字段缺失 → 落到默认值，看起来"还能用"但其实配色全错；
 * - XML 转义没处理 → 弹幕里出现 `&amp;lt;` 这种原文，或反过来被当成标签吞掉。
 *
 * 另一个重点是**容错**：B 站弹幕文件里混着各种畸形条目（时间负值、字段不足、
 * 全空白文本），一条坏的不能拖垮整份文件——否则整段视频一条弹幕都不显示。
 */
class BiliDanmakuParserTest {

    /** 拼一条最简 `<d>` 标签。p 里依次是 时间、模式、字号、颜色，后面字段这里不关心。 */
    private fun d(p: String, text: String) = """<d p="$p">$text</d>"""

    private fun p(time: String, mode: String = "1", size: String = "25", color: String = "16777215") =
        "$time,$mode,$size,$color,0,0,0,0,0,0,0,0"

    @Test
    fun `解析单条弹幕的基本字段`() {
        val xml = d(p("1.50", "1", "25", "16777215"), "你好")
        val list = BiliDanmakuParser.parse(xml)
        assertEquals(1, list.size)
        val item = list[0]
        assertEquals(1500L, item.timeMs)
        assertEquals(1, item.mode)
        assertEquals(25, item.fontSize)
        assertEquals(0xFFFFFF, item.color)
        assertEquals("你好", item.text)
    }

    @Test
    fun `时间从秒转成毫秒`() {
        // 时间字段是秒（带小数），模型里统一用毫秒。
        assertEquals(2500L, BiliDanmakuParser.parse(d(p("2.5"), "x"))[0].timeMs)
        assertEquals(0L, BiliDanmakuParser.parse(d(p("0"), "x"))[0].timeMs)
    }

    @Test
    fun `负时间被丢弃`() {
        // 负时间在渲染时会被当成"立刻出现"，属于坏数据，直接跳过。
        assertTrue(BiliDanmakuParser.parse(d(p("-1"), "x")).isEmpty())
    }

    @Test
    fun `时间字段非法时丢弃该条但不影响其它条`() {
        val xml = d(p("abc"), "坏") + d(p("1.0"), "好")
        val list = BiliDanmakuParser.parse(xml)
        assertEquals(1, list.size)
        assertEquals("好", list[0].text)
    }

    @Test
    fun `字段不足时用默认值而不是丢弃`() {
        // 只有时间一个字段：模式/字号/颜色全走默认，弹幕仍然可用。
        val list = BiliDanmakuParser.parse(d("3.0", "只有时间"))
        assertEquals(1, list.size)
        assertEquals(3000L, list[0].timeMs)
        assertEquals(1, list[0].mode)
        assertEquals(25, list[0].fontSize)
        assertEquals(0xFFFFFF, list[0].color)
    }

    @Test
    fun `字号被夹在合理区间`() {
        // 服务端偶尔给离谱的字号；不夹会让弹幕糊满整屏或小到看不见。
        assertEquals(10, BiliDanmakuParser.parse(d(p("1", size = "1"), "x"))[0].fontSize)
        assertEquals(60, BiliDanmakuParser.parse(d(p("1", size = "999"), "x"))[0].fontSize)
        assertEquals(30, BiliDanmakuParser.parse(d(p("1", size = "30"), "x"))[0].fontSize)
    }

    @Test
    fun `负颜色值被裁到 24 位`() {
        // 服务端用 -1 表示默认白色；`and 0xFFFFFF` 会把它裁成 0xFFFFFF。
        assertEquals(0xFFFFFF, BiliDanmakuParser.parse(d(p("1", color = "-1"), "x"))[0].color)
    }

    @Test
    fun `十六进制字符串颜色解析失败时落默认值`() {
        // 字段用 toIntOrNull 按**十进制**解析，`0xFF123456` 解析失败 → 落默认白色。
        // 固定这个行为：既不是崩溃，也不是误算出别的颜色。
        assertEquals(
            BiliDanmakuParser.parse(d(p("1"), "x"))[0].color,
            BiliDanmakuParser.parse(d(p("1", color = "0xFF123456"), "x"))[0].color
        )
    }

    @Test
    fun `正常颜色值原样保留`() {
        assertEquals(0xFF0000, BiliDanmakuParser.parse(d(p("1", color = "16711680"), "x"))[0].color)
        assertEquals(0x00FF00, BiliDanmakuParser.parse(d(p("1", color = "65280"), "x"))[0].color)
    }

    @Test
    fun `全空白文本被丢弃`() {
        // 空白弹幕渲染出来就是一条看不见的横条，没有意义。
        assertTrue(BiliDanmakuParser.parse(d(p("1"), "   ")).isEmpty())
        assertTrue(BiliDanmakuParser.parse(d(p("1"), "")).isEmpty())
    }

    @Test
    fun `结果按时间排序`() {
        // 输入顺序不保证是时间序；渲染层依赖有序。
        val xml = d(p("3.0"), "三") + d(p("1.0"), "一") + d(p("2.0"), "二")
        val list = BiliDanmakuParser.parse(xml)
        assertEquals(listOf("一", "二", "三"), list.map { it.text })
    }

    @Test
    fun `同时间弹幕保持相对顺序稳定`() {
        // sortBy 是稳定排序；同时间的多条不该被打乱。
        val xml = d(p("1.0"), "A") + d(p("1.0"), "B") + d(p("1.0"), "C")
        assertEquals(listOf("A", "B", "C"), BiliDanmakuParser.parse(xml).map { it.text })
    }

    // ---- XML 转义 ----

    @Test
    fun `常见 XML 实体被还原`() {
        val xml = d(p("1"), "a&amp;b&lt;c&gt;d&quot;e&apos;f")
        assertEquals("""a&b<c>d"e'f""", BiliDanmakuParser.parse(xml)[0].text)
    }

    @Test
    fun `数字实体被还原`() {
        assertEquals("A", BiliDanmakuParser.parse(d(p("1"), "&#65;"))[0].text)
    }

    @Test
    fun `nbsp 还原成空格`() {
        assertEquals("a b", BiliDanmakuParser.parse(d(p("1"), "a&nbsp;b"))[0].text)
    }

    @Test
    fun `未识别的实体原样保留`() {
        // 宁可显示原文，也不能把内容吞掉。
        assertEquals("&unknown;", BiliDanmakuParser.parse(d(p("1"), "&unknown;"))[0].text)
    }

    @Test
    fun `不完整的实体原样保留`() {
        // 缺少分号：不该丢内容。
        assertEquals("a&b", BiliDanmakuParser.parse(d(p("1"), "a&b"))[0].text)
    }

    @Test
    fun `文本里的尖括号被当标签内容而非结构`() {
        // 转义过的尖括号必须还原成字符，而不是被正则当成新的 <d> 标签。
        assertEquals("<d>", BiliDanmakuParser.parse(d(p("1"), "&lt;d&gt;"))[0].text)
    }

    // ---- 健壮性 ----

    @Test
    fun `空输入返回空列表`() {
        assertTrue(BiliDanmakuParser.parse("").isEmpty())
    }

    @Test
    fun `无 d 标签的 xml 返回空列表`() {
        assertTrue(BiliDanmakuParser.parse("<i><chatserver>x</chatserver></i>").isEmpty())
    }

    @Test
    fun `p 属性带空格也能解析`() {
        // 服务端拼串时空格位置不固定，正则已容忍两侧空白。
        val xml = """<d p = "1.0,1,25,16777215" >x</d>"""
        assertEquals(1, BiliDanmakuParser.parse(xml).size)
    }

    @Test
    fun `多条弹幕混合畸形条目时只保留合法项`() {
        val xml = buildString {
            append(d(p("1.0"), "好一"))
            append(d(p("bad"), "坏"))
            append(d(p("-5"), "负"))
            append(d(p("2.0"), "   "))
            append(d(p("3.0"), "好二"))
        }
        val list = BiliDanmakuParser.parse(xml)
        assertEquals(listOf("好一", "好二"), list.map { it.text })
    }
}
