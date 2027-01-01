package com.tilixibiesi.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MusicBean] 身份语义：[MusicBean.equals] 只比 `musicName`（列表去重、`indexOf` 反查
 * 正在播放、歌单成员判定均依赖它）；[MusicBean.biliKey] 优先 bvid、其次 aid，
 * 决定缓存/去重/播放地址定位；`isBilibili` 与 `biliKey` 是独立信号。
 */
class MusicBeanTest {

    // ---- equals / hashCode：只认 musicName ----

    @Test
    fun `同名同歌即使其它字段不同也相等`() {
        // 不同路径构造的同名条目须能 indexOf 命中。
        val a = MusicBean("歌", "url1").apply { isBilibili = true; bvid = "BV1" }
        val b = MusicBean("歌", "url2").apply { author = "别人"; duration = 300 }
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }

    @Test
    fun `名字不同就不相等`() {
        assertNotEquals(MusicBean("A", ""), MusicBean("B", ""))
    }

    @Test
    fun `与非 MusicBean 类型不相等`() {
        assertFalse(MusicBean("A", "").equals("A"))
        assertFalse(MusicBean("A", "").equals(null))
    }

    @Test
    fun `能在列表里 indexOf 命中同名条目`() {

        val list = listOf(MusicBean("A", ""), MusicBean("B", ""), MusicBean("C", ""))
        assertEquals(1, list.indexOf(MusicBean("B", "")))
    }

    @Test
    fun `可变字段不参与相等判定`() {
        // 运行期状态不参与 equals，避免列表刷新时 diff 失效。
        val a = MusicBean("歌", "")
        val b = MusicBean("歌", "")
        a.isPlaying = true
        b.isPlaying = false
        a.localPath = "/x"
        b.localPath = null
        a.isDownloaded = true
        b.isDownloaded = false
        assertEquals(a, b)
    }

    // ---- biliKey：bvid 优先，其次 aid ----

    @Test
    fun `有 bvid 时用 bvid`() {
        assertEquals("BV1Y9iZYUE6y", MusicBean("歌", "").apply { bvid = "BV1Y9iZYUE6y" }.biliKey)
    }

    @Test
    fun `bvid 为空串时退到 aid`() {

        val bean = MusicBean("歌", "").apply { bvid = ""; aid = 123L }
        assertEquals("av123", bean.biliKey)
    }

    @Test
    fun `bvid 与 aid 都有时优先 bvid`() {

        val bean = MusicBean("歌", "").apply { bvid = "BV1x"; aid = 456L }
        assertEquals("BV1x", bean.biliKey)
    }

    @Test
    fun `都没有时返回 null`() {
        assertNull(MusicBean("歌", "").biliKey)
        assertNull(MusicBean("歌", "").apply { bvid = ""; aid = 0L }.biliKey)
        assertNull(MusicBean("歌", "").apply { bvid = null; aid = -1L }.biliKey)
    }

    @Test
    fun `普通歌曲没有 biliKey`() {
        // 本地音乐没有 biliKey，不走 B 站地址解析。
        val local = MusicBean("本地歌", "url")
        assertNull(local.biliKey)
    }

    // ---- isBilibili 与 biliKey 的关系 ----

    @Test
    fun `isBilibili 与 biliKey 是两个独立信号`() {
        // 起播链路同时检查二者，任一缺失退化为直链播放。
        val flaggedNoKey = MusicBean("歌", "").apply { isBilibili = true }
        assertTrue(flaggedNoKey.isBilibili)
        assertNull(flaggedNoKey.biliKey)

        val keyedNoFlag = MusicBean("歌", "").apply { bvid = "BV1" }
        assertFalse(keyedNoFlag.isBilibili)
        assertEquals("BV1", keyedNoFlag.biliKey)
    }

    @Test
    fun `默认构造的状态是干净的`() {
        // 默认 isPlaying=false，避免加载列表时误高亮。
        val bean = MusicBean("歌", "url")
        assertFalse(bean.isPlaying)
        assertFalse(bean.isDownloaded)
        assertFalse(bean.isBilibili)
        assertNull(bean.localPath)
        assertNull(bean.author)
        assertNull(bean.coverUrl)
        assertEquals(0, bean.duration)
    }
}
