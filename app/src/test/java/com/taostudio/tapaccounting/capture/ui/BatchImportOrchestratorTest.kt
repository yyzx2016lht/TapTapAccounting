package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.contract.AssetInfo
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切片 3：批量导入编排决策（分组 / 缺分类拦截 / 就绪口径对齐）。
 *
 * 锁定三条红线：
 * - P1-3：就绪计数与 [PendingImportPlanner.plan] 同口径（本对象只读分桶，不重算）；
 * - P1-4：有备注也不能替代分类，缺分类一律拦截；
 * - P0-4：未链退款禁止按普通收入落账。
 * 手写假数据，不包含真实账单。
 */
class BatchImportOrchestratorTest {

    private var seq = 0

    private fun capture(
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        categoryName: String? = "餐饮",
        note: String? = null,
        assetName: String? = "微信零钱",
        paymentMethodRaw: String? = null,
        toAssetName: String? = null,
        amountCents: Long? = 1000L,
        needsRefundLink: Boolean = false,
        refundSourceBillId: Long? = null,
        splitRequested: Boolean = false,
        status: String = CaptureStatus.PENDING,
    ): PaymentCapture {
        seq += 1
        return PaymentCapture(
            id = "cap-$seq",
            source = "WECHAT",
            sourceTxnId = null,
            amountCents = amountCents,
            currency = "CNY",
            merchant = "商户",
            categoryName = categoryName,
            paymentMethodRaw = paymentMethodRaw,
            assetName = assetName,
            toAssetName = toAssetName,
            billType = billType,
            subType = subType,
            needsRefundLink = needsRefundLink,
            refundSourceBillId = refundSourceBillId,
            paidAt = 100000L,
            capturedAt = 100000L,
            bookName = "日常账本",
            note = note,
            status = status,
            needsAmount = false,
            rawJson = null,
            ruleVersion = null,
            sourceAppVersion = null,
            excludeFromStats = false,
            splitRequested = splitRequested,
            groupId = null,
            channel = "微信支付",
            createdAt = 100000L,
            updatedAt = 100000L,
        )
    }

    // ── selectAiClassifyTargets ──

    @Test
    fun `ai targets only noted uncategorized non-transfer non-refund`() {
        val noted = capture(categoryName = null, note = "午饭")
        val noNote = capture(categoryName = null, note = null)
        val blankNote = capture(categoryName = null, note = "  ")
        val categorized = capture(categoryName = "餐饮", note = "午饭")
        val transfer = capture(
            billType = LocalBillType.TYPE_TRANSFER, toAssetName = "招行",
            categoryName = null, note = "还款",
        )
        val refund = capture(
            billType = LocalBillType.TYPE_INCOME, subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true, categoryName = null, note = "退款",
        )
        val refundByFlag = capture(
            categoryName = null, note = "退款到账", needsRefundLink = true,
        )
        val split = capture(categoryName = null, note = "聚餐", splitRequested = true)

        val targets = BatchImportOrchestrator.selectAiClassifyTargets(
            listOf(noted, noNote, blankNote, categorized, transfer, refund, refundByFlag, split),
        )
        assertEquals(listOf(noted.id), targets.map { it.id })
    }

    // ── partitionUnmappedAssets ──

    @Test
    fun `asset guard partitions by asset presence with linked refund exempt`() {
        val withAsset = capture(assetName = "微信零钱")
        val blankAsset = capture(assetName = null, paymentMethodRaw = null)
        val rawOnly = capture(assetName = null, paymentMethodRaw = "招商银行")
        val linkedRefundNoAsset = capture(
            billType = LocalBillType.TYPE_INCOME, subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true, refundSourceBillId = 7L,
            assetName = null, paymentMethodRaw = null, categoryName = null,
        )
        val unlinkedRefundNoAsset = capture(
            billType = LocalBillType.TYPE_INCOME, subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true, refundSourceBillId = null,
            assetName = null, paymentMethodRaw = null, categoryName = null,
        )

        val guard = BatchImportOrchestrator.partitionUnmappedAssets(
            listOf(withAsset, blankAsset, rawOnly, linkedRefundNoAsset, unlinkedRefundNoAsset),
        )
        // 已链退款豁免（分类继承原账单）；未链退款仍要求绑定资产。
        assertEquals(setOf(blankAsset.id, unlinkedRefundNoAsset.id), guard.unmapped.map { it.id }.toSet())
        assertEquals(
            setOf(withAsset.id, rawOnly.id, linkedRefundNoAsset.id),
            guard.readyWithAsset.map { it.id }.toSet(),
        )
    }

