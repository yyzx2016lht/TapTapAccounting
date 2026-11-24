package com.taostudio.tapaccounting.capturebridge

import android.view.View
import android.widget.TextView
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.ui.PendingImportPlanner
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.UUID

/**
 * 批量入账分桶（纯函数，便于 JVM 单测）。
 *
 * 与待记页 [PendingImportPlanner] 同口径：
 * - 退款只有已关联原账单才进入 ready 桶；
 * - 转账/还款不看分类，只看金额与转出/转入是否齐全；
 * - 拆分中的条目从所有桶排除。
 */
internal data class OverlayPendingBatchBuckets(
    val categorized: List<CapturePluginClient.PendingCaptureItem>,
    val incompleteTransfers: List<CapturePluginClient.PendingCaptureItem>,
    val unlinkedRefunds: List<CapturePluginClient.PendingCaptureItem>,
    val missingCategory: List<CapturePluginClient.PendingCaptureItem>,
    val invalidAmount: List<CapturePluginClient.PendingCaptureItem> = emptyList(),
)

internal object OverlayPendingBatchPlanner {

    fun bucket(
        items: List<CapturePluginClient.PendingCaptureItem>,
        splitItemIds: Set<String>,
        isBatchReady: (CapturePluginClient.PendingCaptureItem) -> Boolean,
        isTransfer: (CapturePluginClient.PendingCaptureItem) -> Boolean,
        isTransferBatchReady: (CapturePluginClient.PendingCaptureItem) -> Boolean,
        isRefund: (CapturePluginClient.PendingCaptureItem) -> Boolean,
    ): OverlayPendingBatchBuckets {
        val active = items.filter { it.id !in splitItemIds }
        return OverlayPendingBatchBuckets(
            categorized = active.filter(isBatchReady),
            incompleteTransfers = active.filter { isTransfer(it) && !isTransferBatchReady(it) },
            unlinkedRefunds = active.filter { isRefund(it) && (it.refundSourceBillId ?: 0L) <= 0L },
            missingCategory = active.filter {
                it.amountCents > 0L && it.categoryName.isNullOrBlank() && !isTransfer(it) && !isRefund(it)
            },
            invalidAmount = active.filter {
                it.amountCents <= 0L && !isTransfer(it) && !(isRefund(it) && (it.refundSourceBillId ?: 0L) <= 0L)
            },
        )
    }

    fun readyCount(
        items: List<CapturePluginClient.PendingCaptureItem>,
        splitItemIds: Set<String>,
        isBatchReady: (CapturePluginClient.PendingCaptureItem) -> Boolean,
    ): Int = items.count { it.id !in splitItemIds && isBatchReady(it) }
}

/**
 * 批量就绪条 / AI 归类 / 一键入账及其结果浮层。
 *
 * 只负责批量流程与状态收口，列表 UI 交给 [OverlayPendingListRenderer]；
 * 所有 pending 数据仍是控制器里的同一份可变列表，避免双份状态漂移。
 */
internal class OverlayPendingBatchBarController(private val host: OverlayPendingCaptureController) {

    private val ctx get() = host.ctx

    fun openBatchDrawer() {
        if (host.pendingItems.isEmpty()) return
        host.formController.hideAmountKeypad()
        host.snapshotPendingDraftIfNeeded()
        host.isBatchDrawerOpen = true
        host.setSingleFormVisible(false)
        host.capturePanel?.visibility = View.VISIBLE
        host.renderBatchDrawer()
    }

    /**
     * 悬浮窗批量就绪：转账/还款不要求分类，只要金额>0 且转出/转入齐全且不同。
     * 核心三条件共用 [PendingImportPlanner.isTransferBatchReady]，和待记页分桶口径一致。
     */
    fun isTransferBatchReadyItem(item: CapturePluginClient.PendingCaptureItem): Boolean {
        if (!host.isTransferItem(item)) return false
        return PendingImportPlanner.isTransferBatchReady(
            amountCents = item.amountCents,
            fromAssetName = item.displayAsset(),
            toAssetName = item.toAssetName,
        )
    }

