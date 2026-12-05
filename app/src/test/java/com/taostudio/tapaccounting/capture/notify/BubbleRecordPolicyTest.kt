package com.taostudio.tapaccounting.capture.notify

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 气泡准入规则：转账不需要分类，支出/收入仍要分类。
 *
 * 手写假数据，不包含真实账单。
 */
class BubbleRecordPolicyTest {

    private fun capture(
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        amountCents: Long? = 1000L,
        assetName: String? = "微信零钱",
        toAssetName: String? = null,
        categoryName: String? = "餐饮",
        status: String = CaptureStatus.PENDING,
        needsRefundLink: Boolean = false,
        refundSourceBillId: Long? = null,
    ): PaymentCapture = PaymentCapture(
        id = "capture-1",
        source = "WECHAT",
        sourceTxnId = null,
        amountCents = amountCents,
        currency = "CNY",
        merchant = "瑞幸咖啡",
        categoryName = categoryName,
        paymentMethodRaw = null,
        assetName = assetName,
        toAssetName = toAssetName,
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        refundSourceBillId = refundSourceBillId,
        paidAt = 100000L,
        capturedAt = 100000L,
        bookName = "日常账本",
        note = null,
        status = status,
        needsAmount = false,
        rawJson = null,
        ruleVersion = null,
        sourceAppVersion = null,
        excludeFromStats = false,
        groupId = null,
        channel = "微信支付",
        createdAt = 100000L,
        updatedAt = 100000L,
    )

    @Test
    fun `transfer is recognized for legacy and canonical types`() {
        assertTrue(BubbleRecordPolicy.isTransfer(capture(billType = LocalBillType.TYPE_TRANSFER)))
        assertTrue(BubbleRecordPolicy.isTransfer(capture(billType = LocalBillType.TYPE_REPAYMENT)))
        assertTrue(
            BubbleRecordPolicy.isTransfer(
                capture(billType = LocalBillType.TYPE_TRANSFER, subType = LocalBillType.SUBTYPE_REPAYMENT)
            )
        )
        assertFalse(BubbleRecordPolicy.isTransfer(capture(billType = LocalBillType.TYPE_EXPENSE)))
        assertFalse(BubbleRecordPolicy.isTransfer(capture(billType = LocalBillType.TYPE_INCOME)))
    }

    @Test
    fun `transfer records directly without category`() {
        val transfer = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            toAssetName = "招商银行",
            categoryName = null,
        )

