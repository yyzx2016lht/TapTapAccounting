package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.PaymentCapture

/**
 * 待记批量导入编排的纯决策内核（无 Android 依赖，可 JVM 单测）。
 *
 * 由 `PendingListActivity` 抽取，只搬“决策”，不碰 View 构建 / 对话框 / 协程时序：
 * - [selectAiClassifyTargets] ↔ `classifyPendingWithAi` 与 `batchImportWithMissing` 内两处
 *   逐字相同的 AI 目标过滤（有备注、缺分类、非拆分、非转账、非退款）；
 * - [partitionUnmappedAssets] ↔ `confirmAndBatchImport` 的资产守卫分区
 *   （已链退款豁免资产检查，分类由原账单继承）；
 * - [splitSkipBuckets] ↔ `batchImportWithMissing` 对 `currentPlan(freshItems)` 的分桶拆分；
 * - [isEmptyResult] ↔ `showBatchResultPanel` 首个空态分支；
 * - [isBlockedByMissingCategory] ↔ `directImport` P1-4 缺分类拦截
 *   （备注不能替代分类，有备注无分类先拦并弹分类器）；
 * - [shouldBlockUnlinkedRefundImport] ↔ `directImport` P0-4 未链退款拦截，
 *   直接委托 [RefundLinkController]（`toImportBill(asNormalIncome)` 独立分支不受影响）。
 *
 * 绝不能变的不变量：
 * - 批量就绪计数与 [PendingImportPlanner.plan]/[PendingImportPlanner.isTransferBatchReady]
 *   同口径（`OverlayBatchReadyTest` 锁死）；本对象只读 plan 分桶，不重算口径。
 * - `noteSaveJobs` 防抖 + `refreshSinglePendingCard` 局部刷新时序仍在 Activity 侧，原样不动。
 */
object BatchImportOrchestrator {

    /**
     * AI 归类目标：有备注、缺分类、非拆分、非转账、非退款。
     * 两处原实现逐字相同，收敛到此一处。
     */
    fun selectAiClassifyTargets(items: List<PaymentCapture>): List<PaymentCapture> =
        items.filter {
            !it.splitRequested &&
                !it.note.isNullOrBlank() &&
                it.categoryName.isNullOrBlank() &&
                !CaptureTypeRules.isTransferLike(it.billType, it.subType) &&
                !RefundLinkController.isRefundCapture(it)
        }

    /** 资产守卫分区结果：待绑定的 vs 已可走批量（已链退款豁免，视为已就绪）。 */
    data class AssetGuard(
        val unmapped: List<PaymentCapture>,
        val readyWithAsset: List<PaymentCapture>,
    )

    /**
     * 资产守卫分区（原 `confirmAndBatchImport` 口径）：
     * 未链退款不豁免（仍要求绑定资产后再入账，或走“仅入账已绑定”）。
     */
    fun partitionUnmappedAssets(readyItems: List<PaymentCapture>): AssetGuard {
        val unmapped = readyItems.filter { item ->
            !RefundLinkController.isLinkedRefund(item) &&
                (item.assetName ?: item.paymentMethodRaw).isNullOrBlank()
        }
        val unmappedIds = unmapped.map { it.id }.toSet()
        return AssetGuard(
            unmapped = unmapped,
            readyWithAsset = readyItems.filterNot { it.id in unmappedIds },
        )
    }

    /** 批量结果分桶（原 `batchImportWithMissing` 对 freshPlan 的拆分口径）。 */
    data class SkipBuckets(
        val ready: List<PaymentCapture>,
        val noNoteSkipped: List<PaymentCapture>,
        val noteMissingForPrompt: List<PaymentCapture>,
        val unlinkedRefunds: List<PaymentCapture>,
        val transfersIncomplete: List<PaymentCapture>,
        val transfersReady: List<PaymentCapture>,
        val possibleDuplicates: List<PaymentCapture>,
        val splits: List<PaymentCapture>,
        val blocked: List<PaymentCapture>,
    )

    /** 按 plan 分桶拆出跳过集合（缺分类再按有无备注拆两类，原实现口径）。 */
    fun splitSkipBuckets(plan: PendingImportPlanner.Plan): SkipBuckets {
        val allMissing = plan.missingCategory
        return SkipBuckets(
            ready = plan.ready,
            noNoteSkipped = allMissing.filter { it.note.isNullOrBlank() },
            noteMissingForPrompt = allMissing.filter { !it.note.isNullOrBlank() },
            unlinkedRefunds = plan.unlinkedRefunds,
            transfersIncomplete = plan.transfersIncomplete,
            transfersReady = plan.transfersReady,
            possibleDuplicates = plan.possibleDuplicates,
            splits = plan.splits,
            blocked = plan.blocked,
        )
    }

