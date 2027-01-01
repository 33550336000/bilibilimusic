package com.tilixibiesi.service.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

import java.util.Random

/**
 * [PlayQueue] 的推进下标选择：手动上/下一首走 [PlayQueue.sequentialTarget]，
 * 随机自然推进走 [PlayQueue.randomTarget]，两者互不混用。
 */
class PlayQueueTest {

    @Test
    fun `顺序推进按当前下标前后移动`() {
        assertEquals(2, PlayQueue.sequentialTarget(currentIndex = 1, delta = 1, size = 3))
        assertEquals(0, PlayQueue.sequentialTarget(currentIndex = 1, delta = -1, size = 3))
    }

    @Test
    fun `顺序推进越界返回 null 交由调用方衔接下一取值域`() {
        assertNull(PlayQueue.sequentialTarget(currentIndex = 2, delta = 1, size = 3))
        assertNull(PlayQueue.sequentialTarget(currentIndex = 0, delta = -1, size = 3))
        assertNull(PlayQueue.sequentialTarget(currentIndex = -1, delta = 1, size = 0))
    }

    @Test
    fun `当前下标缺失时顺序推进落到首尾`() {
        assertEquals(0, PlayQueue.sequentialTarget(currentIndex = -1, delta = 1, size = 3))
        assertEquals(2, PlayQueue.sequentialTarget(currentIndex = -1, delta = -1, size = 3))
    }

    @Test
    fun `随机推进在列表内且避开当前曲目`() {
        val random = Random(0)
        repeat(20) {
            val target = PlayQueue.randomTarget(
                size = 3,
                currentIndex = 1,
                avoidCurrent = true,
                random = random
            )
            assertNotEquals(1, target)
            assertTrue(target in 0 until 3)
        }
    }

    @Test
    fun `随机推进只有一首时只能返回该曲`() {
        assertEquals(0, PlayQueue.randomTarget(size = 1, currentIndex = 0, avoidCurrent = true, random = Random(0)))
    }

    @Test
    fun `空列表随机推进返回 -1`() {
        assertEquals(-1, PlayQueue.randomTarget(size = 0, currentIndex = -1, avoidCurrent = false, random = Random(0)))
    }
}
