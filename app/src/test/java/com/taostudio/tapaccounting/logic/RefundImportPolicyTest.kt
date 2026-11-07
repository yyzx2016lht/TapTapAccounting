package com.taostudio.tapaccounting.logic

import org.junit.Assert.assertEquals
import org.junit.Test

class RefundImportPolicyTest {

    @Test
    fun `refund without source never falls back to normal income`() {
        assertEquals(
            RefundImportAction.NEEDS_REFUND_LINK,
            RefundImportPolicy.decide(
                isRefund = true,
                needsRefundLink = true,
                relatedBillId = null,
                asNormalIncome = false,
            ),
        )
    }

    @Test
    fun `refund with source links the original bill`() {
        assertEquals(
            RefundImportAction.LINKED_REFUND,
            RefundImportPolicy.decide(
                isRefund = true,
                needsRefundLink = true,
                relatedBillId = 42L,
                asNormalIncome = false,
            ),
        )
    }

    @Test
    fun `explicit as-normal-income is the only way to skip linking`() {
        assertEquals(
            RefundImportAction.AS_NORMAL_INCOME,
            RefundImportPolicy.decide(
                isRefund = true,
                needsRefundLink = true,
                relatedBillId = null,
                asNormalIncome = true,
            ),
        )
    }

    @Test
    fun `non refund is normal`() {
        assertEquals(
            RefundImportAction.NORMAL,
            RefundImportPolicy.decide(
                isRefund = false,
                needsRefundLink = false,
                relatedBillId = null,
                asNormalIncome = false,
            ),
        )
    }
}