    // ── splitSkipBuckets：与 PendingImportPlanner 同口径 ──

    @Test
    fun `skip buckets mirror planner buckets one to one`() {
        val ready = capture(categoryName = "餐饮")
        val noNoteMissing = capture(categoryName = null, note = null)
        val notedMissing = capture(categoryName = null, note = "打车")
        val unlinkedRefund = capture(
            billType = LocalBillType.TYPE_INCOME, subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true, categoryName = null,
        )
        val transferIncomplete = capture(
            billType = LocalBillType.TYPE_TRANSFER, toAssetName = null, categoryName = null,
        )
        val items = listOf(ready, noNoteMissing, notedMissing, unlinkedRefund, transferIncomplete)

        val plan = PendingImportPlanner.plan(items, assets = emptyList(), assetFeatureEnabled = true)
        val buckets = BatchImportOrchestrator.splitSkipBuckets(plan)

        assertEquals(plan.ready.map { it.id }, buckets.ready.map { it.id })
        assertEquals(plan.unlinkedRefunds.map { it.id }, buckets.unlinkedRefunds.map { it.id })
        assertEquals(plan.transfersIncomplete.map { it.id }, buckets.transfersIncomplete.map { it.id })
        assertEquals(plan.transfersReady.map { it.id }, buckets.transfersReady.map { it.id })
        assertEquals(plan.possibleDuplicates.map { it.id }, buckets.possibleDuplicates.map { it.id })
        assertEquals(plan.splits.map { it.id }, buckets.splits.map { it.id })
        assertEquals(plan.blocked.map { it.id }, buckets.blocked.map { it.id })
        // 缺分类再按有无备注拆两类，不丢不重。
        assertEquals(
            plan.missingCategory.map { it.id }.toSet(),
            (buckets.noNoteSkipped + buckets.noteMissingForPrompt).map { it.id }.toSet(),
        )
        assertEquals(listOf(noNoteMissing.id), buckets.noNoteSkipped.map { it.id })
        assertEquals(listOf(notedMissing.id), buckets.noteMissingForPrompt.map { it.id })
    }

    @Test
    fun `batch readiness alignment counts ready plus transfersReady only`() {
        val ready = capture(categoryName = "餐饮")
        val transferReady = capture(
            billType = LocalBillType.TYPE_TRANSFER, toAssetName = "招行",
            categoryName = null, assetName = "微信零钱",
        )
        val unlinkedRefund = capture(
            billType = LocalBillType.TYPE_INCOME, subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true, categoryName = "退款",
        )
        val items = listOf(ready, transferReady, unlinkedRefund)
        val assets = listOf(
            AssetInfo(id = 1L, name = "微信零钱", currency = "CNY"),
            AssetInfo(id = 2L, name = "招行", currency = "CNY"),
        )
        val plan = PendingImportPlanner.plan(items, assets = assets, assetFeatureEnabled = true)
        val buckets = BatchImportOrchestrator.splitSkipBuckets(plan)

        // 未链退款即使带分类也不计入就绪（OverlayBatchReadyTest 同口径）。
        assertTrue(buckets.ready.map { it.id }.contains(ready.id))
        assertTrue(buckets.transfersReady.map { it.id }.contains(transferReady.id))
        assertEquals(listOf(unlinkedRefund.id), buckets.unlinkedRefunds.map { it.id })
        assertFalse(buckets.ready.map { it.id }.contains(unlinkedRefund.id))
    }

    // ── isBlockedByMissingCategory（P1-4：备注不能替代分类） ──

    @Test
    fun `missing category blocks even when note present`() {
        assertTrue(
            BatchImportOrchestrator.isBlockedByMissingCategory(
                type = LocalBillType.TYPE_EXPENSE,
                isRefund = false,
                asNormalIncome = false,
                categoryName = null,
            )
        )
        assertTrue(
            BatchImportOrchestrator.isBlockedByMissingCategory(
                type = LocalBillType.TYPE_INCOME,
                isRefund = false,
                asNormalIncome = false,
                categoryName = "  ",
            )
        )
    }

    @Test
    fun `categorized income and expense are not blocked`() {
        assertFalse(
            BatchImportOrchestrator.isBlockedByMissingCategory(
                type = LocalBillType.TYPE_EXPENSE,
                isRefund = false,
                asNormalIncome = false,
                categoryName = "餐饮",
            )
        )
        assertFalse(
            BatchImportOrchestrator.isBlockedByMissingCategory(
                type = LocalBillType.TYPE_INCOME,
                isRefund = false,
                asNormalIncome = true,
                categoryName = "工资",
            )
        )
    }