    /**
     * 悬浮窗批量就绪（与待记页 [PendingImportPlanner] 同一口径）：
     * - 转账/还款：金额>0 且转出/转入齐全且不同；
     * - 退款：只有已关联原账单（refundSourceBillId>0）才就绪（继承原分类），
     *   未关联进 unlinkedRefunds，不计入一键入账按钮计数；
     * - 普通收支：分类非空才就绪。
     */
    fun isBatchReadyItem(item: CapturePluginClient.PendingCaptureItem): Boolean {
        if (item.amountCents <= 0L) return false
        if (host.isTransferItem(item)) return isTransferBatchReadyItem(item)
        return OverlayPendingCaptureController.isBatchReadyItemFor(
            categoryName = item.categoryName,
            isRefundItem = host.isRefundItem(item),
            refundSourceBillId = item.refundSourceBillId,
        )
    }

    fun updateBatchFooter() {
        val count = OverlayPendingBatchPlanner.readyCount(
            items = host.pendingItems,
            splitItemIds = host.splitItemIds,
            isBatchReady = ::isBatchReadyItem,
        )
        host.batchCommitButton?.apply {
            text = if (host.isBusy) "自动归类并入账中…" else "✓ 全部入账 · ${count} 笔"
            isEnabled = !host.isBusy
        }
        host.batchSubHint?.text = if (host.pendingItems.isEmpty()) {
            "没有待记了"
        } else {
            "写备注会实时匹配本地分类规则；离开输入框会自动归类。没备注的账单保持待归类。"
        }
    }

    suspend fun classifyPendingItems(
        items: List<CapturePluginClient.PendingCaptureItem>,
        showToast: Boolean,
    ): Int {
        val targets = items.filter {
            it.id !in host.splitItemIds &&
                !it.note.isNullOrBlank() &&
                it.categoryName.isNullOrBlank() &&
                !host.isTransferItem(it)
        }
        if (targets.isEmpty()) return 0
        if (Prefs.getAiKey(ctx).isBlank()) {
            if (showToast) Utils.toast(ctx, "请先在敲敲记账设置中配置 AI API Key")
            return 0
        }
        val res = withContext(Dispatchers.IO) {
            CaptureImportService.classifyNotes(ctx, buildCaptureInputArray(targets))
        }
        if (!res.optBoolean("ok", false)) {
            if (showToast) Utils.toast(ctx, res.optString("message", "自动归类未完成"))
            return 0
        }
        val drafts = res.optJSONArray("drafts") ?: JSONArray()
        var updatedCount = 0
        for (i in 0 until drafts.length()) {
            val d = drafts.optJSONObject(i) ?: continue
            val cid = d.optString("captureId", "")
            val target = targets.firstOrNull { it.id == cid } ?: continue
            val current = host.pendingItems.firstOrNull { it.id == cid } ?: continue
            if (current.note?.trim() != target.note?.trim()) continue
            val cat = d.optString("categoryName", "").trim().takeIf { it.isNotEmpty() }
                ?: continue
            current.categoryName = cat
            current.categorySource = "AI"
            CapturePluginClient.updateCaptureDraft(
                context = ctx,
                captureId = current.id,
                note = current.note,
                assetName = current.assetName,
                categoryName = cat,
                categorySource = "AI",
            )
            host.batchCategoryChips[current.id]?.let { styleBatchCategoryChip(it, cat, "AI") }
            updatedCount++
        }
        if (showToast) {
            Utils.toast(
                ctx,
                if (updatedCount == 0) "AI 暂无法判断，账单保持待归类"
                else "✨ 已自动归类 $updatedCount 笔",
            )
        }
        if (!host.isBusy) updateBatchFooter()
        return updatedCount
    }

    fun ignoreItem(index: Int) {
        val target = host.pendingItems.getOrNull(index) ?: return
        host.scope.launch {
            CapturePluginClient.ignoreCapture(ctx, target.id)
            val wasCurrent = index == host.currentIndex
            host.pendingItems.removeAt(index)
            if (wasCurrent) {
                host.pendingDraft = null
                host.pendingDraftItemId = null
                host.hasPendingDraft = false
            }
            if (host.pendingItems.isEmpty()) {
                Utils.toast(ctx, "所有待记已处理完毕")
                host.clearPendingContext()
            } else {
                host.currentIndex = when {
                    index < host.currentIndex -> host.currentIndex - 1
                    host.currentIndex > host.pendingItems.lastIndex -> host.pendingItems.lastIndex
                    else -> host.currentIndex
                }
                if (host.isBatchDrawerOpen) {
                    host.renderBatchDrawer()
                } else {
                    host.applyItemToSingleForm(host.currentIndex)
                }
            }
        }
    }

