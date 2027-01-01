package com.tilixibiesi.data

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaybackDetails] 时长统计落盘格式：忽略非数字字段、小数截断为整秒、
 * 序列化与解析对称；非法 JSON、重复键、非对象顶层抛异常，由调用方 runCatching 兜住。
 * 纯 JVM 测试依赖 `org.json:json` 提供真实实现。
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
        // 单个非数字字段不影响其它条目。
        val json = """{"歌A":120,"坏字段":"abc","另一个":true}"""
        val result = PlaybackDetails.parse(json)
        assertEquals(1, result.size)
        assertEquals(120L, result["歌A"])
    }

    @Test
    fun `小数被截断为整数秒`() {

        val json = """{"歌A":120.7}"""
        assertEquals(120L, PlaybackDetails.parse(json)["歌A"])
    }

    @Test
    fun `序列化后能原样解析回来`() {

        val original = mapOf("歌A" to 120L, "歌B" to 0L, "歌C" to 3600L)
        val text = PlaybackDetails.toJson(original)
        val parsed = PlaybackDetails.parse(text)
        assertEquals(original, parsed)
    }

    @Test
    fun `序列化保留中文与特殊字符的名字`() {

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
        // 0 秒是合法值，须保留。
        val original = mapOf("歌A" to 0L)
        assertEquals(original, PlaybackDetails.parse(PlaybackDetails.toJson(original)))
    }

    @Test
    fun `大数值不溢出`() {

        val big = 9_000_000_000L
        val original = mapOf("歌A" to big)
        assertEquals(original, PlaybackDetails.parse(PlaybackDetails.toJson(original)))
    }

    @Test(expected = org.json.JSONException::class)
    fun `非法 json 抛出 JSONException`() {
        // 解析失败抛 JSONException，由 PlaybackStatsWriter 的 runCatching 兜住。
        PlaybackDetails.parse("not json")
    }

    @Test
    fun `重复键抛异常而不是静默取一个`() {
        // 重复键抛 JSONException，由调用方按坏文件处理，不静默累加。
        try {
            PlaybackDetails.parse("""{"歌A":1,"歌A":2}""")
            org.junit.Assert.fail("应当抛 JSONException")
        } catch (_: org.json.JSONException) {

        }
    }

    @Test
    fun `顶层是数组时抛异常`() {
        // 顶层必须是对象，否则按坏文件抛异常。
        try {
            PlaybackDetails.parse("[1,2,3]")
            org.junit.Assert.fail("应当抛 JSONException")
        } catch (_: org.json.JSONException) {

        }
    }
}
