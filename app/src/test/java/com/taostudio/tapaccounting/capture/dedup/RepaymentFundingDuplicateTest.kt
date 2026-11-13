package com.taostudio.tapaccounting.capture.dedup

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 还款 ↔ 转出账户支出 的判重回归。
 *
 * 真机 2026-11-13：支付宝「花呗还款 57.41（建设银行储蓄卡）」先到，
 * 20 秒后建设银行动账「支出 57.41」才到；两边类型 2/1 与 0/0，
 * 旧逻辑因类型不同放过，用户只能手动把支出设为「已不计」。
 */
class RepaymentFundingDuplicateTest {

    private fun capture(
        id: String,
        amountCents: Long = 5741L,
        paidAt: Long = 100_000L,
        source: String = "ALIPAY",
        channel: String = "支付宝[花呗-还款]",
        merchant: String = "花呗",
        assetName: String? = "建设银行",
        toAssetName: String? = null,
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        status: String = CaptureStatus.PENDING,
        needsRefundLink: Boolean = false,
    ): PaymentCapture = PaymentCapture(
        id = id,
        source = source,
        sourceTxnId = null,
        amountCents = amountCents,
        currency = "CNY",
        merchant = merchant,
        categoryName = null,
        paymentMethodRaw = null,
        assetName = assetName,
        toAssetName = toAssetName,
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        paidAt = paidAt,
        capturedAt = paidAt,
        bookName = null,
        note = null,
        status = status,
        needsAmount = false,
        rawJson = null,
        ruleVersion = null,
        sourceAppVersion = null,
        excludeFromStats = false,
        groupId = null,
        channel = channel,
        createdAt = paidAt,
        updatedAt = paidAt,
    )

    private fun repayment(status: String = CaptureStatus.PENDING) = capture(
        id = "alipay-repayment",
        paidAt = 100_000L,
        source = "ALIPAY",
        channel = "支付宝[花呗-还款]",
        merchant = "花呗",
        assetName = "建设银行",
        toAssetName = "花呗",
        billType = LocalBillType.TYPE_TRANSFER,
        subType = LocalBillType.SUBTYPE_REPAYMENT,
        status = status,
    )

    private fun bankExpense(status: String = CaptureStatus.PENDING) = capture(
        id = "ccb-expense",
        paidAt = 97_000L,
        source = "WECHAT",
        channel = "微信[中国建设银行-支出]",
        merchant = "中国建设银行",
        assetName = "建设银行",
        billType = LocalBillType.TYPE_EXPENSE,
        subType = LocalBillType.SUBTYPE_NORMAL,
        status = status,
    )

    @Test
    fun `repayment and funding expense are duplicate in both arrival orders`() {
        assertTrue(DuplicateDetector.isDuplicate(bankExpense(), repayment()))
        assertTrue(DuplicateDetector.isDuplicate(repayment(), bankExpense()))
    }

    @Test
    fun `merged parent keeps repayment side accounts`() {
        val merged = DuplicateDetector.merge(repayment(), bankExpense())

        assertEquals(LocalBillType.TYPE_TRANSFER, merged.billType)
        assertEquals(LocalBillType.SUBTYPE_REPAYMENT, merged.subType)
        assertEquals("建设银行", merged.assetName)
        assertEquals("花呗", merged.toAssetName)
    }

    @Test
    fun `new repayment is not swallowed by already recorded expense`() {
        assertFalse(DuplicateDetector.isDuplicate(repayment(), bankExpense(CaptureStatus.RECORDED)))
    }

    @Test
    fun `late expense merges into already recorded repayment`() {
        assertTrue(DuplicateDetector.isDuplicate(bankExpense(), repayment(CaptureStatus.RECORDED)))
    }

    @Test
    fun `different funding account is not duplicate`() {
        val otherCardExpense = bankExpense().copy(assetName = "招商银行")
        assertFalse(DuplicateDetector.isDuplicate(otherCardExpense, repayment()))
        assertFalse(DuplicateDetector.isDuplicate(repayment(), otherCardExpense))
    }

    @Test
    fun `ordinary transfer to a person is not merged with expense`() {
        val person = capture(
            id = "transfer-person",
            source = "ALIPAY",
            channel = "支付宝[转账]",
            merchant = "张三",
            assetName = "建设银行",
            toAssetName = "张三",
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_NORMAL,
        )
        assertFalse(DuplicateDetector.isDuplicate(bankExpense(), person))
        assertFalse(DuplicateDetector.isDuplicate(person, bankExpense()))
    }

    @Test
    fun `refund expense is not merged into repayment`() {
        val refund = bankExpense().copy(
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true,
        )
        assertFalse(DuplicateDetector.isDuplicate(refund, repayment()))
    }
}
