package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliAudioQuality.fallbackOrder] 的排序测试。
 *
 * ### 为什么值得测
 * 这个函数决定"备选地址按什么顺序试"。它有两个容易写错、且**只表现为听感问题**的特性：
 * 1. 首选音质要在最前（用户设的 192k 得先试）；
 * 2. 低于首选音质的要**从高到低**降级（192 → 132 → 64），而不是反过来——
 *    反了会让"高音质不可用"直接掉到 64k，中间那档永远轮不到。
 * 顺序错了不会有任何报错，只会让降级播放听起来莫名其妙地差。
 */
class BiliAudioQualityTest {

    private val q64 = BiliAudioQuality.Q64.id    // 30216（rank 0）
    private val q132 = BiliAudioQuality.Q132.id  // 30232（rank 1）
    private val q192 = BiliAudioQuality.Q192.id  // 30280（rank 2）

    @Test
    fun `默认首选是 192k`() {
        assertEquals(BiliAudioQuality.Q192, BiliAudioQuality.DEFAULT)
    }

    @Test
    fun `首选音质排在最前`() {
        val order = BiliAudioQuality.fallbackOrder(listOf(q64, q132, q192), q192)
        assertEquals(q192, order.first())
    }

    @Test
    fun `低于首选音质的按从高到低降级`() {
        // 192 不可用时应该是 192 → 132 → 64，不能跳过 132 直接 64。
        val order = BiliAudioQuality.fallbackOrder(listOf(q64, q132, q192), q192)
        assertEquals(listOf(q192, q132, q64), order)
    }

    @Test
    fun `首选为 132 时先试 132 再降 64 再升 192`() {
        // 低于首选的先降序（132 → 64），之后才是比首选更高的（192）。
        // 这与原实现一致：宁可用低一档，也不越过用户选择去用更高码率。
        val order = BiliAudioQuality.fallbackOrder(listOf(q64, q132, q192), q132)
        assertEquals(listOf(q132, q64, q192), order)
    }

    @Test
    fun `首选为 64 时低档没有可降的`() {
        val order = BiliAudioQuality.fallbackOrder(listOf(q64, q132, q192), q64)
        assertEquals(listOf(q64, q132, q192), order)
    }

    @Test
    fun `只有一档时原样返回`() {
        assertEquals(listOf(q132), BiliAudioQuality.fallbackOrder(listOf(q132), q192))
    }

    @Test
    fun `空输入返回空`() {
        assertTrue(BiliAudioQuality.fallbackOrder(emptyList(), q192).isEmpty())
    }

    @Test
    fun `重复音质只出现一次`() {
        // playurl 偶尔会返回重复的 audio 条目，重复项不该占两次重试。
        val order = BiliAudioQuality.fallbackOrder(listOf(q192, q192, q132), q192)
        assertEquals(listOf(q192, q132), order)
    }

    @Test
    fun `未知识别码排在已知档之后`() {
        // 服务端可能新增音质 id。不认识的不能插到首选前面，
        // 否则用户设的 192k 就不是第一优先了。
        val unknown = 99999
        val order = BiliAudioQuality.fallbackOrder(listOf(unknown, q192), q192)
        assertEquals(q192, order.first())
        assertTrue(order.contains(unknown))
    }

    @Test
    fun `preferredId 不认识时退回默认档的排序`() {
        // 设置项里的旧值可能已失效；此时应按 DEFAULT（192k）的语义排序，而不是崩。
        val order = BiliAudioQuality.fallbackOrder(listOf(q64, q132, q192), 12345)
        assertEquals(q192, order.first())
    }

    @Test
    fun `fromId 与 fromSetting 的兜底`() {
        assertEquals(BiliAudioQuality.Q192, BiliAudioQuality.fromId(30280))
        assertEquals(null, BiliAudioQuality.fromId(1))
        assertEquals(BiliAudioQuality.DEFAULT, BiliAudioQuality.fromSetting(1))
        assertEquals(BiliAudioQuality.Q64, BiliAudioQuality.fromSetting(30216))
    }
}
