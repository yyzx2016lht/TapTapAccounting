package com.taostudio.tapaccounting.capture.refund

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefundSignalDetectorTest {

    private fun capture(
        billType: Int?,
        ruleName: String? = null,
        channel: String? = null,
        merchant: String? = null,
        rawJson: String? = null,
    ): PaymentCapture = PaymentCapture(
        id = "c",
        source = "WECHAT",
        amountCents = 1000L,
        paidAt = 100L,
        capturedAt = 100L,
        bookName = "日常账本",
        billType = billType,
        subType = null,
        needsRefundLink = false,
        status = CaptureStatus.PENDING,
        ruleName = ruleName,
        channel = channel,
        merchant = merchant,
        rawJson = rawJson,
        createdAt = 100L,
        updatedAt = 100L,
    )

    @Test
    fun `income with refund words becomes refund`() {
        val result = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_INCOME, rawJson = """{"title":"退款到账通知"}""")
        )
        assertEquals(LocalBillType.SUBTYPE_REFUND, result.subType)
        assertTrue(result.needsRefundLink)
    }

    @Test
    fun `refund english word is recognized`() {
        val result = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_INCOME, merchant = "Refund from shop")
        )
        assertEquals(LocalBillType.SUBTYPE_REFUND, result.subType)
    }

    @Test
    fun `rebate cashback and red packet are not refunds`() {
        listOf("返利到账", "返现奖励", "收到红包").forEach { text ->
            val result = RefundSignalDetector.apply(
                capture(LocalBillType.TYPE_INCOME, merchant = text)
            )
            assertEquals(text, null, result.subType)
            assertFalse(result.needsRefundLink)
        }
    }

    @Test
    fun `expense is never upgraded to refund by text`() {
        val result = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_EXPENSE, merchant = "退款")
        )
        assertEquals(null, result.subType)
    }
}
