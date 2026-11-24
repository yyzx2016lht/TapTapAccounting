package com.taostudio.tapaccounting.capture.notify

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拆分流程的纯常量与 chip 可见性锁定：
 * 图片拆单 60 秒超时口径、退款永不拆分、普通收支拆分后才露选图。
 */
class BubbleSplitFlowControllerTest {

    @Test
    fun `image split keeps its sixty second timeout and outer guard exceeds it`() {
        assertEquals(60_000L, IMAGE_SPLIT_TIMEOUT_MS)
        assertTrue(IMAGE_SPLIT_OUTER_GUARD_MS > IMAGE_SPLIT_TIMEOUT_MS)
        assertEquals(70_000L, IMAGE_SPLIT_OUTER_GUARD_MS)
    }

    @Test
    fun `classify busy timeout gives text split 45s and plain classify 25s`() {
        assertEquals(AI_TIMEOUT_MS, classifyBusyTimeoutMs(splitEnabled = false))
        assertEquals(25_000L, classifyBusyTimeoutMs(splitEnabled = false))
        assertEquals(TEXT_SPLIT_TIMEOUT_MS, classifyBusyTimeoutMs(splitEnabled = true))
        assertEquals(45_000L, classifyBusyTimeoutMs(splitEnabled = true))
    }

    @Test
    fun `refund card never offers split or image`() {
        val chips = splitRowVisibility(isRefund = true, splitEnabled = true)

        assertFalse(chips.showSplit)
        assertFalse(chips.showImage)
        assertTrue(chips.showRefundLink)
    }

    @Test
    fun `normal card exposes image only after split enabled`() {
        val off = splitRowVisibility(isRefund = false, splitEnabled = false)
        assertTrue(off.showSplit)
        assertFalse(off.showImage)
        assertFalse(off.showRefundLink)

        val on = splitRowVisibility(isRefund = false, splitEnabled = true)
        assertTrue(on.showSplit)
        assertTrue(on.showImage)
        assertFalse(on.showRefundLink)
    }
}
