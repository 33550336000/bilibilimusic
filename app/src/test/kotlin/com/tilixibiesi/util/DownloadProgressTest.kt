package com.tilixibiesi.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadProgressTest {

    @Test
    fun percent_isMonotonicAndClamped() {
        assertEquals(0, DownloadProgress.percent(0, 1000, -1))
        assertEquals(50, DownloadProgress.percent(500, 1000, 0))
        // 服务端内容长度对不上时不允许进度条倒退
        assertEquals(50, DownloadProgress.percent(100, 1000, 50))
        assertEquals(100, DownloadProgress.percent(1500, 1000, 50))
    }

    @Test
    fun percent_supportsUnknownLengthAndSegment() {
        // 长度未知也能平滑推进，且 64MB 周期内不倒退
        val step1 = DownloadProgress.percent(16L * 1024 * 1024, -1, -1)
        val step2 = DownloadProgress.percent(32L * 1024 * 1024, -1, step1)
        assertTrue(step2 > step1)

        // 分段进度：视频占 0~40，音频占 40~80
        assertEquals(20, DownloadProgress.percent(500, 1000, -1, 0, 40))
        assertEquals(60, DownloadProgress.percent(500, 1000, 20, 40, 80))
    }

    @Test
    fun shouldEmit_throttlesAndAlwaysEmitsCompletion() {
        assertTrue(DownloadProgress.shouldEmit(10, 0, 1000, 0))
        assertFalse(DownloadProgress.shouldEmit(11, 10, 1100, 1000))
        assertTrue(DownloadProgress.shouldEmit(12, 10, 1300, 1000))
        // 到 100% 时不受节流限制，保证通知栏最终停在满进度
        assertTrue(DownloadProgress.shouldEmit(100, 99, 1100, 1000))
        assertFalse(DownloadProgress.shouldEmit(50, 50, 2000, 1000))
    }
}
