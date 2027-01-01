package com.tilixibiesi.util

import org.junit.Assert.assertEquals
import org.junit.Test

class TimeFormatUtilsTest {

    @Test
    fun formatPlaybackTime_formatsMinutesAndSeconds() {
        assertEquals("00:00", TimeFormatUtils.formatPlaybackTime(0))
        assertEquals("00:00", TimeFormatUtils.formatPlaybackTime(999))
        assertEquals("00:01", TimeFormatUtils.formatPlaybackTime(1000))
        assertEquals("00:59", TimeFormatUtils.formatPlaybackTime(59_000))
        assertEquals("01:00", TimeFormatUtils.formatPlaybackTime(60_000))
        assertEquals("59:59", TimeFormatUtils.formatPlaybackTime(3_599_000))
        assertEquals("60:00", TimeFormatUtils.formatPlaybackTime(3_600_000))
    }

    @Test
    fun formatPlaybackTime_clampsNegativeValuesToZero() {
        assertEquals("00:00", TimeFormatUtils.formatPlaybackTime(-1))
        assertEquals("00:00", TimeFormatUtils.formatPlaybackTime(-60_000))
    }
}