    /**
     * 一键入账：
     * 1. 有备注、缺分类的先自动跑一次 AI；
     * 2. 没备注、缺分类的不弹窗，留在待记并 Toast 汇总；
     * 3. 有备注但 AI 仍分不出的，才弹“逐笔补分类”。
     */
    fun commitAllPendingBills() {
        if (host.isBusy || host.pendingItems.isEmpty()) return
        host.isBusy = true
        updateBatchFooter()

        host.scope.launch {
            var recordedAny = false
            var resultCardShown = false
            var noteMissingForPrompt: List<CapturePluginClient.PendingCaptureItem> = emptyList()
            var noNoteSkipped: List<CapturePluginClient.PendingCaptureItem> = emptyList()
            try {
                host.noteSyncJobs.values.forEach { it.join() }

                val aiTargets = host.pendingItems.filter {
                    it.id !in host.splitItemIds &&
                        it.amountCents > 0L &&
                        !it.note.isNullOrBlank() &&
                        it.categoryName.isNullOrBlank() &&
                        !host.isTransferItem(it) &&
                        !host.isRefundItem(it)
                }
                if (aiTargets.isNotEmpty()) {
                    classifyPendingItems(aiTargets, showToast = false)
                }

                val buckets = OverlayPendingBatchPlanner.bucket(
                    items = host.pendingItems,
                    splitItemIds = host.splitItemIds,
                    isBatchReady = ::isBatchReadyItem,
                    isTransfer = host::isTransferItem,
                    isTransferBatchReady = ::isTransferBatchReadyItem,
                    isRefund = host::isRefundItem,
                )
                val categorized = buckets.categorized
                val incompleteTransfers = buckets.incompleteTransfers
                val unlinkedRefunds = buckets.unlinkedRefunds
                noNoteSkipped = buckets.missingCategory.filter { it.note.isNullOrBlank() }
                noteMissingForPrompt = buckets.missingCategory.filter { !it.note.isNullOrBlank() }

                val billsArray = JSONArray()
                categorized.forEach { item ->
                    val finalRemark = item.note?.takeIf { it.isNotBlank() } ?: ""
                    billsArray.put(
                        JSONObject().apply {
                            put("captureId", item.id)
                            put("type", item.billType ?: LocalBillType.TYPE_EXPENSE)
                            put("subType", item.subType ?: LocalBillType.SUBTYPE_NORMAL)
                            put("needsRefundLink", item.needsRefundLink)
                            put("amountCents", item.amountCents)
                            put("currency", item.currency.ifBlank { "CNY" })
                            put("paidAt", item.paidAt)
                            putOpt("assetName", item.displayAsset())
                            putOpt("toAssetName", item.toAssetName)
                            putOpt("categoryName", item.categoryName)
                            put("remarks", finalRemark)
                            putOpt("note", item.note)
                            putOpt("bookName", item.bookName)
                            item.refundSourceBillId?.takeIf { it > 0L }?.let {
                                put("relatedBillId", it)
                                put("refundSourceBillId", it)
                            }
                        }
                    )
                }

                val recordedIds = mutableListOf<String>()
                var firstError: String? = null
                if (billsArray.length() > 0) {
                    val requestId = UUID.randomUUID().toString()
                    val importRes = withContext(Dispatchers.IO) {
                        CaptureImportService.importBills(ctx, billsArray, requestId)
                    }
                    val resultsArr = importRes.optJSONArray("results") ?: JSONArray()
                    for (i in 0 until resultsArr.length()) {
                        val r = resultsArr.optJSONObject(i) ?: continue
                        val cid = r.optString("captureId", "")
                        val st = r.optString("status", "")
                        if (st == ImportItemStatus.CREATED || st == ImportItemStatus.DUPLICATE) {
                            recordedIds.add(cid)
                        } else if (firstError == null) {
                            firstError = r.optString("error", "").takeIf { it.isNotBlank() }
                        }
                    }
                }

                if (recordedIds.isNotEmpty()) {
                    recordedAny = true
                    val recordedSet = recordedIds.toSet()
                    val recordedItems = categorized.filter { it.id in recordedSet }
                    removePendingRows(recordedSet)

                    val askEntries = recordedItems.map {
                        RuleLearningManager.RuleLearnEntry(
                            note = it.note.orEmpty(),
                            categoryName = it.categoryName.orEmpty(),
                            billType = it.billType ?: 0,
                        )
                    }
                    val asked = com.taostudio.tapaccounting.logic.RuleAskCoordinator
                        .showIfNeeded(ctx, askEntries)
                    if (!asked) {
                        resultCardShown = true
                        showBatchResultCard(recordedItems) {
                            if (noteMissingForPrompt.isNotEmpty()) {
                                promptMissingCategories(noteMissingForPrompt)
                            } else if (host.pendingItems.isEmpty()) {
                                host.onCloseOverlay(true)
                            }
                        }
                    } else if (noteMissingForPrompt.isNotEmpty()) {
                        promptMissingCategories(noteMissingForPrompt)
                    }
                } else if (categorized.isEmpty()) {
                    if (noteMissingForPrompt.isNotEmpty()) {
                        promptMissingCategories(noteMissingForPrompt)
                    } else if (noNoteSkipped.isEmpty() && buckets.invalidAmount.isEmpty()) {
                        Utils.toast(ctx, "没有已分类的账单可入账")
                    }
                } else {
                    val reason = when {
                        firstError == "missing_category" -> "请先写备注让 AI 归类，或手动选择分类"
                        firstError?.startsWith("asset_not_found:") == true ->
                            "账户「${firstError.removePrefix("asset_not_found:")}」在敲敲记账中不存在"
                        !firstError.isNullOrBlank() -> firstError
                        else -> "请先补齐分类"
                    }
                    Utils.toast(ctx, "暂未入账：$reason")
                    if (noteMissingForPrompt.isNotEmpty()) {
                        promptMissingCategories(noteMissingForPrompt)
                    }
                }

                if (noNoteSkipped.isNotEmpty()) {
                    toastNoNoteSkipped(noNoteSkipped)
                }
                if (incompleteTransfers.isNotEmpty()) {
                    Utils.toast(ctx, "${incompleteTransfers.size} 笔转账/还款转出或转入不全，已保留待记")
                }
                if (unlinkedRefunds.isNotEmpty()) {
                    Utils.toast(ctx, "${unlinkedRefunds.size} 笔退款未关联原账单，已保留待记")
                }
                if (buckets.invalidAmount.isNotEmpty()) {
                    Utils.toast(ctx, "${buckets.invalidAmount.size} 笔金额无效，已保留待记")
                }
            } catch (e: Exception) {
                Utils.toast(ctx, "批量入账失败：${e.message ?: e.javaClass.simpleName}")
            } finally {
                host.isBusy = false
                updateBatchFooter()
                if (recordedAny && host.pendingItems.isEmpty() && !resultCardShown) {
                    host.onCloseOverlay(true)
                }
            }
        }
    }

