package com.taostudio.tapaccounting.capture.dedup

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Test

class DuplicateDetectorTransferMergeTest {

    private fun transfer(
        assetName: String? = "微信零钱",
        toAssetName: String? = "招商银行",
    ): PaymentCapture = PaymentCapture(
        id = "transfer",
        source = "WECHAT",
        sourceTxnId = null,
        amountCents = 1000L,
        currency = "CNY",
        merchant = "提现",
        categoryName = null,
        paymentMethodRaw = "零钱",
        assetName = assetName,
        toAssetName = toAssetName,
        paidAt = 100_000L,
        capturedAt = 100_000L,
        bookName = "日常账本",
        note = null,
        billType = LocalBillType.TYPE_TRANSFER,
        subType = LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink = false,
        status = CaptureStatus.PENDING,
        needsAmount = false,
        channel = "微信支付",
        createdAt = 100_000L,
        updatedAt = 100_000L,
    )

    private fun income(): PaymentCapture = PaymentCapture(
        id = "income",
        source = "SMS",
        sourceTxnId = null,
        amountCents = 1000L,
        currency = "CNY",
        merchant = "招商银行",
        categoryName = "其他",
        paymentMethodRaw = "招商银行储蓄卡(4852)",
        assetName = "招商银行",
        toAssetName = null,
        paidAt = 102_000L,
        capturedAt = 102_000L,
        bookName = "日常账本",
        note = null,
        billType = LocalBillType.TYPE_INCOME,
        subType = LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink = false,
        status = CaptureStatus.PENDING,
        needsAmount = false,
        channel = "招商银行短信",
        createdAt = 102_000L,
        updatedAt = 102_000L,
    )

    @Test
    fun `transfer first then income keeps transfer out account and target account`() {
        val merged = DuplicateDetector.merge(transfer(), income())
        assertEquals("微信零钱", merged.assetName)
        assertEquals("招商银行", merged.toAssetName)
    }

    @Test
    fun `income first then transfer keeps transfer out account and target account`() {
        val merged = DuplicateDetector.merge(income(), transfer())
        assertEquals("微信零钱", merged.assetName)
        assertEquals("招商银行", merged.toAssetName)
    }

    @Test
    fun `missing transfer target is filled from income asset`() {
        val merged = DuplicateDetector.merge(transfer(toAssetName = null), income())
        assertEquals("微信零钱", merged.assetName)
        assertEquals("招商银行", merged.toAssetName)
    }
}
