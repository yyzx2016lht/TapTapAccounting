package com.taostudio.tapaccounting.capture.dedup

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 充值（转账/到账）↔ 付款支出 的配对与合并。
 *
 * 覆盖真机 2026-11-27 的场景：微信“岭南通 50.00” + 钱包“充值成功 50.00” + 建行动账“支出 50.00”。
 */
class DuplicateDetectorTopUpTransferTest {

    private val now = 1_795_768_964_000L
    private val rechargeAssets = setOf("公交卡")

    private fun capture(
        id: String,
        type: Int?,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        amount: Long? = 5000L,
        merchant: String? = null,
        assetName: String? = null,
        toAssetName: String? = null,
        paymentMethodRaw: String? = null,
        paidAt: Long = now,
        source: String = "WECHAT",
        rawJson: String? = null,
        channel: String? = null,
        status: String = CaptureStatus.PENDING,
        categoryName: String? = null,
        categorySource: String? = null,
        categoryRuleId: Long? = null,
        bookName: String? = null,
    ) = PaymentCapture(
        id = id,
        source = source,
        amountCents = amount,
        currency = "CNY",
        merchant = merchant,
        paymentMethodRaw = paymentMethodRaw,
        assetName = assetName,
        toAssetName = toAssetName,
        paidAt = paidAt,
        capturedAt = paidAt,
        billType = type,
        subType = subType,
        status = status,
        needsAmount = false,
        rawJson = rawJson,
        channel = channel,
        createdAt = paidAt,
        updatedAt = paidAt,
        categoryName = categoryName,
        categorySource = categorySource,
        categoryRuleId = categoryRuleId,
        bookName = bookName,
    )

    private fun rechargeTransfer(
        id: String = "wallet-recharge",
        amount: Long = 5000L,
        assetName: String? = null,
        toAssetName: String? = "OPPO/一加钱包",
        paidAt: Long = now,
    ) = capture(
        id = id,
        type = LocalBillType.TYPE_TRANSFER,
        amount = amount,
        assetName = assetName,
        toAssetName = toAssetName,
        paidAt = paidAt,
        source = "com.finshell.wallet",
        rawJson = """{"title":"充值成功","text":"本次充值：50.00 元","walletKind":"recharge"}""",
        channel = "OPPO/一加钱包[充值]",
    )

    private fun topUpExpense(
        id: String = "lingnantong",
        amount: Long = 5000L,
        assetName: String? = "建设银行",
        merchant: String? = "岭南通",
        paidAt: Long = now - 7_000L,
    ) = capture(
        id = id,
        type = LocalBillType.TYPE_EXPENSE,
        amount = amount,
        assetName = assetName,
        merchant = merchant,
        paidAt = paidAt,
        channel = "微信支付",
        paymentMethodRaw = "建设银行储蓄卡(3529)",
    )

    private fun bankExpense(
        id: String = "ccb-notice",
        amount: Long = 5000L,
        assetName: String? = "建设银行",
        paidAt: Long = now + 12_000L,
    ) = capture(
        id = id,
        type = LocalBillType.TYPE_EXPENSE,
        amount = amount,
        assetName = assetName,
        merchant = "动账提醒",
        paidAt = paidAt,
        source = "com.chinamworld.main",
        channel = "银行动账提醒",
        paymentMethodRaw = "建设银行储蓄卡(3529)",
    )

    private fun rechargeIncome(
        id: String = "card-income",
        amount: Long = 5000L,
        assetName: String? = "公交卡",
        paidAt: Long = now,
        rawJson: String = """{"title":"充值到账","text":"本次充值：50.00 元"}""",
    ) = capture(
        id = id,
        type = LocalBillType.TYPE_INCOME,
        amount = amount,
        assetName = assetName,
        merchant = "岭南通",
        paidAt = paidAt,
        source = "SMS",
        rawJson = rawJson,
        channel = "银行短信",
    )

    @Test
    fun `recharge transfer pairs top up expense in both orders`() {
        val transfer = rechargeTransfer()
        val expense = topUpExpense()

        assertTrue(DuplicateDetector.isDuplicate(transfer, expense, rechargeAssets))
        assertTrue(DuplicateDetector.isDuplicate(expense, transfer, rechargeAssets))
    }

    @Test
    fun `recharge transfer does not swallow a normal expense`() {
        val transfer = rechargeTransfer(toAssetName = "公交卡")
        val coffee = topUpExpense(merchant = "星巴克")

        assertFalse(DuplicateDetector.isDuplicate(transfer, coffee, rechargeAssets))
        assertFalse(DuplicateDetector.isDuplicate(coffee, transfer, rechargeAssets))
    }