    /**
     * 结果面板空态（原 `showBatchResultPanel` 首个 if 口径）。
     * 全空 → 不弹面板，Toast“没有可入账的账单”。
     */
    fun isEmptyResult(
        importedItems: List<PaymentCapture>,
        failedItems: List<Pair<PaymentCapture, String?>>,
        buckets: SkipBuckets,
    ): Boolean = isEmptyResult(
        importedCount = importedItems.size,
        failedCount = failedItems.size,
        noNoteSkippedCount = buckets.noNoteSkipped.size,
        noteMissingCount = buckets.noteMissingForPrompt.size,
        unlinkedRefundsCount = buckets.unlinkedRefunds.size,
        transfersIncompleteCount = buckets.transfersIncomplete.size,
        transfersReadyCount = buckets.transfersReady.size,
        possibleDuplicatesCount = buckets.possibleDuplicates.size,
        splitsCount = buckets.splits.size,
        blockedCount = buckets.blocked.size,
    )

    /** 按计数的空态判定（供尚未组出 [SkipBuckets] 的面板入口复用，同口径）。 */
    fun isEmptyResult(
        importedCount: Int,
        failedCount: Int,
        noNoteSkippedCount: Int,
        noteMissingCount: Int,
        unlinkedRefundsCount: Int,
        transfersIncompleteCount: Int,
        transfersReadyCount: Int,
        possibleDuplicatesCount: Int,
        splitsCount: Int,
        blockedCount: Int,
    ): Boolean =
        importedCount == 0 && failedCount == 0 &&
            noNoteSkippedCount == 0 && noteMissingCount == 0 && unlinkedRefundsCount == 0 &&
            transfersIncompleteCount == 0 && transfersReadyCount == 0 &&
            possibleDuplicatesCount == 0 && splitsCount == 0 && blockedCount == 0

    /**
     * P1-4：单笔导入是否因缺分类拦截（原 `directImport` 口径）。
     * 退款有效（未转普通收入）豁免（分类继承原账单）；转账/还款不拦截；
     * 其余收支缺分类一律拦截——有备注也不能替代分类直接写库。
     *
     * @param type 归一化后的主类型（原 `directImport` 的 `type` 局部变量）。
     * @param isRefund 归一化前是否为退款形态（原 `refund` 局部变量）。
     * @param asNormalIncome 是否显式走“转为普通收入”。
     */
    fun isBlockedByMissingCategory(
        type: Int,
        isRefund: Boolean,
        asNormalIncome: Boolean,
        categoryName: String?,
    ): Boolean {
        val effectiveRefund = isRefund && !asNormalIncome
        if (effectiveRefund) return false
        if (type != LocalBillType.TYPE_EXPENSE && type != LocalBillType.TYPE_INCOME) return false
        return categoryName.isNullOrBlank()
    }

    /**
     * P0-4：单笔导入是否因未链退款拦截（原 `directImport` 口径）。
     * 直接委托 [RefundLinkController]，与待记退款链同口径。
     */
    fun shouldBlockUnlinkedRefundImport(item: PaymentCapture, asNormalIncome: Boolean): Boolean =
        RefundLinkController.shouldBlockUnlinkedRefundImport(item, asNormalIncome)

    /**
     * 待记页转账/还款「直接入账」是否跳过二次确认弹层：
     * 转出账户与转入账户都非空、金额 > 0，且经 [CaptureTypeRules.normalizeAssetKey]
     * 归一化后不是同一账户时直接落账；缺转出、缺转入或同一账户仍需弹确认/补选面板。
     */
    fun shouldSkipTransferConfirmBeforeDirectImport(item: PaymentCapture): Boolean {
        val from = item.assetName?.takeIf { it.isNotBlank() } ?: item.paymentMethodRaw
        val to = item.toAssetName
        if (!PendingImportPlanner.isTransferBatchReady(item.amountCents, from, to)) return false
        val fromKey = CaptureTypeRules.normalizeAssetKey(from)
        val toKey = CaptureTypeRules.normalizeAssetKey(to)
        return fromKey.isNotEmpty() && toKey.isNotEmpty() && fromKey != toKey
    }
}
