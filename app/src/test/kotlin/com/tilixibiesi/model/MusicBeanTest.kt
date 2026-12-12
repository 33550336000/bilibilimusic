package com.tilixibiesi.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [MusicBean] 的身份语义测试。
 *
 * ### 为什么值得测
 * 这个模型身兼两职，两条语义都很容易用错：
 *
 * 1. [MusicBean.equals] **只比 `musicName`**。这不是疏漏，而是"同一首歌"的定义：
 *    列表去重、`indexOf` 反查正在播放、歌单成员判定全靠它。若有人改成比较全部字段，
 *    `indexOf` 会全部落空——表现为"点了歌不高亮、封面空白"（和上一轮修的 bug 同类）。
 *
 * 2. [MusicBean.biliKey] 决定"用什么去缓存、去重、定位播放地址"。它必须**优先用 bvid**：
 *    `aid` 在部分接口里是 0，只认 aid 会让这类条目失去 B 站身份、退化成普通直链。
 *
 * 固定这两条语义，避免以后"顺手优化"改坏。
 */
class MusicBeanTest {

    // ---- equals / hashCode：只认 musicName ----

    @Test
    fun `同名同歌即使其它字段不同也相等`() {
        // 列表里同一条目会被不同路径反复构造（搜索结果 / 歌单 / 历史），
        // 只要 musicName 相同就必须能 indexOf 命中。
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
        // 这是"反查正在播放的那首"的实际用法，等式语义错了它就返回 -1。
        val list = listOf(MusicBean("A", ""), MusicBean("B", ""), MusicBean("C", ""))
        assertEquals(1, list.indexOf(MusicBean("B", "")))
    }

    @Test
    fun `可变字段不参与相等判定`() {
        // isPlaying / localPath / isDownloaded 都是运行期状态，
        // 若参与 equals，列表每刷一次状态就会"整表都变"，导致 diff 失效。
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
        // 接口偶尔给空串而不是 null，必须当作"没有"处理。
        val bean = MusicBean("歌", "").apply { bvid = ""; aid = 123L }
        assertEquals("av123", bean.biliKey)
    }

    @Test
    fun `bvid 与 aid 都有时优先 bvid`() {
        // bvid 是更稳定的标识（aid 在部分接口里缺失）。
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
        // 本地音乐不该被误判成 B 站条目，否则会走去解析音频地址。
        val local = MusicBean("本地歌", "url")
        assertNull(local.biliKey)
    }

    // ---- isBilibili 与 biliKey 的关系 ----

    @Test
    fun `isBilibili 与 biliKey 是两个独立信号`() {
        // 起播链路同时检查二者（`bean.isBilibili && biliKey != null`），
        // 任一缺失都退化成直链播放。这里固定它们的独立性，防止以后合并判断。
        val flaggedNoKey = MusicBean("歌", "").apply { isBilibili = true }
        assertTrue(flaggedNoKey.isBilibili)
        assertNull(flaggedNoKey.biliKey)

        val keyedNoFlag = MusicBean("歌", "").apply { bvid = "BV1" }
        assertFalse(keyedNoFlag.isBilibili)
        assertEquals("BV1", keyedNoFlag.biliKey)
    }

    @Test
    fun `默认构造的状态是干净的`() {
        // 默认值决定"新条目第一次出现时"的行为，尤其是 isPlaying=false
        //（否则一加载列表就有条目被误高亮）。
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
