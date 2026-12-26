package com.tilixibiesi.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * `org.json` 的轻量读取扩展，用来收敛数据文件解析里重复的"缺字段 / 空串 / 非对象元素"处理。
 *
 * 这里只做读取规范化，不改变任何既有 JSON 字段名或写入格式。
 *
 * ### 为什么显式处理 `JSONObject.NULL`
 * 两套 `org.json` 对显式 `null` 字段的行为并不一致：Android 运行时里的 `optString(key, "")`
 * 会把 `NULL` 哨兵强转成字符串 `"null"`，而测试类路径上的 JSON-java 把它当缺失返回默认值。
 * 同一个磁盘文件在两处解析出不同名字是不可接受的，所以 [str] / [strOrNull] 都先判断
 * [JSONObject.NULL]，统一按"缺失"处理，行为确定且与 Android 真机现有数据（写入侧从不写
 * 显式 null，空值一律写成 `""`）完全兼容。
 */

/** 读取字符串字段：缺键、JSON null 或值为 null 时返回空串；数字/布尔按 `toString()` 转换。 */
fun JSONObject.str(key: String): String {
    val value = opt(key) ?: return ""
    // 两套实现解析显式 null 都得到 NULL 哨兵；用 equals 比较，兼容不同实现的哨兵语义。
    if (value == JSONObject.NULL) return ""
    return value.toString()
}

/** 读取可空字符串字段：缺键、JSON null 或空串都返回 null。 */
fun JSONObject.strOrNull(key: String): String? = str(key).ifEmpty { null }

/** 读取子对象：缺键、JSON null 或不是对象时返回 null。 */
fun JSONObject.obj(key: String): JSONObject? = optJSONObject(key)

/** 读取子数组：缺键、JSON null 或不是数组时返回 null。 */
fun JSONObject.arr(key: String): JSONArray? = optJSONArray(key)

/**
 * 宽松遍历数组里的对象元素：标量、嵌套数组、JSON null 元素直接跳过，不抛异常。
 *
 * 适用于"能读多少算多少"的容错路径。注意 [DataFileUtils] 的歌曲列表/歌单读盘**不能**用它：
 * 那里约定坏元素必须让整份文件判为损坏并留 `.bad` 备份，应改用 [requireObjects]。
 */
fun JSONArray.objects(): Sequence<JSONObject> {
    val self = this
    return sequence {
        for (i in 0 until self.length()) {
            val item = self.optJSONObject(i)
            if (item != null) yield(item)
        }
    }
}

/**
 * 严格遍历数组里的对象元素：与 `getJSONObject(i)` 语义一致，遇到非对象元素就抛
 * `JSONException`，由调用方决定是否备份损坏文件。
 *
 * 与直接写 `for (i in 0 until arr.length())` 循环相比，这里只做遍历收敛；序列是惰性的，
 * 异常发生在读到坏元素的那一刻，调用方已解析出的前置条目会保留，与旧循环的增量行为一致。
 */
fun JSONArray.requireObjects(): Sequence<JSONObject> {
    val self = this
    return sequence {
        for (i in 0 until self.length()) {
            yield(self.getJSONObject(i))
        }
    }
}