    @Test
    fun `effective refund is exempt but converted income is not`() {
        // 退款有效（分类继承原账单）→ 不拦截。
        assertFalse(
            BatchImportOrchestrator.isBlockedByMissingCategory(
                type = LocalBillType.TYPE_INCOME,
                isRefund = true,
                asNormalIncome = false,
                categoryName = null,
            )
        )
        // 转为普通收入后按普通收入校验：缺分类仍拦。
        assertTrue(
            BatchImportOrchestrator.isBlockedByMissingCategory(
                type = LocalBillType.TYPE_INCOME,
                isRefund = true,
                asNormalIncome = true,
                categoryName = null,
            )
        )
    }

    @Test
    fun `transfer types are never blocked by category`() {
        assertFalse(
            BatchImportOrchestrator.isBlockedByMissingCategory(
                type = LocalBillType.TYPE_TRANSFER,
                isRefund = false,
                asNormalIncome = false,
                categoryName = null,
            )
        )
    }

    // ── shouldBlockUnlinkedRefundImport（P0-4） ──

    @Test
    fun `unlinked refund blocks import unless converted to normal income`() {
        val unlinked = capture(
            billType = LocalBillType.TYPE_INCOME, subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true, categoryName = null,
        )
        val linked = capture(
            billType = LocalBillType.TYPE_INCOME, subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true, refundSourceBillId = 11L, categoryName = null,
        )
        val normal = capture(categoryName = "餐饮")

        assertTrue(BatchImportOrchestrator.shouldBlockUnlinkedRefundImport(unlinked, false))
        assertFalse(BatchImportOrchestrator.shouldBlockUnlinkedRefundImport(unlinked, true))
        assertFalse(BatchImportOrchestrator.shouldBlockUnlinkedRefundImport(linked, false))
        assertFalse(BatchImportOrchestrator.shouldBlockUnlinkedRefundImport(normal, false))
    }

    // ── isEmptyResult ──

    @Test
    fun `empty result only when every bucket is empty`() {
        val plan = PendingImportPlanner.plan(emptyList(), emptyList(), true)
        val empty = BatchImportOrchestrator.splitSkipBuckets(plan)
        assertTrue(BatchImportOrchestrator.isEmptyResult(emptyList(), emptyList(), empty))

        val ready = capture(categoryName = "餐饮")
        val nonEmpty = empty.copy(unlinkedRefunds = listOf(ready))
        assertFalse(BatchImportOrchestrator.isEmptyResult(listOf(ready), emptyList(), empty))
        assertFalse(BatchImportOrchestrator.isEmptyResult(emptyList(), emptyList(), nonEmpty))
    }

    // ── shouldSkipTransferConfirmBeforeDirectImport ──

    @Test
    fun `transfer with distinct non-empty from and to assets skips confirm sheet`() {
        val transfer = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_NORMAL,
            assetName = "微信零钱",
            toAssetName = "招商银行",
            amountCents = 5000L,
            categoryName = null,
        )
        val repayment = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_REPAYMENT,
            assetName = null,
            paymentMethodRaw = "储蓄卡(1234)",
            toAssetName = "招商银行信用卡",
            amountCents = 10000L,
            categoryName = null,
        )

        assertTrue(BatchImportOrchestrator.shouldSkipTransferConfirmBeforeDirectImport(transfer))
        assertTrue(BatchImportOrchestrator.shouldSkipTransferConfirmBeforeDirectImport(repayment))
    }

    @Test
    fun `transfer missing from, missing to, same normalized account, or invalid amount still requires confirm sheet`() {
        val missingFrom = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = null,
            paymentMethodRaw = null,
            toAssetName = "招商银行",
            categoryName = null,
        )
        val missingTo = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = "微信零钱",
            toAssetName = null,
            categoryName = null,
        )
        val sameNormalized = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = "招商银行(1234)",
            toAssetName = "招商银行",
            categoryName = null,
        )
        val zeroAmount = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            assetName = "微信零钱",
            toAssetName = "招商银行",
            amountCents = 0L,
            categoryName = null,
        )

        assertFalse(BatchImportOrchestrator.shouldSkipTransferConfirmBeforeDirectImport(missingFrom))
        assertFalse(BatchImportOrchestrator.shouldSkipTransferConfirmBeforeDirectImport(missingTo))
        assertFalse(BatchImportOrchestrator.shouldSkipTransferConfirmBeforeDirectImport(sameNormalized))
        assertFalse(BatchImportOrchestrator.shouldSkipTransferConfirmBeforeDirectImport(zeroAmount))
    }
}
