package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.contract.AssetInfo
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingImportPlannerTest {

    private fun capture(
        id: String,
        billType: Int?,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink: Boolean = false,
        categoryName: String? = "餐饮",
        assetName: String? = "现金",
        paymentMethodRaw: String? = "微信支付",
        toAssetName: String? = null,
        amountCents: Long? = 1_000L,
        currency: String = "CNY",
        status: String = CaptureStatus.PENDING,
        refundSourceBillId: Long? = null,
        splitRequested: Boolean = false,
    ): PaymentCapture = PaymentCapture(
        id = id,
        source = "WECHAT",
        amountCents = amountCents,
        currency = currency,
        categoryName = categoryName,
        paymentMethodRaw = paymentMethodRaw,
        assetName = assetName,
        toAssetName = toAssetName,
        paidAt = 1_700_000_000_000L,
        capturedAt = 1_700_000_000_000L,
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        refundSourceBillId = refundSourceBillId,
        status = status,
        splitRequested = splitRequested,
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_000_000L,
    )

    private val assets = listOf(
        AssetInfo(id = 1L, name = "现金", assetCategory = "FUND", currency = "CNY"),
        AssetInfo(id = 2L, name = "招行信用卡", assetCategory = "CREDIT_CARD", currency = "CNY"),
    )

    @Test
    fun `ordinary expense with category is ready`() {
        val item = capture(id = "expense-ready", billType = LocalBillType.TYPE_EXPENSE)
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertEquals(1, plan.ready.size)
        assertEquals("expense-ready", plan.ready.single().id)
        assertEquals(1_000L, plan.expenseCents)
        assertEquals(0L, plan.incomeCents)
        assertEquals(0L, plan.transferCents)
    }

    @Test
    fun `expense missing category goes to missingCategory`() {
        val item = capture(id = "expense-missing", billType = LocalBillType.TYPE_EXPENSE, categoryName = null)
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertTrue(plan.ready.isEmpty())
        assertEquals(1, plan.missingCategory.size)
        assertEquals("expense-missing", plan.missingCategory.single().id)
    }

    @Test
    fun `unlinked refund goes to unlinkedRefunds not ready`() {
        val item = capture(
            id = "refund-unlinked",
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            categoryName = null,
            refundSourceBillId = null,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertTrue(plan.ready.isEmpty())
        assertEquals(1, plan.unlinkedRefunds.size)
        assertEquals("refund-unlinked", plan.unlinkedRefunds.single().id)
        assertEquals(1_000L, plan.incomeCents)
    }

    @Test
    fun `linked refund with source is ready`() {
        val item = capture(
            id = "refund-linked",
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            categoryName = null,
            refundSourceBillId = 99L,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertEquals(1, plan.ready.size)
        assertTrue(plan.unlinkedRefunds.isEmpty())
    }

    @Test
    fun `complete transfer is transfersReady`() {
        val item = capture(
            id = "transfer-ok",
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_NORMAL,
            categoryName = null,
            assetName = "现金",
            toAssetName = "招行信用卡",
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertEquals(1, plan.transfersReady.size)
        assertEquals("transfer-ok", plan.transfersReady.single().id)
        assertTrue(plan.transfersIncomplete.isEmpty())
        assertEquals(1_000L, plan.transferCents)
    }

    @Test
    fun `transfer missing target is incomplete`() {
        val item = capture(
            id = "transfer-no-target",
            billType = LocalBillType.TYPE_TRANSFER,
            categoryName = null,
            assetName = "现金",
            toAssetName = null,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertTrue(plan.transfersReady.isEmpty())
        assertEquals(1, plan.transfersIncomplete.size)
    }

    @Test
    fun `transfer currency mismatch is incomplete`() {
        val usdAssets = listOf(
            AssetInfo(id = 1L, name = "现金", assetCategory = "FUND", currency = "USD"),
            AssetInfo(id = 2L, name = "招行信用卡", assetCategory = "CREDIT_CARD", currency = "USD"),
        )
        val item = capture(
            id = "transfer-usd-mismatch",
            billType = LocalBillType.TYPE_TRANSFER,
            categoryName = null,
            assetName = "现金",
            toAssetName = "招行信用卡",
            currency = "CNY",
        )
        val plan = PendingImportPlanner.plan(listOf(item), usdAssets, assetFeatureEnabled = true)
        assertTrue(plan.transfersReady.isEmpty())
        assertEquals(1, plan.transfersIncomplete.size)
    }

    @Test
    fun `possible duplicate is not ready`() {
        val item = capture(
            id = "possible-dup",
            billType = LocalBillType.TYPE_EXPENSE,
            status = CaptureStatus.POSSIBLE_DUPLICATE,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertTrue(plan.ready.isEmpty())
        assertEquals(1, plan.possibleDuplicates.size)
    }

    @Test
    fun `split requested goes to splits`() {
        val item = capture(
            id = "split-item",
            billType = LocalBillType.TYPE_EXPENSE,
            splitRequested = true,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertTrue(plan.ready.isEmpty())
        assertEquals(1, plan.splits.size)
        assertEquals(1_000L, plan.expenseCents)
    }

    @Test
    fun `expense without account is ready`() {
        val item = capture(
            id = "expense-no-account",
            billType = LocalBillType.TYPE_EXPENSE,
            assetName = null,
            paymentMethodRaw = null,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertEquals(1, plan.ready.size)
        assertEquals("expense-no-account", plan.ready.single().id)
        assertTrue(plan.blocked.isEmpty())
    }

    @Test
    fun `linked refund without account is ready`() {
        val item = capture(
            id = "refund-no-account",
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            categoryName = null,
            refundSourceBillId = 99L,
            assetName = null,
            paymentMethodRaw = null,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertEquals(1, plan.ready.size)
        assertTrue(plan.blocked.isEmpty())
    }

    @Test
    fun `currency mismatch goes to blocked`() {
        val usdAssets = listOf(
            AssetInfo(id = 1L, name = "现金", assetCategory = "FUND", currency = "USD"),
            AssetInfo(id = 2L, name = "招行信用卡", assetCategory = "CREDIT_CARD", currency = "USD"),
        )
        val item = capture(
            id = "expense-usd-mismatch",
            billType = LocalBillType.TYPE_EXPENSE,
            assetName = "现金",
            currency = "CNY",
        )
        val plan = PendingImportPlanner.plan(listOf(item), usdAssets, assetFeatureEnabled = true)
        assertTrue(plan.ready.isEmpty())
        assertEquals(1, plan.blocked.size)
        assertEquals("expense-usd-mismatch", plan.blocked.single().id)
    }

    @Test
    fun `zero amount goes to blocked`() {
        val item = capture(
            id = "expense-zero",
            billType = LocalBillType.TYPE_EXPENSE,
            amountCents = 0L,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertTrue(plan.ready.isEmpty())
        assertEquals(1, plan.blocked.size)
    }

    @Test
    fun `legacy type 3 counts into transferCents and transfers`() {
        val item = capture(
            id = "legacy-3",
            billType = LocalBillType.TYPE_REPAYMENT,
            subType = LocalBillType.SUBTYPE_NORMAL,
            categoryName = null,
            assetName = "现金",
            toAssetName = "招行信用卡",
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertEquals(1_000L, plan.transferCents)
        assertEquals(0L, plan.expenseCents)
        assertEquals(1, plan.transfersReady.size)
    }

    @Test
    fun `batch transfer ready shares planner core conditions`() {
        assertTrue(
            PendingImportPlanner.isTransferBatchReady(
                amountCents = 1_000L,
                fromAssetName = "微信零钱",
                toAssetName = "招商银行",
            ),
        )
        assertTrue(
            !PendingImportPlanner.isTransferBatchReady(
                amountCents = 0L,
                fromAssetName = "微信零钱",
                toAssetName = "招商银行",
            ),
        )
        assertTrue(
            !PendingImportPlanner.isTransferBatchReady(
                amountCents = 1_000L,
                fromAssetName = "微信零钱",
                toAssetName = null,
            ),
        )
        assertTrue(
            !PendingImportPlanner.isTransferBatchReady(
                amountCents = 1_000L,
                fromAssetName = "现金",
                toAssetName = "现金",
            ),
        )
    }

    @Test
    fun `converted normal income without category is missing not ready`() {
        // 退款转普通收入后：退款标记已清（subType 普通、无需关联），分类仍空必须进 missingCategory。
        val item = capture(
            id = "converted-income",
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_NORMAL,
            needsRefundLink = false,
            categoryName = null,
            refundSourceBillId = null,
        )
        val plan = PendingImportPlanner.plan(listOf(item), assets, assetFeatureEnabled = true)
        assertTrue(plan.ready.isEmpty())
        assertEquals(1, plan.missingCategory.size)
        assertEquals("converted-income", plan.missingCategory.single().id)
    }
}
