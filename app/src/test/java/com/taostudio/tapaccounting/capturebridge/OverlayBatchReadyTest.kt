package com.taostudio.tapaccounting.capturebridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P1-3：悬浮窗批量计数与待记页 [com.taostudio.tapaccounting.capture.ui.PendingImportPlanner] 同口径。
 *
 * 退款只有已关联（refundSourceBillId>0）才算就绪；未关联进 unlinkedRefunds，
 * 不计入「一键入账」按钮计数。
 */
class OverlayBatchReadyTest {

    @Test
    fun linkedRefund_readyWithoutCategory() {
        assertTrue(
            OverlayPendingCaptureController.isBatchReadyItemFor(
                categoryName = null,
                isRefundItem = true,
                refundSourceBillId = 42L,
            )
        )
    }

    @Test
    fun unlinkedRefund_neverReady() {
        assertFalse(
            OverlayPendingCaptureController.isBatchReadyItemFor(
                categoryName = null,
                isRefundItem = true,
                refundSourceBillId = null,
            )
        )
        assertFalse(
            OverlayPendingCaptureController.isBatchReadyItemFor(
                categoryName = null,
                isRefundItem = true,
                refundSourceBillId = 0L,
            )
        )
        // 未关联退款即使带了分类也不计入就绪（等原账单关联）。
        assertFalse(
            OverlayPendingCaptureController.isBatchReadyItemFor(
                categoryName = "工资",
                isRefundItem = true,
                refundSourceBillId = null,
            )
        )
    }

    @Test
    fun normalItem_readyOnlyWithCategory() {
        assertTrue(
            OverlayPendingCaptureController.isBatchReadyItemFor(
                categoryName = "三餐",
                isRefundItem = false,
                refundSourceBillId = null,
            )
        )
        assertFalse(
            OverlayPendingCaptureController.isBatchReadyItemFor(
                categoryName = null,
                isRefundItem = false,
                refundSourceBillId = null,
            )
        )
        assertFalse(
            OverlayPendingCaptureController.isBatchReadyItemFor(
                categoryName = "   ",
                isRefundItem = false,
                refundSourceBillId = null,
            )
        )
    }
}
