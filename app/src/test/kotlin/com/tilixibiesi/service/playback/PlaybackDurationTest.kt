package com.tilixibiesi.service.playback

import org.junit.Assert.assertEquals
import org.junit.Test

/** [PlaybackDuration.resolve]：元数据优先、容器探测次之，播放器时长超过已播位置过多时判为不可信。 */
class PlaybackDurationTest {

    @Test
    fun `容器探测时长优先于元数据与播放器`() {
        assertEquals(29205L, PlaybackDuration.resolve(playerMs = 4992, beanMs = 29205000, probedMs = 29205, positionMs = 1400))
    }

    @Test
    fun `无容器探测时使用元数据时长`() {
        assertEquals(29205000L, PlaybackDuration.resolve(playerMs = 4992, beanMs = 29205000, probedMs = 0, positionMs = 1400))
    }

    @Test
    fun `位置未超出时保留播放器时长`() {
        assertEquals(4992L, PlaybackDuration.resolve(playerMs = 4992, beanMs = 0, probedMs = 0, positionMs = 1400))
    }

    @Test
    fun `位置超出播放器时长过多时判为不可信`() {
        assertEquals(0L, PlaybackDuration.resolve(playerMs = 4992, beanMs = 0, probedMs = 0, positionMs = 7000))
    }

    @Test
    fun `全零返回零`() {
        assertEquals(0L, PlaybackDuration.resolve(playerMs = 0, beanMs = 0, probedMs = 0, positionMs = 0))
    }
}
