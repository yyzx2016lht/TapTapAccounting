package com.taostudio.tapaccounting.capturebridge

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 通知栏「✓ 记这笔」直接入账用的载荷。
 *
 * 载荷必须把退款原账单、转账转入账户、金额/币种/时间/账本/备注/资产都带全，
 * 否则 [CaptureImportService.importBills] 会写出一笔缺信息的账。
 */
class CaptureImportPayloadTest {

    private fun capture(
        id: String = "cap-1",
        billType: Int = LocalBillType.TYPE_EXPENSE,
        subType: Int = LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink: Boolean = false,
        refundSourceBillId: Long? = null,
        toAssetName: String? = null,
    ): PaymentCapture = PaymentCapture(
        id = id,
        source = "WECHAT",
        amountCents = 3550L,
        currency = "CNY",
        merchant = "便利店",
        categoryName = "三餐",
        assetId = 7L,
        assetName = "微信零钱",
        toAssetName = toAssetName,
        paidAt = 1_700_000_000_000L,
        capturedAt = 1_700_000_000_000L,
        bookName = "日常",
        note = "苹果30 雪梨40",
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        refundSourceBillId = refundSourceBillId,
        status = CaptureStatus.PENDING,
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_000_000L,
    )

    @Test
    fun expensePayloadCarriesAmountAssetBookNote() {
        val payload = CaptureImportService.captureImportPayload(capture())

        assertEquals("cap-1", payload.getString("captureId"))
        assertEquals(LocalBillType.TYPE_EXPENSE, payload.getInt("type"))
        assertEquals(3550L, payload.getLong("amountCents"))
        assertEquals("CNY", payload.getString("currency"))
        assertEquals(1_700_000_000_000L, payload.getLong("paidAt"))
        assertEquals("日常", payload.getString("bookName"))
        assertEquals("苹果30 雪梨40", payload.getString("note"))
        assertEquals("微信零钱", payload.getString("assetName"))
        assertEquals(7L, payload.getLong("assetId"))
        assertEquals("三餐", payload.getString("categoryName"))
        assertEquals("苹果30 雪梨40", payload.getString("remarks"))
    }

    @Test
    fun linkedRefundCarriesBothRelatedBillKeys() {
        val payload = CaptureImportService.captureImportPayload(
            capture(
                billType = LocalBillType.TYPE_INCOME,
                subType = LocalBillType.SUBTYPE_REFUND,
                needsRefundLink = true,
                refundSourceBillId = 42L,
            )
        )

        assertEquals(LocalBillType.SUBTYPE_REFUND, payload.getInt("subType"))
        assertTrue(payload.getBoolean("needsRefundLink"))
        assertEquals(42L, payload.getLong("relatedBillId"))
        assertEquals(42L, payload.getLong("refundSourceBillId"))
    }

    @Test
    fun transferPayloadCarriesToAssetName() {
        val payload = CaptureImportService.captureImportPayload(
            capture(
                billType = LocalBillType.TYPE_TRANSFER,
                toAssetName = "招商银行",
            )
        )

        assertEquals(LocalBillType.TYPE_TRANSFER, payload.getInt("type"))
        assertEquals("招商银行", payload.getString("toAssetName"))
    }

    @Test
    fun payloadDoesNotPutMerchantIntoRemarksWhenNoteMissing() {
        val payload = CaptureImportService.captureImportPayload(capture().copy(note = null))

        assertEquals("", payload.getString("remarks"))
    }

    @Test
    fun payloadFallsBackToPaymentMethodWhenAssetNameMissing() {
        val payload = CaptureImportService.captureImportPayload(
            capture().copy(assetName = null, paymentMethodRaw = "工商银行")
        )
        assertEquals("工商银行", payload.getString("assetName"))
    }
}