    fun removePendingRows(ids: Set<String>) {
        if (ids.isEmpty()) return
        val previousCurrentId = host.pendingItems.getOrNull(host.currentIndex)?.id
        ids.forEach { id ->
            host.batchRowViews.remove(id)?.let { row ->
                (row.parent as? android.view.ViewGroup)?.removeView(row)
            }
            host.batchCategoryChips.remove(id)
        }
        host.pendingItems.removeAll { it.id in ids }
        if (host.pendingItems.isEmpty()) {
            host.pendingDraft = null
            host.pendingDraftItemId = null
            host.hasPendingDraft = false
        } else {
            val retainedIndex = previousCurrentId
                ?.let { id -> host.pendingItems.indexOfFirst { it.id == id } }
                ?: -1
            host.currentIndex = retainedIndex.takeIf { it >= 0 } ?: 0
            if (previousCurrentId == null || previousCurrentId in ids) {
                host.pendingDraft = null
                host.pendingDraftItemId = null
                host.hasPendingDraft = false
            }
        }
        updateBatchFooter()
    }

    private fun toastNoNoteSkipped(items: List<CapturePluginClient.PendingCaptureItem>) {
        if (items.isEmpty()) return
        val preview = items.take(3).joinToString("、") { item ->
            buildString {
                append(item.formattedAmount())
                item.merchant?.takeIf { it.isNotBlank() }?.let { append(" ").append(it.take(8)) }
            }
        }
        val suffix = if (items.size > 3) " 等 ${items.size} 笔" else ""
        Utils.toast(ctx, "${items.size} 笔没备注，未入账：$preview$suffix")
    }

