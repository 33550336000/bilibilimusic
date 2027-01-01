package com.tilixibiesi.data

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * [JsonExt] 的读取口径：显式 `JSONObject.NULL` 与缺失统一按缺失处理，
 * 屏蔽 JSON-java 与 Android `org.json` 的 `optString` 差异；
 * `objects()` 跳过非对象，`requireObjects()` 惰性抛异常供调用方留 .bad 备份。
 */
class JsonExtTest {

    private fun expectJsonException(message: String, block: () -> Any?) {
        try {
            @Suppress("RETURN_VALUE_NOT_USED")
            block()
            fail(message)
        } catch (_: JSONException) {

        }
    }

    @Test
    fun `str 缺键返回空串`() {
        val obj = JSONObject()
        assertEquals("", obj.str("missing"))
        assertEquals("", JSONObject("""{"a":""}""").str("a"))
    }

    @Test
    fun `str 把 JSON null 当缺失处理`() {
        // 显式 null 按缺失处理，避免 Android org.json 读成字符串 "null"。
        val built = JSONObject().put("n", JSONObject.NULL)
        assertEquals("", built.str("n"))
        assertEquals("", JSONObject("""{"n":null}""").str("n"))
    }

    @Test
    fun `str 把数字和布尔按 toString 转换`() {
        val obj = JSONObject("""{"n":123,"b":true,"s":"文本"}""")
        assertEquals("123", obj.str("n"))
        assertEquals("true", obj.str("b"))
        assertEquals("文本", obj.str("s"))
    }

    @Test
    fun `strOrNull 缺键 JSON null 空串都返回 null`() {
        val obj = JSONObject("""{"empty":"","n":null,"value":"abc","blank":" "}""")
        assertNull(obj.strOrNull("missing"))
        assertNull(obj.strOrNull("n"))
        assertNull(obj.strOrNull("empty"))
        assertEquals("abc", obj.strOrNull("value"))
        // 只判空串、不 trim：纯空格保留。
        assertEquals(" ", obj.strOrNull("blank"))
    }

    @Test
    fun `strOrNull 在手工构造的 JSONObject_NULL 上同样返回 null`() {
        val obj = JSONObject().put("n", JSONObject.NULL)
        assertNull(obj.strOrNull("n"))
    }

    @Test
    fun `obj 只在值是对象时返回`() {
        val obj = JSONObject("""{"o":{"a":1},"s":"x","arr":[],"n":null}""")
        val child = obj.obj("o")
        assertNotNull(child)
        assertEquals(1, child?.optInt("a") ?: -1)
        assertNull(obj.obj("missing"))
        assertNull(obj.obj("s"))
        assertNull(obj.obj("arr"))
        assertNull(obj.obj("n"))
    }

    @Test
    fun `arr 只在值是数组时返回`() {
        val obj = JSONObject("""{"a":[1,2],"e":[],"o":{},"s":"x","n":null}""")
        assertEquals(2, obj.arr("a")?.length() ?: -1)
        val empty = obj.arr("e")
        assertNotNull(empty)
        assertEquals(0, empty?.length() ?: -1)
        assertNull(obj.arr("missing"))
        assertNull(obj.arr("o"))
        assertNull(obj.arr("s"))
        assertNull(obj.arr("n"))
    }

    @Test
    fun `objects 跳过标量 null 与嵌套数组元素`() {
        val arr = JSONArray("""[{"k":"one"},2,"x",null,[1,2],{"k":"two"}]""")
        assertEquals(listOf("one", "two"), arr.objects().map { it.str("k") }.toList())
    }

    @Test
    fun `objects 对空数组返回空序列`() {
        assertEquals(0, JSONArray().objects().count())
        assertEquals(0, JSONArray("[]").objects().count())
    }

    @Test
    fun `objects 保留对象元素的原始顺序`() {
        val arr = JSONArray()
            .put(JSONObject().put("k", "第一"))
            .put(JSONObject().put("k", "第二"))
            .put(JSONObject().put("k", "第三"))
        assertEquals(listOf("第一", "第二", "第三"), arr.objects().map { it.str("k") }.toList())
    }

    @Test
    fun `requireObjects 与 objects 对纯对象数组结果一致`() {
        val arr = JSONArray("""[{"k":"one"},{"k":"two"}]""")
        assertEquals(listOf("one", "two"), arr.requireObjects().map { it.str("k") }.toList())
        assertEquals(arr.objects().map { it.str("k") }.toList(), arr.requireObjects().map { it.str("k") }.toList())
        assertEquals(0, JSONArray().requireObjects().count())
    }

    @Test
    fun `requireObjects 遇到非对象元素抛 JSONException`() {
        // 抛异常供调用方识别坏文件并留 .bad 备份，不静默跳过。
        expectJsonException("非对象元素应当抛 JSONException") {
            JSONArray("""[{"k":"one"},2]""").requireObjects().toList()
        }
        expectJsonException("标量数组应当抛 JSONException") {
            JSONArray("[1]").requireObjects().toList()
        }
    }

    @Test
    fun `requireObjects 是惰性的且坏元素之前已产出的条目可见`() {
        // 惰性产出：坏元素之前已解析的条目由 loadMusicList 保留。
        val iterator = JSONArray("""[{"k":"one"},123]""").requireObjects().iterator()
        assertTrue(iterator.hasNext())
        assertEquals("one", iterator.next().str("k"))
        expectJsonException("下一个元素是非对象，应当抛 JSONException") {
            iterator.next()
        }
    }

    @Test
    fun `str 与 optString 对缺失键结果一致`() {

        val obj = JSONObject("""{"s":"abc","n":7}""")
        assertEquals(obj.optString("missing", ""), obj.str("missing"))
        assertEquals(obj.optString("s", ""), obj.str("s"))
        assertEquals(obj.optString("n", ""), obj.str("n"))
        assertFalse(obj.str("s").isEmpty())
    }
}
