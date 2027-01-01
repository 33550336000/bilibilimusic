package com.tilixibiesi.bili

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [BiliAudioQuality.fallbackOrder] 的备选顺序：首选在最前，低于首选的从高到低降级，
 * 之后才是更高档；顺序错只表现为降级音质变差。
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

        val order = BiliAudioQuality.fallbackOrder(listOf(q64, q132, q192), q192)
        assertEquals(listOf(q192, q132, q64), order)
    }

    @Test
    fun `首选为 132 时先试 132 再降 64 再升 192`() {
        // 宁可降一档，也不越过用户选择去用更高码率。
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

        val order = BiliAudioQuality.fallbackOrder(listOf(q192, q192, q132), q192)
        assertEquals(listOf(q192, q132), order)
    }

    @Test
    fun `未知识别码排在已知档之后`() {

        val unknown = 99999
        val order = BiliAudioQuality.fallbackOrder(listOf(unknown, q192), q192)
        assertEquals(q192, order.first())
        assertTrue(order.contains(unknown))
    }

    @Test
    fun `preferredId 不认识时退回默认档的排序`() {
        // 失效的设置值按 DEFAULT（192k）语义排序。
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