    /** 一键入账后“有备注但仍缺分类”的弹窗；没备注的不会进来。 */
    private fun promptMissingCategories(items: List<CapturePluginClient.PendingCaptureItem>) {
        val targets = items.filter { !it.note.isNullOrBlank() }
        if (targets.isEmpty()) {
            updateBatchFooter()
            return
        }
        val preview = buildString {
            targets.take(6).forEach { item ->
                append("· ").append(item.formattedAmount()).append("  ")
                append(item.merchant?.takeIf { it.isNotBlank() } ?: "未知商户")
                item.note?.takeIf { it.isNotBlank() }?.let {
                    append("（").append(it.take(12)).append("）")
                }
                append('\n')
            }
            if (targets.size > 6) append("… 还有 ${targets.size - 6} 笔")
        }
        overlayDialog(ctx) {
            setTitle("${targets.size} 笔有备注但暂未分出分类")
            setMessage("以下待记仍保留在列表里，需逐笔补分类：\n\n$preview")
            setPositiveButton("逐笔补分类") { _, _ ->
                promptMissingCategoryAt(targets, 0, 0)
            }
            setNegativeButton("稍后") { _, _ -> updateBatchFooter() }
            setOnCancelListener { updateBatchFooter() }
        }.show()
    }

    private fun promptMissingCategoryAt(
        items: List<CapturePluginClient.PendingCaptureItem>,
        index: Int,
        addedCount: Int,
    ) {
        if (index >= items.size) {
            if (addedCount > 0) {
                Utils.toast(ctx, "已补 $addedCount 笔分类，可再次点「全部入账」")
            } else {
                Utils.toast(ctx, "未补分类，缺分类账单仍保留待记")
            }
            updateBatchFooter()
            return
        }
        val item = items[index]
        if (host.pendingItems.none { it.id == item.id }) {
            promptMissingCategoryAt(items, index + 1, addedCount)
            return
        }

        OverlayDialogs.showGridCategoryPicker(
            ctx = ctx,
            currentSelectionText = item.categoryName.orEmpty(),
            type = item.billType ?: LocalBillType.TYPE_EXPENSE,
            allowClear = false,
            onCancel = {
                promptMissingCategoryAt(items, index + 1, addedCount)
            },
        ) { selected ->
            if (selected.isBlank()) {
                promptMissingCategoryAt(items, index + 1, addedCount)
            } else {
                host.scope.launch {
                    val res = CapturePluginClient.updateCaptureDraft(
                        context = ctx,
                        captureId = item.id,
                        note = item.note,
                        assetName = item.assetName,
                        categoryName = selected,
                        categorySource = "MANUAL",
                    )
                    if (res.ok) {
                        item.categoryName = res.categoryName ?: selected
                        item.categorySource = "MANUAL"
                        host.batchCategoryChips[item.id]?.let { chip ->
                            styleBatchCategoryChip(chip, item.categoryName, "MANUAL")
                        }
                        promptMissingCategoryAt(items, index + 1, addedCount + 1)
                    } else {
                        Utils.toast(ctx, "补分类失败，该笔保留待归类")
                        promptMissingCategoryAt(items, index + 1, addedCount)
                    }
                }
            }
        }
    }

    private fun styleBatchCategoryChip(tv: TextView, cat: String?, source: String?) {
        host.listRenderer.styleBatchCategoryChip(tv, cat, source)
    }

    private fun buildCaptureInputArray(items: List<CapturePluginClient.PendingCaptureItem>): JSONArray =
        JSONArray().apply {
            items.forEach { item ->
                put(
                    JSONObject().apply {
                        put("captureId", item.id)
                        putOpt("note", item.note)
                        putOpt("billType", item.billType)
                    }
                )
            }
        }

    /** 批量入账结果卡：逐笔展示金额 + 分类；ASK 模式已经弹过规则询问时不再重复。 */
    fun showBatchResultCard(
        items: List<CapturePluginClient.PendingCaptureItem>,
        onDismiss: (() -> Unit)? = null,
    ) {
        if (items.isEmpty()) {
            onDismiss?.invoke()
            return
        }
        val message = items.take(10).joinToString("\n") { item ->
            val cat = item.categoryName?.takeIf { it.isNotBlank() } ?: "未分类"
            "· ${String.format(Locale.CHINA, "¥%.2f", item.amountCents / 100.0)}  $cat"
        } + if (items.size > 10) "\n… 还有 ${items.size - 10} 笔" else ""
        overlayDialog(ctx) {
            setTitle("本次入账 ${items.size} 笔")
            setMessage(message)
            setPositiveButton("知道了") { _, _ -> onDismiss?.invoke() }
            setOnCancelListener { onDismiss?.invoke() }
        }.show()
    }
}