    @Test
    fun `recharge transfer pairs bank notice when target is a recharge asset`() {
        val transfer = rechargeTransfer(toAssetName = "公交卡")
        val bank = bankExpense()

        assertTrue(DuplicateDetector.isDuplicate(transfer, bank, rechargeAssets))
        assertTrue(DuplicateDetector.isDuplicate(bank, transfer, rechargeAssets))
    }

    @Test
    fun `merged transfer pairs later bank notice by same funding account`() {
        val transfer = rechargeTransfer(assetName = "建设银行", toAssetName = "公交卡")
        val bank = bankExpense()

        assertTrue(DuplicateDetector.isDuplicate(bank, transfer, rechargeAssets))
    }

    @Test
    fun `merged transfer does not pair a different funding account`() {
        val transfer = rechargeTransfer(assetName = "建设银行", toAssetName = "公交卡")
        val otherBank = bankExpense(assetName = "农业银行")

        assertFalse(DuplicateDetector.isDuplicate(otherBank, transfer, rechargeAssets))
    }

    @Test
    fun `amount or time mismatch is not a duplicate`() {
        val transfer = rechargeTransfer()
        val wrongAmount = topUpExpense(amount = 5001L)
        val tooLate = topUpExpense(paidAt = now - DuplicateDetector.DEFAULT_WINDOW_MILLIS - 1L)

        assertFalse(DuplicateDetector.isDuplicate(transfer, wrongAmount, rechargeAssets))
        assertFalse(DuplicateDetector.isDuplicate(transfer, tooLate, rechargeAssets))
    }

    @Test
    fun `merge keeps transfer from and to accounts`() {
        val merged = DuplicateDetector.merge(topUpExpense(), rechargeTransfer(toAssetName = "公交卡"))

        assertEquals(LocalBillType.TYPE_TRANSFER, merged.billType)
        assertEquals("建设银行", merged.assetName)
        assertEquals("公交卡", merged.toAssetName)
        assertEquals("岭南通", merged.merchant)
        assertEquals(5000L, merged.amountCents)
    }

    @Test
    fun `recharge income and expense merge into transfer`() {
        val income = rechargeIncome()
        val expense = topUpExpense()

        assertTrue(DuplicateDetector.isDuplicate(income, expense, rechargeAssets))
        assertTrue(DuplicateDetector.isDuplicate(expense, income, rechargeAssets))

        val merged = DuplicateDetector.merge(income, expense)
        assertEquals(LocalBillType.TYPE_TRANSFER, merged.billType)
        assertEquals("建设银行", merged.assetName)
        assertEquals("公交卡", merged.toAssetName)
    }

    @Test
    fun `expense first then recharge income keeps expense as parent`() {
        val expense = topUpExpense()
        val income = rechargeIncome(
            rawJson = """{"title":"充值到账","text":"本次充值：50.00 元","walletKind":"recharge"}""",
        )

        val merged = DuplicateDetector.merge(expense, income)

        assertEquals(expense.id, merged.id)
        assertEquals(LocalBillType.TYPE_TRANSFER, merged.billType)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, merged.subType)
        assertEquals("建设银行", merged.assetName)
        assertEquals("公交卡", merged.toAssetName)
        assertEquals(null, merged.categoryName)
        assertEquals(null, merged.categorySource)
        assertTrue(merged.rawJson.orEmpty().contains("walletKind"))
    }

    @Test
    fun `transfer merge clears category left on the expense side`() {
        val expenseWithCategory = topUpExpense().copy(
            categoryName = "交通",
            categorySource = "USER",
            categoryRuleId = 42L,
        )
        val transfer = rechargeTransfer(toAssetName = "公交卡")

        val merged = DuplicateDetector.merge(expenseWithCategory, transfer)

        assertEquals(LocalBillType.TYPE_TRANSFER, merged.billType)
        assertEquals(null, merged.categoryName)
        assertEquals(null, merged.categorySource)
        assertEquals(null, merged.categoryRuleId)
        assertEquals("建设银行", merged.assetName)
        assertEquals("公交卡", merged.toAssetName)
    }

    @Test
    fun `income on a non recharge asset is not a top up`() {
        val income = rechargeIncome(assetName = "建设银行")
        val expense = topUpExpense()

        assertFalse(DuplicateDetector.isDuplicate(income, expense, rechargeAssets))
    }

    @Test
    fun `income without top up wording is not a top up`() {
        val income = rechargeIncome(rawJson = """{"title":"退款","text":"退款到账 50.00 元"}""")
        val expense = topUpExpense()

        assertFalse(DuplicateDetector.isDuplicate(income, expense, rechargeAssets))
    }

    @Test
    fun `refund income into a recharge asset is not a top up`() {
        val income = rechargeIncome(rawJson = """{"title":"退款到账","text":"退款存入 50.00 元"}""")
            .copy(subType = LocalBillType.SUBTYPE_REFUND)
        val expense = topUpExpense()

        assertFalse(DuplicateDetector.isDuplicate(income, expense, rechargeAssets))
    }
}
