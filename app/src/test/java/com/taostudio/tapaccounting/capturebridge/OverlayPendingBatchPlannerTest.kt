package com.taostudio.tapaccounting.capturebridge

import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.ui.PendingImportPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 批量分桶纯函数：锁定 P1-3 批量就绪计数与 P0-4 未关联退款守卫，
 * 口径必须与 [PendingImportPlanner] 一致。
 */
class OverlayPendingBatchPlannerTest {

    private fun item(
        id: String,
        amountCents: Long = 1000L,
        categoryName: String? = "三餐",
        note: String? = null,
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink: Boolean = false,
        refundSourceBillId: Long? = null,
        assetName: String? = "微信",
        toAssetName: String? = null,
    ) = CapturePluginClient.PendingCaptureItem(
        id = id,
        source = "wechat",
        amountCents = amountCents,
        currency = "CNY",
        merchant = null,
        categoryName = categoryName,
        paymentMethodRaw = assetName,
        assetName = assetName,
        toAssetName = toAssetName,
        paidAt = 0L,
        bookName = null,
        note = note,
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        refundSourceBillId = refundSourceBillId,
        status = "pending",
    )

    private fun isRefund(item: CapturePluginClient.PendingCaptureItem): Boolean =
        CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink)

    private fun isTransfer(item: CapturePluginClient.PendingCaptureItem): Boolean =
        CaptureTypeRules.isTransferLike(item.billType, item.subType)

    private fun isTransferReady(item: CapturePluginClient.PendingCaptureItem): Boolean =
        PendingImportPlanner.isTransferBatchReady(
            amountCents = item.amountCents,
            fromAssetName = item.displayAsset(),
            toAssetName = item.toAssetName,
        )

    private fun isBatchReady(item: CapturePluginClient.PendingCaptureItem): Boolean {
        if (item.amountCents <= 0L) return false
        if (isTransfer(item)) return isTransferReady(item)
        return OverlayPendingCaptureController.isBatchReadyItemFor(
            categoryName = item.categoryName,
            isRefundItem = isRefund(item),
            refundSourceBillId = item.refundSourceBillId,
        )
    }

    private fun bucket(
        items: List<CapturePluginClient.PendingCaptureItem>,
        splitItemIds: Set<String> = emptySet(),
    ): OverlayPendingBatchBuckets = OverlayPendingBatchPlanner.bucket(
        items = items,
        splitItemIds = splitItemIds,
        isBatchReady = ::isBatchReady,
        isTransfer = ::isTransfer,
        isTransferBatchReady = ::isTransferReady,
        isRefund = ::isRefund,
    )

    @Test
    fun linkedRefundReadyWithoutCategory_butUnlinkedRefundNeverReady() {
        val linked = item(
            id = "linked",
            categoryName = null,
            needsRefundLink = true,
            refundSourceBillId = 42L,
        )
        val unlinkedWithCategory = item(
            id = "unlinked",
            categoryName = "工资",
            needsRefundLink = true,
            refundSourceBillId = 0L,
        )

        val result = bucket(listOf(linked, unlinkedWithCategory))

        assertEquals(listOf("linked"), result.categorized.map { it.id })
        assertEquals(listOf("unlinked"), result.unlinkedRefunds.map { it.id })
        assertFalse(result.categorized.any { it.id == "unlinked" })
        assertTrue(result.missingCategory.isEmpty())
    }

    @Test
    fun transferBuckets_readyOnlyWhenAmountAndBothSidesPresentAndDifferent() {
        val ready = item(
            id = "transfer-ready",
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_REPAYMENT,
            categoryName = null,
            assetName = "招行",
            toAssetName = "微信",
        )
        val sameSide = item(
            id = "transfer-same",
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_REPAYMENT,
            categoryName = null,
            assetName = "招行",
            toAssetName = "招行",
        )
        val missingTo = item(
            id = "transfer-missing",
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_REPAYMENT,
            categoryName = null,
            assetName = "招行",
            toAssetName = null,
        )

        val result = bucket(listOf(ready, sameSide, missingTo))

        assertEquals(listOf("transfer-ready"), result.categorized.map { it.id })
        assertEquals(
            listOf("transfer-same", "transfer-missing"),
            result.incompleteTransfers.map { it.id },
        )
        // 转账不进缺分类桶，避免被要求补分类。
        assertTrue(result.missingCategory.isEmpty())
    }

    @Test
    fun missingCategoryBucketOnlyNonTransferNonRefund() {
        val withNote = item(id = "note", categoryName = null, note = "便利店")
        val noNote = item(id = "empty-note", categoryName = null, note = null)

        val result = bucket(listOf(withNote, noNote))

        assertEquals(listOf("note", "empty-note"), result.missingCategory.map { it.id })
        assertTrue(result.categorized.isEmpty())
    }

    @Test
    fun zeroAmountExcludedFromMissingCategoryAndRoutedToInvalidAmount() {
        val zero = item(id = "zero", amountCents = 0L, categoryName = null, note = "x")
        val split = item(id = "split", amountCents = 0L, categoryName = "三餐")

        val result = bucket(listOf(zero, split), splitItemIds = setOf("split"))

        assertTrue(result.categorized.isEmpty())
        assertTrue(result.incompleteTransfers.isEmpty())
        assertTrue(result.unlinkedRefunds.isEmpty())
        assertTrue(result.missingCategory.isEmpty())
        assertEquals(listOf("zero"), result.invalidAmount.map { it.id })
    }

    @Test
    fun readyCountMatchesCategorizedAndExcludesSplitItems() {
        val ready = item(id = "ready")
        val missing = item(id = "missing", categoryName = null)
        val split = item(id = "split")

        val count = OverlayPendingBatchPlanner.readyCount(
            items = listOf(ready, missing, split),
            splitItemIds = setOf("split"),
            isBatchReady = ::isBatchReady,
        )

        assertEquals(1, count)
    }
}
