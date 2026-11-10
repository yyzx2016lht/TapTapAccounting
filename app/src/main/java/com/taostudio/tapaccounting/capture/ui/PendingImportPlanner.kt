package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.contract.AssetInfo
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.PaymentCapture

/**
 * 待记页入账分桶的单一口径（纯 Kotlin，无 Android UI 依赖）。
 *
 * 待记页顶部统计、一键入账按钮、批量入账入口共用本文件，不要再各写一套
 * `categoryName.isNullOrBlank()` / `billType == 2` 的判断。
 */
object PendingImportPlanner {

    data class Plan(
        val ready: List<PaymentCapture>,
        val transfersReady: List<PaymentCapture>,
        val transfersIncomplete: List<PaymentCapture>,
        val missingCategory: List<PaymentCapture>,
        val unlinkedRefunds: List<PaymentCapture>,
        val possibleDuplicates: List<PaymentCapture>,
        val splits: List<PaymentCapture>,
        val blocked: List<PaymentCapture>,
        val expenseCents: Long,
        val incomeCents: Long,
        val transferCents: Long,
    )

    fun plan(
        items: List<PaymentCapture>,
        assets: List<AssetInfo>,
        assetFeatureEnabled: Boolean = true,
    ): Plan {
        val assetsByName = buildMap {
            for (asset in assets) {
                val key = asset.name.trim()
                if (key.isNotEmpty() && !containsKey(key)) {
                    put(key, asset)
                }
            }
        }

        var expenseCents = 0L
        var incomeCents = 0L
        var transferCents = 0L
        for (item in items) {
            val amount = item.amountCents ?: 0L
            when {
                CaptureTypeRules.isTransferLike(item.billType, item.subType) -> transferCents += amount
                CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink) -> incomeCents += amount
                item.billType == null || item.billType == LocalBillType.TYPE_EXPENSE ->
                    expenseCents += amount
                item.billType == LocalBillType.TYPE_INCOME -> incomeCents += amount
                else -> Unit
            }
        }

        val ready = mutableListOf<PaymentCapture>()
        val transfersReady = mutableListOf<PaymentCapture>()
        val transfersIncomplete = mutableListOf<PaymentCapture>()
        val missingCategory = mutableListOf<PaymentCapture>()
        val unlinkedRefunds = mutableListOf<PaymentCapture>()
        val possibleDuplicates = mutableListOf<PaymentCapture>()
        val splits = mutableListOf<PaymentCapture>()
        val blocked = mutableListOf<PaymentCapture>()

        for (item in items) {
            if (item.splitRequested) {
                splits += item
                continue
            }
            if (item.status == CaptureStatus.POSSIBLE_DUPLICATE) {
                possibleDuplicates += item
                continue
            }
            if (CaptureTypeRules.isTransferLike(item.billType, item.subType)) {
                if (isTransferReady(item, assetsByName, assetFeatureEnabled)) {
                    transfersReady += item
                } else {
                    transfersIncomplete += item
                }
                continue
            }
            val isRefund = CaptureTypeRules.isRefundLike(item.subType, item.needsRefundLink)
            if (isRefund && (item.refundSourceBillId ?: 0L) <= 0L) {
                unlinkedRefunds += item
                continue
            }
            if (CaptureTypeRules.needsCategory(
                    billType = item.billType,
                    subType = item.subType,
                    needsRefundLink = item.needsRefundLink,
                    categoryName = item.categoryName,
                    refundSourceBillId = item.refundSourceBillId,
                )
            ) {
                missingCategory += item
                continue
            }
            if (isBlocked(item, assetsByName)) {
                blocked += item
            } else {
                ready += item
            }
        }

        return Plan(
            ready = ready,
            transfersReady = transfersReady,
            transfersIncomplete = transfersIncomplete,
            missingCategory = missingCategory,
            unlinkedRefunds = unlinkedRefunds,
            possibleDuplicates = possibleDuplicates,
            splits = splits,
            blocked = blocked,
            expenseCents = expenseCents,
            incomeCents = incomeCents,
            transferCents = transferCents,
        )
    }

    private fun isBlocked(
        item: PaymentCapture,
        assetsByName: Map<String, AssetInfo>,
    ): Boolean {
        if ((item.amountCents ?: 0L) <= 0L) return true
        if (assetsByName.isNotEmpty()) {
            val source = (item.assetName ?: item.paymentMethodRaw)?.trim().orEmpty()
            if (source.isNotEmpty()) {
                val asset = assetsByName[source]
                if (asset != null) {
                    val currency = item.currency.trim().ifBlank { "CNY" }
                    val assetCurrency = asset.currency.trim().ifBlank { "CNY" }
                    if (!assetCurrency.equals(currency, ignoreCase = true)) return true
                }
            }
        }
        return false
    }

    /**
     * 转账批量就绪的核心三条件（金额>0、转出/转入齐全、转出≠转入）。
     *
     * 待记页 [isTransferReady]、悬浮窗批量和气泡准入都共用本口径，不再各写一套：
     * - 悬浮窗没有资产表做币种校验，只用本函数判批量入账，币种等细节交给导入层校验；
     * - 待记页 [isTransferReady] 在本函数之上再叠加资产功能开关和币种校验，分桶更严。
     */
    fun isTransferBatchReady(
        amountCents: Long?,
        fromAssetName: String?,
        toAssetName: String?,
    ): Boolean {
        if ((amountCents ?: 0L) <= 0L) return false
        val from = fromAssetName?.trim().orEmpty()
        val to = toAssetName?.trim().orEmpty()
        if (from.isEmpty() || to.isEmpty()) return false
        if (from == to) return false
        return true
    }

    private fun isTransferReady(
        item: PaymentCapture,
        assetsByName: Map<String, AssetInfo>,
        assetFeatureEnabled: Boolean,
    ): Boolean {
        if (!assetFeatureEnabled) return false
        if (!isTransferBatchReady(
                amountCents = item.amountCents,
                fromAssetName = item.assetName ?: item.paymentMethodRaw,
                toAssetName = item.toAssetName,
            )
        ) return false
        val source = (item.assetName ?: item.paymentMethodRaw)?.trim().orEmpty()
        val target = item.toAssetName?.trim().orEmpty()
        val sourceAsset = assetsByName[source]
        val targetAsset = assetsByName[target]
        if (sourceAsset != null && targetAsset != null) {
            if (sourceAsset.id == targetAsset.id) return false
        } else if (source == target) {
            return false
        }
        if (assetsByName.isNotEmpty()) {
            val currency = item.currency.trim().ifBlank { "CNY" }
            if (sourceAsset != null) {
                val sourceCurrency = sourceAsset.currency.trim().ifBlank { "CNY" }
                if (!sourceCurrency.equals(currency, ignoreCase = true)) return false
            }
            if (targetAsset != null) {
                val targetCurrency = targetAsset.currency.trim().ifBlank { "CNY" }
                if (!targetCurrency.equals(currency, ignoreCase = true)) return false
            }
        }
        return true
    }
}
