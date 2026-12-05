package com.taostudio.tapaccounting.logic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0-4 + P1-4：悬浮窗单笔保存准入（纯函数）。
 *
 * - 退款模式没选原账单必须拦截弹退款选择器，禁止普通落账；
 * - 待记收支没分类一律拦截弹分类选择器，备注不能替代分类直接写库。
 */
class RefundSaveInterceptTest {

    @Test
    fun refundModeWithoutSource_intercepted() {
        assertTrue(
            AccountingFormController.shouldInterceptUnlinkedRefund(
                isRefundMode = true,
                hasRefundSource = false,
            )
        )
    }

    @Test
    fun refundModeWithSource_notIntercepted() {
        assertFalse(
            AccountingFormController.shouldInterceptUnlinkedRefund(
                isRefundMode = true,
                hasRefundSource = true,
            )
        )
    }

    @Test
    fun normalModeWithoutSource_notIntercepted() {
        // 显式退出退款模式后按普通收入走（仍需分类校验，见下）。
        assertFalse(
            AccountingFormController.shouldInterceptUnlinkedRefund(
                isRefundMode = false,
                hasRefundSource = false,
            )
        )
    }

    @Test
    fun pendingIncomeWithoutCategory_blocked() {
        assertTrue(
            AccountingFormController.isPendingSaveBlockedByCategory(
                captureId = "cap-1",
                type = 1,
                isRepayment = false,
                isRefundMode = false,
                categoryName = null,
            )
        )
        assertTrue(
            AccountingFormController.isPendingSaveBlockedByCategory(
                captureId = "cap-1",
                type = 0,
                isRepayment = false,
                isRefundMode = false,
                categoryName = "  ",
            )
        )
    }

    @Test
    fun pendingWithCategory_notBlocked() {
        assertFalse(
            AccountingFormController.isPendingSaveBlockedByCategory(
                captureId = "cap-1",
                type = 1,
                isRepayment = false,
                isRefundMode = false,
                categoryName = "工资",
            )
        )
    }

    @Test
    fun pendingRefundMode_neverBlockedByCategory() {
        // 退款分类继承原账单；是否拦截只看原账单（shouldInterceptUnlinkedRefund）。
        assertFalse(
            AccountingFormController.isPendingSaveBlockedByCategory(
                captureId = "cap-1",
                type = 1,
                isRepayment = false,
                isRefundMode = true,
                categoryName = null,
            )
        )
    }

    @Test
    fun nonPendingOrTransferOrRepayment_notBlocked() {
        assertFalse(
            AccountingFormController.isPendingSaveBlockedByCategory(
                captureId = null,
                type = 0,
                isRepayment = false,
                isRefundMode = false,
                categoryName = null,
            )
        )
        assertFalse(
            AccountingFormController.isPendingSaveBlockedByCategory(
                captureId = "cap-1",
                type = 2,
                isRepayment = false,
                isRefundMode = false,
                categoryName = null,
            )
        )
        assertFalse(
            AccountingFormController.isPendingSaveBlockedByCategory(
                captureId = "cap-1",
                type = 2,
                isRepayment = true,
                isRefundMode = false,
                categoryName = null,
            )
        )
    }

    @Test
    fun editingExistingRefundWithoutLoadedSource_notIntercepted() {
        assertFalse(
            AccountingFormController.shouldInterceptUnlinkedRefund(
                isRefundMode = true,
                hasRefundSource = false,
                editingBillId = 42L,
            )
        )
        assertTrue(
            AccountingFormController.shouldInterceptUnlinkedRefund(
                isRefundMode = true,
                hasRefundSource = false,
                editingBillId = null,
            )
        )
        assertFalse(
            AccountingFormController.shouldInterceptUnlinkedRefund(
                isRefundMode = true,
                hasRefundSource = true,
                editingBillId = null,
            )
        )
    }
}
