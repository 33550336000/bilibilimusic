package com.tilixibiesi.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaybackDetails] 的解析/序列化测试。
 *
 * ### 为什么值得测
 * 这是**播放时长统计**的落盘格式。它出错的后果不是崩溃，而是**静默丢数据**：
 * - 解析太严格 → 用户手改过、或被旧版本写坏的 json 直接让当天统计清零；
 * - 解析太宽松 → 把非数字字段也算进去，统计虚高；
 * - 序列化与解析不对称 → 写进去的天数读不回来。
 *
 * 注意 `org.json` 在 `android.jar` 里是 `Stub!` 空壳，纯 JVM 测试靠
 * `testImplementation("org.json:json")` 提供真实实现（见 build.gradle.kts 的注释）。
 */
class PlaybackDetailsTest {

    @Test
    fun `解析正常的名字到秒数映射`() {
        val json = """{"歌A":120,"歌B":60}"""
        val result = PlaybackDetails.parse(json)
        assertEquals(2, result.size)
        assertEquals(120L, result["歌A"])
        assertEquals(60L, result["歌B"])
    }

    @Test
    fun `解析空对象`() {
        assertTrue(PlaybackDetails.parse("{}").isEmpty())
    }

    @Test
    fun `忽略非数字字段`() {
        // 用户手改或旧版本可能写进字符串/布尔；不能让一个坏字段拖垮整份统计。
        val json = """{"歌A":120,"坏字段":"abc","另一个":true}"""
        val result = PlaybackDetails.parse(json)
        assertEquals(1, result.size)
        assertEquals(120L, result["歌A"])
    }

    @Test
    fun `小数被截断为整数秒`() {
        // 统计只记整秒，小数不能导致解析失败。
        val json = """{"歌A":120.7}"""
        assertEquals(120L, PlaybackDetails.parse(json)["歌A"])
    }

    @Test
    fun `序列化后能原样解析回来`() {
        // 写入与读取必须对称，否则"今天播了多久"重启就丢。
        val original = mapOf("歌A" to 120L, "歌B" to 0L, "歌C" to 3600L)
        val text = PlaybackDetails.toJson(original)
        val parsed = PlaybackDetails.parse(text)
        assertEquals(original, parsed)
    }

    @Test
    fun `序列化保留中文与特殊字符的名字`() {
        // B 站标题里有大量特殊字符，键名必须原样往返。
        val original = mapOf(
            "初音ミク" to 10L,
            "死别" to 20L,
            "a/b:c" to 30L,
            "带 空格" to 40L
        )
        assertEquals(original, PlaybackDetails.parse(PlaybackDetails.toJson(original)))
    }

    @Test
    fun `序列化空 map 得到空对象`() {
        val text = PlaybackDetails.toJson(emptyMap())
        assertEquals(0, JSONObject(text).length())
        assertTrue(PlaybackDetails.parse(text).isEmpty())
    }

    @Test
    fun `零值秒数被保留`() {
        // 0 秒是合法值（刚点开就切歌），不能因为"看起来是默认值"就丢掉。
        val original = mapOf("歌A" to 0L)
        assertEquals(original, PlaybackDetails.parse(PlaybackDetails.toJson(original)))
    }

    @Test
    fun `大数值不溢出`() {
        // 长期累计可能很大（秒）。这里确认 Long 边界附近仍能往返。
        val big = 9_000_000_000L // 约 285 年
        val original = mapOf("歌A" to big)
        assertEquals(original, PlaybackDetails.parse(PlaybackDetails.toJson(original)))
    }

    @Test(expected = org.json.JSONException::class)
    fun `非法 json 抛出 JSONException`() {
        // 约定是"解析失败由调用方兜住"（PlaybackStatsWriter 里 runCatching），
        // 而不是在这里静默返回空 map —— 那样调用方无从区分"没有记录"和"文件坏了"。
        PlaybackDetails.parse("not json")
    }

    @Test
    fun `重复键抛异常而不是静默取一个`() {
        // 实测（org.json 20260814）：重复键直接抛 JSONException，**不是**取后者。
        // 这一点很重要：解析失败会被 PlaybackStatsWriter 的 runCatching 兜住，
        // 于是"文件被写坏"表现为当次统计退回基线，而不是悄悄按错误的值累加。
        // 固定这个行为，避免以后换 json 实现时口径无提示地变了。
        try {
            PlaybackDetails.parse("""{"歌A":1,"歌A":2}""")
            org.junit.Assert.fail("应当抛 JSONException")
        } catch (_: org.json.JSONException) {
            // 预期
        }
    }

    @Test
    fun `顶层是数组时抛异常`() {
        // 顶层必须是对象；数组说明文件被写坏或不是这份格式。
        try {
            PlaybackDetails.parse("[1,2,3]")
            org.junit.Assert.fail("应当抛 JSONException")
        } catch (_: org.json.JSONException) {
            // 预期
        }
    }
}