        assertNull(BubbleRecordPolicy.importBlock(transfer, bridgeAvailable = true))
        assertNull(BubbleRecordPolicy.preClassificationBlock(transfer, bridgeAvailable = true))
    }

    @Test
    fun `transfer needs both assets before direct recording`() {
        val noFrom = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            toAssetName = "招商银行",
            assetName = null,
            categoryName = null,
        )
        val noTo = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            toAssetName = null,
            categoryName = null,
        )

        assertEquals(
            BubbleRecordPolicy.Block.ASSET_UNMAPPED,
            BubbleRecordPolicy.importBlock(noFrom, bridgeAvailable = true),
        )
        assertEquals(
            BubbleRecordPolicy.Block.MISSING_TO_ASSET,
            BubbleRecordPolicy.importBlock(noTo, bridgeAvailable = true),
        )
    }

    @Test
    fun `expense still requires category`() {
        val expense = capture(billType = LocalBillType.TYPE_EXPENSE, categoryName = null)

        assertEquals(
            BubbleRecordPolicy.Block.MISSING_CATEGORY,
            BubbleRecordPolicy.importBlock(expense, bridgeAvailable = true),
        )
        // 归类前的硬性拦截不要求分类，否则 AI 归类永远等不到机会。
        assertNull(BubbleRecordPolicy.preClassificationBlock(expense, bridgeAvailable = true))
    }

    @Test
    fun `unlinked refund still needs the original bill in the floating window`() {
        val refund = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true,
            refundSourceBillId = null,
        )

        assertEquals(
            BubbleRecordPolicy.Block.UNSAFE_BILL_TYPE,
            BubbleRecordPolicy.importBlock(refund, bridgeAvailable = true),
        )
        assertEquals(
            BubbleRecordPolicy.Block.UNSAFE_BILL_TYPE,
            BubbleRecordPolicy.preClassificationBlock(refund, bridgeAvailable = true),
        )
    }

    @Test
    fun `refund with non positive source bill id is treated as unlinked`() {
        val refund = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = false,
            refundSourceBillId = 0L,
        )

        assertEquals(
            BubbleRecordPolicy.Block.UNSAFE_BILL_TYPE,
            BubbleRecordPolicy.preClassificationBlock(refund, bridgeAvailable = true),
        )
    }

    @Test
    fun `linked refund records directly without its own category`() {
        val refund = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = false,
            refundSourceBillId = 4869L,
            categoryName = null,
        )

        assertNull(BubbleRecordPolicy.importBlock(refund, bridgeAvailable = true))
        assertNull(BubbleRecordPolicy.preClassificationBlock(refund, bridgeAvailable = true))
    }

    @Test
    fun `missing amount and bridge block everything first`() {
        val noAmount = capture(billType = LocalBillType.TYPE_TRANSFER, toAssetName = "招商银行", amountCents = null)

        assertEquals(
            BubbleRecordPolicy.Block.BRIDGE_UNAVAILABLE,
            BubbleRecordPolicy.importBlock(noAmount, bridgeAvailable = false),
        )
        assertEquals(
            BubbleRecordPolicy.Block.AMOUNT_MISSING,
            BubbleRecordPolicy.importBlock(noAmount, bridgeAvailable = true),
        )
    }

    @Test
    fun `result category chip shows only for non-split normal expense or income`() {
        val expense = capture(billType = LocalBillType.TYPE_EXPENSE, categoryName = "餐饮")
        val income = capture(billType = LocalBillType.TYPE_INCOME, categoryName = "工资")
        val transfer = capture(billType = LocalBillType.TYPE_TRANSFER, toAssetName = "招商银行", categoryName = null)
        val refund = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true,
            categoryName = null,
        )

        assertTrue(BubbleRecordPolicy.shouldShowCategoryChip(expense, splitEnabled = false))
        assertTrue(BubbleRecordPolicy.shouldShowCategoryChip(income, splitEnabled = false))
        assertFalse(BubbleRecordPolicy.shouldShowCategoryChip(expense, splitEnabled = true))
        assertFalse(BubbleRecordPolicy.shouldShowCategoryChip(transfer, splitEnabled = false))
        assertFalse(BubbleRecordPolicy.shouldShowCategoryChip(refund, splitEnabled = false))
    }

    @Test
    fun `result confirm button disables only when normal expense or income has no category`() {
        val missingExpense = capture(billType = LocalBillType.TYPE_EXPENSE, categoryName = null)
        val blankIncome = capture(billType = LocalBillType.TYPE_INCOME, categoryName = "  ")
        val categorizedExpense = capture(billType = LocalBillType.TYPE_EXPENSE, categoryName = "餐饮")
        val transfer = capture(billType = LocalBillType.TYPE_TRANSFER, toAssetName = "招商银行", categoryName = null)
        val refund = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            refundSourceBillId = 10L,
            categoryName = null,
        )

        assertTrue(BubbleRecordPolicy.isResultConfirmDisabledForMissingCategory(missingExpense))
        assertTrue(BubbleRecordPolicy.isResultConfirmDisabledForMissingCategory(blankIncome))
        assertFalse(BubbleRecordPolicy.isResultConfirmDisabledForMissingCategory(categorizedExpense))
        assertFalse(BubbleRecordPolicy.isResultConfirmDisabledForMissingCategory(transfer))
        assertFalse(BubbleRecordPolicy.isResultConfirmDisabledForMissingCategory(refund))
    }
}
