package com.taostudio.tapaccounting.capture.data

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingTransferPairerTest {

    private fun capture(
        id: String,
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink: Boolean = false,
        amountCents: Long? = 3000L,
        currency: String = "CNY",
        assetName: String? = "建设银行",
        paymentMethodRaw: String? = "建设银行储蓄卡(3529)",
        paidAt: Long = 1_795_000_000_000L,
        capturedAt: Long = paidAt + 1_000L,
        source: String = "WECHAT",
        sourceTxnId: String? = "txn_$id",
        channel: String? = "微信支付",
        merchant: String? = "商户_$id",
        note: String? = null,
        bookName: String? = "日常账本",
        status: String = CaptureStatus.PENDING,
        rawJson: String? = null,
    ): PaymentCapture = PaymentCapture(
        id = id,
        source = source,
        sourceTxnId = sourceTxnId,
        amountCents = amountCents,
        currency = currency,
        merchant = merchant,
        categoryName = if (billType == LocalBillType.TYPE_TRANSFER) null else "餐饮",
        categorySource = if (billType == LocalBillType.TYPE_TRANSFER) null else CategorySource.MANUAL,
        categoryRuleId = 12L,
        paymentMethodRaw = paymentMethodRaw,
        assetName = assetName,
        toAssetName = null,
        paidAt = paidAt,
        capturedAt = capturedAt,
        bookName = bookName,
        note = note,
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        refundSourceBillId = null,
        status = status,
        splitRequested = false,
        needsAmount = false,
        rawJson = rawJson,
        channel = channel,
        createdAt = paidAt,
        updatedAt = paidAt,
    )

    @Test
    fun `findTransferCandidates pairs opposite plain expense and income with same amount and currency`() {
        val expense = capture(id = "exp", billType = LocalBillType.TYPE_EXPENSE, assetName = "建设银行")
        val nullTypeExpense = capture(id = "exp-null", billType = null, assetName = "建设银行")
        val income = capture(id = "inc", billType = LocalBillType.TYPE_INCOME, assetName = "招商银行", currency = "cny")
        val usdIncome = capture(id = "inc-usd", billType = LocalBillType.TYPE_INCOME, assetName = "招商银行", currency = "USD")
        val diffAmount = capture(id = "inc-diff", billType = LocalBillType.TYPE_INCOME, assetName = "招商银行", amountCents = 3001L)

        val candidatesFromExpense = PendingTransferPairer.findTransferCandidates(
            expense,
            listOf(expense, nullTypeExpense, income, usdIncome, diffAmount),
        )
        assertEquals(listOf("inc"), candidatesFromExpense.map { it.id })

        val candidatesFromIncome = PendingTransferPairer.findTransferCandidates(
            income,
            listOf(expense, nullTypeExpense, income, usdIncome, diffAmount),
        )
        assertEquals(listOf("exp", "exp-null"), candidatesFromIncome.map { it.id })
    }

    @Test
    fun `findTransferCandidates excludes same normalized account and allows blank side`() {
        val expense = capture(
            id = "exp",
            billType = LocalBillType.TYPE_EXPENSE,
            assetName = "招商银行(4852)",
            paymentMethodRaw = null,
        )
        val sameAccountIncome = capture(
            id = "same-acct",
            billType = LocalBillType.TYPE_INCOME,
            assetName = null,
            paymentMethodRaw = "招商银行",
        )
        val blankAccountIncome = capture(
            id = "blank-acct",
            billType = LocalBillType.TYPE_INCOME,
            assetName = null,
            paymentMethodRaw = null,
        )
        val otherAccountIncome = capture(
            id = "other-acct",
            billType = LocalBillType.TYPE_INCOME,
            assetName = "支付宝",
        )

        val candidates = PendingTransferPairer.findTransferCandidates(
            expense,
            listOf(expense, sameAccountIncome, blankAccountIncome, otherAccountIncome),
        )
        assertEquals(listOf("blank-acct", "other-acct"), candidates.map { it.id })
    }

    @Test
    fun `findTransferCandidates excludes refunds transfers and non-pending statuses`() {
        val expense = capture(id = "exp", billType = LocalBillType.TYPE_EXPENSE, assetName = "建设银行")
        val refund = capture(
            id = "refund",
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            assetName = "招商银行",
        )
        val unlinkedRefund = capture(
            id = "refund-flag",
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_NORMAL,
            needsRefundLink = true,
            assetName = "招商银行",
        )
        val transfer = capture(
            id = "transfer",
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = "招商银行",
        )
        val repayment = capture(
            id = "repay",
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REPAYMENT,
            assetName = "招商银行",
        )
        val ignored = capture(
            id = "ignored",
            billType = LocalBillType.TYPE_INCOME,
            assetName = "招商银行",
            status = CaptureStatus.IGNORED,
        )

        assertTrue(
            PendingTransferPairer.findTransferCandidates(
                expense,
                listOf(refund, unlinkedRefund, transfer, repayment, ignored),
            ).isEmpty()
        )
        assertTrue(PendingTransferPairer.findTransferCandidates(refund, listOf(expense)).isEmpty())
        assertTrue(PendingTransferPairer.findTransferCandidates(transfer, listOf(expense)).isEmpty())
    }

    @Test
    fun `findTransferCandidates excludes invalid or non-positive amounts`() {
        val zeroExp = capture(id = "zero", billType = LocalBillType.TYPE_EXPENSE, amountCents = 0L)
        val nullExp = capture(id = "null", billType = LocalBillType.TYPE_EXPENSE, amountCents = null)
        val zeroInc = capture(id = "zero-i", billType = LocalBillType.TYPE_INCOME, amountCents = 0L, assetName = "招商银行")

        assertTrue(PendingTransferPairer.findTransferCandidates(zeroExp, listOf(zeroInc)).isEmpty())
        assertTrue(PendingTransferPairer.findTransferCandidates(nullExp, listOf(zeroInc)).isEmpty())
    }

    @Test
    fun `findTransferCandidates sorts by closest time diff then paidAt descending`() {
        val baseTime = 1_795_000_000_000L
        val anchor = capture(id = "exp", billType = LocalBillType.TYPE_EXPENSE, paidAt = baseTime, assetName = "建设银行")
        val earlierEqualDiff = capture(id = "inc-before-10s", billType = LocalBillType.TYPE_INCOME, paidAt = baseTime - 10_000L, assetName = "招商银行")
        val laterEqualDiff = capture(id = "inc-after-10s", billType = LocalBillType.TYPE_INCOME, paidAt = baseTime + 10_000L, assetName = "工商银行")
        val closest = capture(id = "inc-2s", billType = LocalBillType.TYPE_INCOME, paidAt = baseTime + 2_000L, assetName = "农业银行")
        val farthest = capture(id = "inc-60s", billType = LocalBillType.TYPE_INCOME, paidAt = baseTime - 60_000L, assetName = "中国银行")

        val candidates = PendingTransferPairer.findTransferCandidates(
            anchor,
            listOf(farthest, earlierEqualDiff, laterEqualDiff, closest),
        )
        assertEquals(
            listOf("inc-2s", "inc-after-10s", "inc-before-10s", "inc-60s"),
            candidates.map { it.id },
        )
    }

    @Test
    fun `buildSyntheticTransfer sets repayment for credit card target and merges fields cleanly`() {
        val expense = capture(
            id = "exp-1",
            billType = LocalBillType.TYPE_EXPENSE,
            assetName = "建设银行",
            paymentMethodRaw = "建设银行储蓄卡(3529)",
            paidAt = 1_795_000_020_000L,
            capturedAt = 1_795_000_021_000L,
            source = "WECHAT",
            channel = "建设银行动账提醒",
            note = "还花呗",
            bookName = "日常账本",
        )
        val income = capture(
            id = "inc-1",
            billType = LocalBillType.TYPE_INCOME,
            assetName = null,
            paymentMethodRaw = "花呗",
            paidAt = 1_795_000_005_000L,
            capturedAt = 1_795_000_030_000L,
            source = "ALIPAY",
            channel = "支付宝[入账]",
            note = "自动入账",
            bookName = "备用账本",
        )

        val transfer = PendingTransferPairer.buildSyntheticTransfer(
            expense = expense,
            income = income,
            creditCardNames = listOf("花呗", "招商信用卡"),
            transferId = "syn-1",
            now = 1_795_000_050_000L,
        )

        assertEquals("syn-1", transfer.id)
        assertEquals(LocalBillType.TYPE_TRANSFER, transfer.billType)
        assertEquals(LocalBillType.SUBTYPE_REPAYMENT, transfer.subType)
        assertEquals("建设银行", transfer.assetName)
        assertEquals("建设银行储蓄卡(3529)", transfer.paymentMethodRaw)
        assertEquals("花呗", transfer.toAssetName)
        assertEquals(3000L, transfer.amountCents)
        assertEquals("CNY", transfer.currency)
        assertEquals(1_795_000_005_000L, transfer.paidAt)
        assertEquals(1_795_000_030_000L, transfer.capturedAt)
        assertEquals("WECHAT", transfer.source)
        assertNull(transfer.sourceTxnId)
        assertEquals("建设银行动账提醒 + 支付宝[入账]", transfer.channel)
        assertEquals("建设银行 → 花呗", transfer.merchant)
        assertEquals("建设银行 → 花呗", CaptureMerchant.preferred(transfer))
        assertEquals("还花呗；自动入账", transfer.note)
        assertEquals("日常账本", transfer.bookName)
        assertNull(transfer.categoryName)
        assertNull(transfer.categorySource)
        assertNull(transfer.categoryRuleId)
        assertFalse(transfer.needsRefundLink)
        assertNull(transfer.refundSourceBillId)
        assertFalse(transfer.splitRequested)
        assertEquals(PendingTransferPairer.MANUAL_TRANSFER_RULE_NAME, transfer.ruleName)
        assertEquals(CaptureStatus.PENDING, transfer.status)
        assertTrue(PendingTransferPairer.isManualTransferMerge(transfer))
    }

    @Test
    fun `buildSyntheticTransfer keeps normal subtype for non-credit-card target`() {
        val expense = capture(id = "exp-1", billType = LocalBillType.TYPE_EXPENSE, assetName = "建设银行")
        val income = capture(id = "inc-1", billType = LocalBillType.TYPE_INCOME, assetName = "招商银行")

        val transfer = PendingTransferPairer.buildSyntheticTransfer(
            expense = expense,
            income = income,
            creditCardNames = listOf("花呗"),
            transferId = "syn-2",
        )
        assertEquals(LocalBillType.SUBTYPE_NORMAL, transfer.subType)
        assertEquals("建设银行 → 招商银行", transfer.merchant)
    }
}
