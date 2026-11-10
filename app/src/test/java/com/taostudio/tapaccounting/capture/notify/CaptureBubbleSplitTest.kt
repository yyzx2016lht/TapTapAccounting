package com.taostudio.tapaccounting.capture.notify

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 收入气泡的拆分/选图可见性。都是纯函数，不依赖 Android 视图。
 */
class CaptureBubbleSplitTest {

    @Test
    fun `refund hides split and image and only shows refund link`() {
        val chips = splitRowVisibility(isRefund = true, splitEnabled = true)

        assertFalse(chips.showSplit)
        assertFalse(chips.showImage)
        assertTrue(chips.showRefundLink)
    }

    @Test
    fun `non refund bills show split and no refund link`() {
        // 支出和普通收入在气泡里走同一套可见性：都可以拆分。
        val chips = splitRowVisibility(isRefund = false, splitEnabled = true)

        assertTrue(chips.showSplit)
        assertFalse(chips.showRefundLink)
    }

    @Test
    fun `split row shows image only after split is enabled`() {
        val off = splitRowVisibility(isRefund = false, splitEnabled = false)
        assertTrue(off.showSplit)
        assertFalse(off.showImage)

        val on = splitRowVisibility(isRefund = false, splitEnabled = true)
        assertTrue(on.showSplit)
        assertTrue(on.showImage)
    }
}
