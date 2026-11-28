package com.taostudio.tapaccounting

import org.junit.Assert.assertEquals
import org.junit.Test

class OverlayCaptureSampleSizeTest {

    @Test
    fun `small screens are not downsampled`() {
        assertEquals(1, calculateScreenCaptureInSampleSize(720, 1280))
        assertEquals(1, calculateScreenCaptureInSampleSize(1080, 1920))
        assertEquals(1, calculateScreenCaptureInSampleSize(2048, 2048))
    }

    @Test
    fun `just over the max edge halves once`() {
        assertEquals(2, calculateScreenCaptureInSampleSize(2049, 1000))
    }

    @Test
    fun `common tall phone screens sample by the long edge`() {
        assertEquals(2, calculateScreenCaptureInSampleSize(1080, 2400))
        assertEquals(2, calculateScreenCaptureInSampleSize(1440, 3200))
        assertEquals(2, calculateScreenCaptureInSampleSize(2160, 3840))
    }

    @Test
    fun `very large screens keep stepping by powers of two`() {
        assertEquals(4, calculateScreenCaptureInSampleSize(8192, 8192))
        assertEquals(8, calculateScreenCaptureInSampleSize(16384, 16384))
    }

    @Test
    fun `invalid dimensions fall back to one`() {
        assertEquals(1, calculateScreenCaptureInSampleSize(0, 4000))
        assertEquals(1, calculateScreenCaptureInSampleSize(4000, 0))
        assertEquals(1, calculateScreenCaptureInSampleSize(-10, 4000))
        assertEquals(1, calculateScreenCaptureInSampleSize(4000, 4000, 0))
    }

    @Test
    fun `result is always a power of two within bounds`() {
        val sizes = listOf(1, 3, 1023, 4096, 5000, 12345, 100000)
        sizes.forEach { size ->
            val sample = calculateScreenCaptureInSampleSize(size, size)
            assertEquals(0, sample and (sample - 1))
            assertEquals(true, size / sample <= OverlayManager.SCREEN_CAPTURE_MAX_EDGE)
        }
    }
}
