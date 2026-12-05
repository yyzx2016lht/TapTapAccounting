package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.CaptureNoteClassifier
import com.taostudio.tapaccounting.capture.bridge.CaptureReconciler
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.AccountingContext
import com.taostudio.tapaccounting.capture.contract.CaptureContract
import com.taostudio.tapaccounting.capture.contract.CapturePayload
import com.taostudio.tapaccounting.capture.contract.CaptureSource
import com.taostudio.tapaccounting.capture.contract.CaptureSources
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import com.taostudio.tapaccounting.capture.data.CaptureMerchant
import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.capture.data.CaptureRepository
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.data.RuleBundleCodec
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.Utils
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.capture.data.RuleBundleStore
import com.taostudio.tapaccounting.capture.notify.CaptureBubbleManager
import com.taostudio.tapaccounting.capture.notify.CaptureNotifier
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.capture.parse.CaptureRuleMatcher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * 批量/单笔直接入账流程（自 [PendingListActivity] 原样抽出）：
 * - 批量前资产守卫、AI 统一归类、缺分类逐笔补全、批量结果面板；
 * - directImport / performDirectImport / correctedImportItem。
 *
 * 关键口径保持原样：
 * - 批量就绪/跳过分区只经 [PendingImportPlanner] 与 [BatchImportOrchestrator]；
 * - 缺分类拦截走 `isBlockedByMissingCategory`（备注不能替代分类）；
 * - 未关联退款拦截走 `shouldBlockUnlinkedRefundImport`。
 */

internal fun formatEmptyAssetImportedToast(importedCount: Int, emptyAssetCount: Int): String =
    "已入账 $importedCount 笔，其中 $emptyAssetCount 笔账户为空（空账户）"

// ════════════════════════════════════════════════════════
//  批量一键入账
// ════════════════════════════════════════════════════════

/**
 * 批量入账前防护：扫描待入账列表，若存在未指定资产的条目，弹出友好的确认对话框。
 */
internal fun PendingListActivity.confirmAndBatchImport(
    readyItems: List<PaymentCapture>,
    missingItems: List<PaymentCapture>,
) {
    val assetFeatureEnabled = latestSnapshot?.accountingContext?.assetFeatureEnabled != false
    // 资产守卫分区口径见 BatchImportOrchestrator（已链退款豁免资产检查）。
    val assetGuard = BatchImportOrchestrator.partitionUnmappedAssets(readyItems)
    val unmappedAssetItems = assetGuard.unmapped
    if (unmappedAssetItems.isNotEmpty()) {
        val readyWithAsset = assetGuard.readyWithAsset
        val builder = AlertDialog.Builder(this)
            .setTitle("部分待记未绑定账户")
            .setMessage(
                if (assetFeatureEnabled) {
                    "待入账记录中有 ${unmappedAssetItems.size} 笔尚未指定账户资产。\n开启资产功能时需绑定账户后再入账，请先去绑定。"
                } else {
                    "待入账记录中有 ${unmappedAssetItems.size} 笔尚未指定账户资产。\n点「仍然入账」会以空账户记账（账户为空），建议先去绑定。"
                }
            )
            .setPositiveButton("去绑定") { _, _ ->
                val first = unmappedAssetItems.first()
                val targetCard = pendingCardViews[first.id]
                val scroll = bodyFrame.getChildAt(0) as? ScrollView
                if (targetCard != null && scroll != null) {
                    scroll.post {
                        scroll.smoothScrollTo(0, targetCard.top)
                    }
                }
                showAssetPicker(first)
            }
            .setNeutralButton("取消", null)
        if (!assetFeatureEnabled) {
            builder.setNegativeButton("仍然入账") { _, _ ->
                batchImportWithMissing(readyItems, missingItems)
            }
        } else if (readyWithAsset.isNotEmpty() || missingItems.isNotEmpty()) {
            builder.setNegativeButton("仅入账已绑定 (${readyWithAsset.size}笔)") { _, _ ->
                batchImportWithMissing(readyWithAsset, missingItems)
            }
        }
        builder.show()
    } else {
        batchImportWithMissing(readyItems, missingItems)
    }
}

/**
 * 一键入账：
 * 1. 有备注、缺分类的先自动跑一次 AI；
 * 2. 没备注、缺分类的不弹窗，留在待记并用 Toast 汇总；
 * 3. 有备注但 AI 仍分不出的，才弹“逐笔补分类”。
 */
/**
 * Hero 卡的「AI 统一归类」次按钮：只给有备注、还没分类的待记补一次 AI，
 * 不改金额/账户，也不入账；结果直接写回分类 chip 并刷新列表。
 */
internal fun PendingListActivity.classifyPendingWithAi() {
    val self = this
    if (isAiBusy) return
    val items = latestSnapshot?.pendingItems.orEmpty()
    // AI 目标口径见 BatchImportOrchestrator（有备注、缺分类、非拆分、非转账、非退款）。
    val targets = BatchImportOrchestrator.selectAiClassifyTargets(items)
    if (targets.isEmpty()) {
        toast("没有需要 AI 归类的待记")
        return
    }
    if (Prefs.getAiKey(this).isBlank()) {
        toast("请先在敲敲记账中配置 AI API Key")
        return
    }
    isAiBusy = true
    updateSummaryImportButton()
    scope.launch {
        try {
            val outcome = withContext(Dispatchers.IO) {
                bridge.classifyNotes(
                    targets.map { item ->
                        CaptureBridgeClient.NoteClassifyInput(
                            captureId = item.id,
                            note = item.note,
                            billType = item.billType,
                        )
                    }
                )
            }
            if (!outcome.ok) {
                toast("AI 归类失败，请稍后重试")
                return@launch
            }
            var applied = 0
            withContext(Dispatchers.IO) {
                val repo = CaptureApp.from(self).repository
                for (item in targets) {
                    val category = outcome.categories[item.id]?.takeIf { it.isNotBlank() } ?: continue
                    val latest = repo.findById(item.id) ?: continue
                    if (latest.note?.trim() != item.note?.trim()) continue
                    if (!latest.categoryName.isNullOrBlank()) continue
                    val updated = repo.updateDraft(
                        context = self,
                        id = latest.id,
                        note = latest.note,
                        assetName = latest.assetName,
                        categoryName = category,
                        categorySource = CategorySource.AI,
                    ) ?: continue
                    if (updated.categoryName.isNullOrBlank()) continue
                    applied++
                }
            }
            toast(if (applied > 0) "AI 已归类 $applied 笔" else "AI 没给出更合适的分类")
            load()
        } finally {
            isAiBusy = false
            updateSummaryImportButton()
        }
    }
}

internal fun PendingListActivity.batchImportWithMissing(
    readyItems: List<PaymentCapture>,
    missingItems: List<PaymentCapture>,
) {
    val self = this
    if (isAiBusy) return
    isAiBusy = true
    updateSummaryImportButton()
    scope.launch {
        var noNoteSkipped: List<PaymentCapture> = emptyList()
        var noteMissingForPrompt: List<PaymentCapture> = emptyList()
        try {
            noteSaveJobs.values.forEach { it.join() }
            val repo = CaptureApp.from(self).repository
            val requestedIds = (readyItems + missingItems).map { it.id }.distinct()
            var freshItems = withContext(Dispatchers.IO) {
                requestedIds.mapNotNull { repo.findById(it) }
            }

            // 一键入账前兜底：只给“有备注、还没分类”的条目补一次 AI（口径同 classifyPendingWithAi）。
            val aiTargets = BatchImportOrchestrator.selectAiClassifyTargets(freshItems)
            if (aiTargets.isNotEmpty() && Prefs.getAiKey(self).isNotBlank()) {
                val outcome = withContext(Dispatchers.IO) {
                    bridge.classifyNotes(
                        aiTargets.map { item ->
                            CaptureBridgeClient.NoteClassifyInput(
                                captureId = item.id,
                                note = item.note,
                                billType = item.billType,
                            )
                        }
                    )
                }
                if (outcome.ok) {
                    val updates = mutableMapOf<String, Pair<String?, String?>>()
                    withContext(Dispatchers.IO) {
                        for (item in aiTargets) {
                            val category = outcome.categories[item.id]
                                ?.takeIf { it.isNotBlank() } ?: continue
                            val latest = repo.findById(item.id) ?: continue
                            if (latest.note?.trim() != item.note?.trim()) continue
                            if (!latest.categoryName.isNullOrBlank()) continue
                            val updated = repo.updateDraft(
                                context = self,
                                id = latest.id,
                                note = latest.note,
                                assetName = latest.assetName,
                                categoryName = category,
                                categorySource = CategorySource.AI,
                            ) ?: continue
                            updates[latest.id] = updated.categoryName to CategorySource.AI
                        }
                    }
                    if (updates.isNotEmpty()) {
                        applyPendingCategoryUpdates(updates)
                        freshItems = withContext(Dispatchers.IO) {
                            requestedIds.mapNotNull { repo.findById(it) }
                        }
                    }
                }
            }

            val freshBuckets = BatchImportOrchestrator.splitSkipBuckets(currentPlan(freshItems))
            val freshReady = freshBuckets.ready
            val unlinkedRefunds = freshBuckets.unlinkedRefunds
            noNoteSkipped = freshBuckets.noNoteSkipped
            noteMissingForPrompt = freshBuckets.noteMissingForPrompt
            val transfersIncompleteList = freshBuckets.transfersIncomplete
            val transfersReadyList = freshBuckets.transfersReady
            val possibleDuplicatesList = freshBuckets.possibleDuplicates
            val splitSkippedList = freshBuckets.splits
            val blockedList = freshBuckets.blocked

            if (freshReady.isNotEmpty()) {
                val bills = freshReady.map { item ->
                    val normalized = CaptureTypeRules.normalizeType(item.billType, item.subType)
                        ?: (LocalBillType.TYPE_EXPENSE to LocalBillType.SUBTYPE_NORMAL)
                    ImportBill(
                        captureId = item.id,
                        type = normalized.first,
                        subType = normalized.second,
                        needsRefundLink = item.needsRefundLink,
                        amountCents = item.amountCents ?: 0L,
                        feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(item),
                        currency = item.currency,
                        paidAt = item.paidAt,
                        assetName = item.assetName ?: item.paymentMethodRaw,
                        toAssetName = item.toAssetName,
                        categoryName = item.categoryName,
                        remarks = item.note?.takeIf { it.isNotBlank() }.orEmpty(),
                        note = item.note,
                        bookName = resolveCaptureBook(item),
                        relatedBillId = item.refundSourceBillId,
                        excludeFromStats = item.excludeFromStats,
                    )
                }
                val result = CaptureInboxEvents.suppressing {
                    bridge.importBills(bills, UUID.randomUUID().toString())
                }
                if (result == null) {
                    toast("暂时无法写入账单，已保留在待记")
                    showBatchResultPanel(
                        importedItems = emptyList(),
                        failedItems = freshReady.map { it to "bridge_unavailable" },
                        noNoteSkipped = noNoteSkipped,
                        noteMissing = noteMissingForPrompt,
                        unlinkedRefunds = unlinkedRefunds,
                        transfersIncomplete = transfersIncompleteList,
                        transfersReady = transfersReadyList,
                        possibleDuplicates = possibleDuplicatesList,
                        splits = splitSkippedList,
                        blocked = blockedList,
                    )
                } else {
                    val resultsArr = result.optJSONArray("results")
                    var successCount = 0
                    var firstError: String? = null
                    val successfulIds = mutableSetOf<String>()
                    val errorsById = mutableMapOf<String, String?>()
                    if (resultsArr != null) {
                        for (i in 0 until resultsArr.length()) {
                            val r = resultsArr.optJSONObject(i) ?: continue
                            val cid = r.optString("captureId")
                            val st = r.optString("status")
                            if (st == ImportItemStatus.CREATED || st == ImportItemStatus.DUPLICATE) {
                                successfulIds.add(cid)
                                // 首次成功才学习；duplicate 不重复学习。
                                if (st == ImportItemStatus.CREATED) {
                                    RuleLearningManager.schedule(self, cid)
                                }
                                successCount++
                            } else {
                                val err = r.optString("error").takeIf { it.isNotBlank() }
                                if (cid.isNotBlank()) errorsById[cid] = err
                                if (firstError == null) firstError = err
                            }
                        }
                    }
                    val importedItems = freshReady.filter { it.id in successfulIds }
                    val failedItems = freshReady.filter { it.id !in successfulIds }.map { it to errorsById[it.id] }
                    val emptyAssetImportedCount = importedItems.count {
                        (it.assetName ?: it.paymentMethodRaw).isNullOrBlank()
                    }
                    if (importedItems.isNotEmpty()) {
                        // 状态已由 importBills 统一推进；这里只做局部 UI 更新。
                        latestSnapshot?.let { snap ->
                            val recorded = importedItems.map {
                                it.copy(status = CaptureStatus.RECORDED)
                            }
                            val newHistory = (recorded + snap.historyItems).take(200)
                            latestSnapshot = snap.copy(
                                historyItems = newHistory,
                                historyCount = snap.historyCount + recorded.size,
                            )
                            val newHistoryCount = latestSnapshot?.historyCount ?: 0
                            tabViews.getOrNull(3)?.text = if (newHistoryCount > 0) {
                                "历史 $newHistoryCount"
                            } else {
                                "历史"
                            }
                        }
                        removePendingCards(successfulIds)
                        val askEntries = importedItems.map {
                            RuleLearningManager.RuleLearnEntry(
                                note = it.note.orEmpty(),
                                categoryName = it.categoryName.orEmpty(),
                                billType = it.billType ?: 0,
                            )
                        }
                        val showPanel = {
                            showBatchResultPanel(
                                importedItems = importedItems,
                                failedItems = failedItems,
                                noNoteSkipped = noNoteSkipped,
                                noteMissing = noteMissingForPrompt,
                                unlinkedRefunds = unlinkedRefunds,
                                transfersIncomplete = transfersIncompleteList,
                                transfersReady = transfersReadyList,
                                possibleDuplicates = possibleDuplicatesList,
                                splits = splitSkippedList,
                                blocked = blockedList,
                                emptyAssetImportedCount = emptyAssetImportedCount,
                            )
                        }
                        val asked = com.taostudio.tapaccounting.logic.RuleAskCoordinator
                            .showIfNeeded(self, askEntries, showPanel)
                        if (emptyAssetImportedCount > 0) {
                            toast(formatEmptyAssetImportedToast(importedItems.size, emptyAssetImportedCount))
                        }
                        if (!asked) showPanel()
                    } else {
                        val failCount = bills.size
                        toast("入账失败 $failCount 笔（${humanizeImportError(firstError)}）")
                        showBatchResultPanel(
                            importedItems = emptyList(),
                            failedItems = failedItems,
                            noNoteSkipped = noNoteSkipped,
                            noteMissing = noteMissingForPrompt,
                            unlinkedRefunds = unlinkedRefunds,
                            transfersIncomplete = transfersIncompleteList,
                            transfersReady = transfersReadyList,
                            possibleDuplicates = possibleDuplicatesList,
                            splits = splitSkippedList,
                            blocked = blockedList,
                        )
                    }
                }
            } else {
                val hasSkips = noNoteSkipped.isNotEmpty() || noteMissingForPrompt.isNotEmpty() ||
                    unlinkedRefunds.isNotEmpty() || transfersIncompleteList.isNotEmpty() ||
                    transfersReadyList.isNotEmpty() || possibleDuplicatesList.isNotEmpty() ||
                    splitSkippedList.isNotEmpty() || blockedList.isNotEmpty()
                if (hasSkips) {
                    showBatchResultPanel(
                        importedItems = emptyList(),
                        failedItems = emptyList(),
                        noNoteSkipped = noNoteSkipped,
                        noteMissing = noteMissingForPrompt,
                        unlinkedRefunds = unlinkedRefunds,
                        transfersIncomplete = transfersIncompleteList,
                        transfersReady = transfersReadyList,
                        possibleDuplicates = possibleDuplicatesList,
                        splits = splitSkippedList,
                        blocked = blockedList,
                    )
                } else {
                    toast("没有可入账的账单")
                }
            }
        } catch (t: Throwable) {
            if (t is CancellationException) return@launch
            toast("入账失败：${t.message ?: t.javaClass.simpleName}")
        } finally {
            isAiBusy = false
            updateSummaryImportButton()
            CaptureNotifier.refreshAll(self)
        }
    }
}

internal fun PendingListActivity.toastNoNoteSkipped(items: List<PaymentCapture>) {
    if (items.isEmpty()) return
    val preview = items.take(3).joinToString("、") { item ->
        buildString {
            append(formatAmount(item.amountCents))
            item.merchant?.takeIf { it.isNotBlank() }?.let { append(" ").append(it.take(8)) }
        }
    }
    val suffix = if (items.size > 3) " 等 ${items.size} 笔" else ""
    toast("${items.size} 笔没备注，未入账：$preview$suffix")
}

internal fun PendingListActivity.showBatchResultCard(
    items: List<PaymentCapture>,
    onDismiss: (() -> Unit)? = null,
) {
    if (items.isEmpty()) {
        onDismiss?.invoke()
        return
    }
    val message = items.take(10).joinToString("\n") { item ->
        val category = item.categoryName?.takeIf { it.isNotBlank() } ?: "未分类"
        "· ${formatAmount(item.amountCents)}  $category"
    } + if (items.size > 10) "\n… 还有 ${items.size - 10} 笔" else ""
    AlertDialog.Builder(this)
        .setTitle("本次入账 ${items.size} 笔")
        .setMessage(message)
        .setPositiveButton("知道了") { _, _ -> onDismiss?.invoke() }
        .setOnCancelListener { onDismiss?.invoke() }
        .show()
}

private data class BatchResultEntry(
    val item: PaymentCapture,
    val statusText: String,
    val isOk: Boolean,
    val fixLabel: String? = null,
    val fixAction: ((PaymentCapture) -> Unit)? = null,
)

/**
 * P1-5/P2-5 批量结果面板：逐笔列已入账/跳过原因/去补，不再只有 Toast。
 * 每行按钮点后先关面板再执行补动作（补关联/补转入/补分类/补备注/去卡片检查）。
 */
internal fun PendingListActivity.showBatchResultPanel(
    importedItems: List<PaymentCapture>,
    failedItems: List<Pair<PaymentCapture, String?>>,
    noNoteSkipped: List<PaymentCapture>,
    noteMissing: List<PaymentCapture>,
    unlinkedRefunds: List<PaymentCapture>,
    transfersIncomplete: List<PaymentCapture>,
    transfersReady: List<PaymentCapture>,
    possibleDuplicates: List<PaymentCapture>,
    splits: List<PaymentCapture>,
    blocked: List<PaymentCapture>,
    emptyAssetImportedCount: Int = 0,
) {
    // 空态口径见 BatchImportOrchestrator.isEmptyResult；全空不弹面板只 Toast。
    if (BatchImportOrchestrator.isEmptyResult(
            importedCount = importedItems.size,
            failedCount = failedItems.size,
            noNoteSkippedCount = noNoteSkipped.size,
            noteMissingCount = noteMissing.size,
            unlinkedRefundsCount = unlinkedRefunds.size,
            transfersIncompleteCount = transfersIncomplete.size,
            transfersReadyCount = transfersReady.size,
            possibleDuplicatesCount = possibleDuplicates.size,
            splitsCount = splits.size,
            blockedCount = blocked.size,
        )
    ) {
        toast("没有可入账的账单")
        return
    }
    val entries = mutableListOf<BatchResultEntry>()
    importedItems.forEach { item ->
        entries.add(BatchResultEntry(item, "✓ 已入账", true))
    }
    failedItems.forEach { (item, err) ->
        entries.add(BatchResultEntry(item, "跳过：入账失败${err?.let { "（${humanizeImportError(it)}）" } ?: ""}", false, "去卡片检查") { scrollToCard(it.id) })
    }
    noNoteSkipped.forEach { item ->
        entries.add(BatchResultEntry(item, "跳过：缺备注", false, "去补备注") { focusPendingNote(it.id) })
    }
    noteMissing.forEach { item ->
        entries.add(BatchResultEntry(item, "跳过：有备注无分类", false, "去补分类") { target ->
            showCategoryPicker(target, latestSnapshot?.accountingContext)
        })
    }
    unlinkedRefunds.forEach { item ->
        entries.add(BatchResultEntry(item, "跳过：退款未关联原账单", false, "逐笔补关联") { showRefundSourcePicker(it) })
    }
    transfersIncomplete.forEach { item ->
        val label = if (item.toAssetName.isNullOrBlank()) "逐笔补转入" else if ((item.assetName ?: item.paymentMethodRaw).isNullOrBlank()) "逐笔补转出" else "去卡片检查"
        entries.add(
            BatchResultEntry(item, "跳过：转账/还款信息不完整", false, label) { target ->
                when (label) {
                    "逐笔补转入" -> showToAssetPicker(target)
                    "逐笔补转出" -> showAssetPicker(target, latestSnapshot?.accountingContext)
                    else -> scrollToCard(target.id)
                }
            },
        )
    }
    transfersReady.forEach { item ->
        entries.add(BatchResultEntry(item, "待逐笔确认（转账/还款）", false, "去卡片确认") { scrollToCard(it.id) })
    }
    possibleDuplicates.forEach { item ->
        entries.add(BatchResultEntry(item, "跳过：可能已记", false, "逐笔确认") { scrollToCard(it.id) })
    }
    splits.forEach { item ->
        entries.add(BatchResultEntry(item, "跳过：已勾选拆分", false, "去拆分") { scrollToCard(it.id) })
    }
    blocked.forEach { item ->
        entries.add(BatchResultEntry(item, "跳过：金额/币种异常", false, "去检查") { scrollToCard(it.id) })
    }

    val container = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(10), dp(16), dp(8))
    }
    // 先声明 dialog 容器，行内按钮点击时先关面板再执行补动作（lambda 延迟执行，dialog 已赋值）。
    var dialogRef: AlertDialog? = null
    if (emptyAssetImportedCount > 0) {
        container.addView(
            TextView(this).apply {
                text = "其中 $emptyAssetImportedCount 笔账户为空（空账户）"
                textSize = 12.5f
                setTextColor(CaptureUi.warning(uiCtx))
                setPadding(0, 0, 0, dp(8))
            },
        )
    }
    entries.forEach { entry ->
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val left = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val item = entry.item
        left.addView(
            TextView(this).apply {
                text = buildString {
                    append(formatAmount(item.amountCents))
                    item.merchant?.takeIf { it.isNotBlank() }?.let { append(" ").append(it.take(12)) }
                    item.note?.takeIf { it.isNotBlank() }?.let { append("（").append(it.take(12)).append("）") }
                }
                textSize = 12.5f
                setTextColor(CaptureUi.textPrimary(uiCtx))
            },
        )
        left.addView(
            TextView(this).apply {
                text = entry.statusText
                textSize = 12f
                setTextColor(if (entry.isOk) CaptureUi.success(uiCtx) else CaptureUi.warning(uiCtx))
                setPadding(0, dp(2), 0, 0)
            },
        )
        row.addView(left)
        val fixLabel = entry.fixLabel
        val fixAction = entry.fixAction
        if (fixLabel != null && fixAction != null) {
            row.addView(
                CaptureUi.chip(
                    activity = this,
                    text = fixLabel,
                    textColor = CaptureUi.brand(uiCtx),
                    bgColor = CaptureUi.brandSoft(uiCtx),
                    strokeColor = CaptureUi.brandBorder(uiCtx),
                ) {
                    dialogRef?.dismiss()
                    fixAction(item)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { marginStart = dp(8) },
            )
        }
        container.addView(row)
    }
    val scroll = ScrollView(this).apply { addView(container) }
    dialogRef = AlertDialog.Builder(this)
        .setTitle("本次批量入账结果")
        .setView(scroll)
        .setPositiveButton("知道了", null)
        .create()
    dialogRef?.show()
}

internal fun PendingListActivity.promptMissingCategories(items: List<PaymentCapture>) {
    // 没备注的已经用 Toast 汇总，不再弹窗打扰。
    val targets = items.filter { !it.note.isNullOrBlank() }
    if (targets.isEmpty()) return
    val preview = buildString {
        targets.take(8).forEach { item ->
            append("· ").append(formatAmount(item.amountCents))
            item.merchant?.takeIf { it.isNotBlank() }?.let { append(" ").append(it.take(14)) }
            item.note?.takeIf { it.isNotBlank() }?.let {
                append("（").append(it.take(14)).append("）")
            }
            append('\n')
        }
        if (targets.size > 8) append("… 还有 ${targets.size - 8} 笔")
    }
    AlertDialog.Builder(this)
        .setTitle("${targets.size} 笔有备注但暂未分出分类")
        .setMessage("以下待记仍保留在列表里，需逐笔补分类：\n\n$preview")
        .setPositiveButton("逐笔补分类") { _, _ ->
            promptMissingCategoryAt(targets, 0, 0)
        }
        .setNegativeButton("稍后", null)
        .show()
}

internal fun PendingListActivity.promptMissingCategoryAt(
    items: List<PaymentCapture>,
    index: Int,
    addedCount: Int,
) {
    if (index >= items.size) {
        if (addedCount > 0) {
            toast("已补 $addedCount 笔分类，可再次点「全部入账」")
        } else {
            toast("未补分类，缺分类账单仍保留在待记")
        }
        refreshSummaryHeroCard()
        return
    }
    val item = items[index]
    showCategoryPicker(
        item = item,
        ctx = latestSnapshot?.accountingContext,
        title = "补分类 ${index + 1}/${items.size}",
        onResult = { selected ->
            promptMissingCategoryAt(
                items = items,
                index = index + 1,
                addedCount = addedCount + if (selected != null) 1 else 0,
            )
        },
    )
}

internal fun PendingListActivity.directImport(
    item: PaymentCapture,
    asNormalIncome: Boolean = false,
    skipTransferConfirm: Boolean = false,
    skipDuplicateConfirm: Boolean = false,
    skipInvestmentConfirm: Boolean = false,
) {
    val self = this
    if (item.status == CaptureStatus.POSSIBLE_DUPLICATE && !skipDuplicateConfirm) {
        AlertDialog.Builder(this)
            .setTitle("可能已记")
            .setMessage("这笔可能已经记过（同金额、前后 5 分钟内有账单）。仍要再入账一笔吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("仍然入账") { _, _ ->
                directImport(
                    item = item,
                    asNormalIncome = asNormalIncome,
                    skipTransferConfirm = skipTransferConfirm,
                    skipDuplicateConfirm = true,
                    skipInvestmentConfirm = skipInvestmentConfirm,
                )
            }
            .show()
        return
    }
    val corrected = correctedImportItem(item)
    val correctedType = corrected.billType ?: LocalBillType.TYPE_EXPENSE
    val correctedSubType = corrected.subType ?: LocalBillType.SUBTYPE_NORMAL
    val typeCorrection: Pair<Int, Int>? =
        if (correctedType != item.billType || correctedSubType != item.subType) {
            correctedType to correctedSubType
        } else {
            null
        }
    val normalized = CaptureTypeRules.normalizeType(corrected.billType, corrected.subType)
        ?: (LocalBillType.TYPE_EXPENSE to LocalBillType.SUBTYPE_NORMAL)
    if (CaptureTypeRules.isRepayment(normalized.first, normalized.second)) {
        val assets = latestSnapshot?.accountingContext?.assets
        if (assets != null) {
            val sourceName = (corrected.assetName ?: corrected.paymentMethodRaw)?.trim().orEmpty()
            val sourceAsset = if (sourceName.isEmpty()) null else {
                assets.firstOrNull { it.name.trim() == sourceName }
            }
            if (sourceAsset != null && sourceAsset.assetCategory == "CREDIT_CARD") {
                toast("还款转出不能是信用卡")
                return
            }
        }
    }
    val type = if (asNormalIncome) LocalBillType.TYPE_INCOME else normalized.first
    val refund = CaptureTypeRules.isRefundLike(corrected.subType, corrected.needsRefundLink)
    val effectiveSubType = if (asNormalIncome) LocalBillType.SUBTYPE_NORMAL else normalized.second
    val effectiveNeedsRefundLink = if (asNormalIncome) false else corrected.needsRefundLink
    val refundSourceBillId = if (asNormalIncome) null else corrected.refundSourceBillId
    if ((corrected.amountCents ?: 0L) <= 0L) {
        toast("金额缺失，不能直接入账")
        return
    }
    if (CaptureTypeRules.isTransferLike(corrected.billType, corrected.subType) ||
        CaptureTypeRules.isTransferLike(type, effectiveSubType)
    ) {
        if (latestSnapshot?.accountingContext?.assetFeatureEnabled == false) {
            toast("已在敲敲记账设置中关闭资产功能，无法记转账/还款")
            return
        }
        if (!skipInvestmentConfirm) {
            val assets = latestSnapshot?.accountingContext?.assets
            val targetName = corrected.toAssetName?.trim().orEmpty()
            val targetAsset = if (targetName.isEmpty() || assets == null) {
                null
            } else {
                assets.firstOrNull { it.name.trim() == targetName }
            }
            if (targetAsset != null && targetAsset.assetCategory == "INVESTMENT") {
                AlertDialog.Builder(this)
                    .setTitle("转入理财账户")
                    .setMessage("待记页没有收益计划入口，直接入账不会建立理财持仓。建议用悬浮窗确认收益计划。")
                    .setPositiveButton("用悬浮窗记") { _, _ ->
                        openQuickRecord(corrected)
                    }
                    .setNegativeButton("仍然直接入账") { _, _ ->
                        directImport(
                            corrected,
                            asNormalIncome = asNormalIncome,
                            skipTransferConfirm = skipTransferConfirm,
                            skipDuplicateConfirm = skipDuplicateConfirm,
                            skipInvestmentConfirm = true,
                        )
                    }
                    .setNeutralButton("取消", null)
                    .show()
                return
            }
        }
        if (!skipTransferConfirm &&
            !BatchImportOrchestrator.shouldSkipTransferConfirmBeforeDirectImport(corrected)
        ) {
            showTransferConfirmSheet(
                item = corrected,
                asNormalIncome = asNormalIncome,
                skipDuplicateConfirm = skipDuplicateConfirm,
                skipInvestmentConfirm = skipInvestmentConfirm,
            )
            return
        }
        if (corrected.assetName.isNullOrBlank() && corrected.paymentMethodRaw.isNullOrBlank()) {
            toast("缺少转出账户，请先绑定资产")
            showAssetPicker(corrected) { picked ->
                // P0-5：选完再继续入账，不静默写空账户；清掉选择则停在待记。
                if (picked.isNotBlank()) {
                    directImport(
                        corrected.copy(assetName = picked),
                        asNormalIncome = asNormalIncome,
                        skipTransferConfirm = skipTransferConfirm,
                        skipDuplicateConfirm = skipDuplicateConfirm,
                        skipInvestmentConfirm = skipInvestmentConfirm,
                    )
                }
            }
            return
        }
        if (corrected.toAssetName.isNullOrBlank()) {
            toast("请选择转入账户")
            showToAssetPicker(corrected)
            return
        }
    }
    // P0-4 未链退款拦截口径见 BatchImportOrchestrator（委托 RefundLinkController）。
    if (BatchImportOrchestrator.shouldBlockUnlinkedRefundImport(corrected, asNormalIncome)) {
        toast("退款需先关联原消费账单")
        showRefundSourcePicker(corrected)
        return
    }
    // P0-5 支出/普通收入缺资产：退款（已关联、走原账单）豁免；转为普通收入后按普通收入校验。
    val isEffectiveRefund = refund && !asNormalIncome
    val isTransferType = CaptureTypeRules.isTransferLike(type, effectiveSubType) ||
        CaptureTypeRules.isTransferLike(corrected.billType, corrected.subType)
    if (!isEffectiveRefund && !isTransferType &&
        type in setOf(LocalBillType.TYPE_EXPENSE, LocalBillType.TYPE_INCOME) &&
        corrected.assetName.isNullOrBlank() && corrected.paymentMethodRaw.isNullOrBlank()
    ) {
        toast("缺少账户，请先绑定资产")
        showAssetPicker(corrected, latestSnapshot?.accountingContext) { picked ->
            if (picked.isNotBlank()) {
                directImport(
                    corrected.copy(assetName = picked),
                    asNormalIncome = asNormalIncome,
                    skipTransferConfirm = skipTransferConfirm,
                    skipDuplicateConfirm = skipDuplicateConfirm,
                    skipInvestmentConfirm = skipInvestmentConfirm,
                )
            }
        }
        return
    }
    // 转为普通收入后按普通收入校验：分类必须有，不能靠 refund 绕过（备注无值可商户兜底）。
    // P1-4：有备注无分类先拦并弹分类器（不只 Toast），选完自动续入账；取消则停留在待记。
    // 拦截口径见 BatchImportOrchestrator.isBlockedByMissingCategory（备注不能替代分类）。
    if (BatchImportOrchestrator.isBlockedByMissingCategory(
            type = type,
            isRefund = refund,
            asNormalIncome = asNormalIncome,
            categoryName = corrected.categoryName,
        )
    ) {
        toast("请先为该笔账单选择分类")
        showCategoryPicker(corrected, latestSnapshot?.accountingContext) { chosen ->
            if (!chosen.isNullOrBlank()) {
                directImport(
                    corrected.copy(categoryName = chosen),
                    asNormalIncome = asNormalIncome,
                    skipTransferConfirm = skipTransferConfirm,
                    skipDuplicateConfirm = skipDuplicateConfirm,
                    skipInvestmentConfirm = skipInvestmentConfirm,
                )
            }
        }
        return
    }
    scope.launch {
        val tc = typeCorrection ?: null
        if (tc != null) {
            val fixType = tc.first
            val fixSubType = tc.second
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository
                    .updateBillTypeAndSubType(corrected.id, fixType, fixSubType)
            }
            latestSnapshot?.let { snapshot ->
                val updatedItems = snapshot.pendingItems.map { pending ->
                    if (pending.id == corrected.id) {
                        pending.copy(billType = fixType, subType = fixSubType)
                    } else {
                        pending
                    }
                }
                latestSnapshot = snapshot.copy(pendingItems = updatedItems)
            }
            toast(
                if (fixSubType == LocalBillType.SUBTYPE_REPAYMENT) "已按还款处理" else "已按转账处理"
            )
        }
        // 先把用户刚改的备注持久化到待记表，防止入账失败时草稿丢失
        withContext(Dispatchers.IO) {
            CaptureApp.from(self).repository.updateDraft(
                context = self,
                id = corrected.id,
                note = corrected.note,
                assetName = corrected.assetName,
                categoryName = corrected.categoryName,
            )
        }
        val bill = ImportBill(
            captureId = corrected.id,
            type = type,
            subType = effectiveSubType,
            needsRefundLink = effectiveNeedsRefundLink,
            amountCents = corrected.amountCents ?: 0L,
            feeCents = com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine.extractFeeCents(corrected),
            currency = corrected.currency,
            paidAt = corrected.paidAt,
            assetName = corrected.assetName ?: corrected.paymentMethodRaw,
            toAssetName = corrected.toAssetName,
            categoryName = corrected.categoryName,
            remarks = corrected.note?.takeIf { it.isNotBlank() }.orEmpty(),
            note = corrected.note,
            bookName = resolveCaptureBook(corrected),
            relatedBillId = refundSourceBillId,
            asNormalIncome = asNormalIncome,
            excludeFromStats = corrected.excludeFromStats,
        )
        if (asNormalIncome) {
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository.markAsNormalIncome(corrected.id)
            }
        }
        performDirectImport(corrected, bill)
    }
}

internal fun PendingListActivity.correctedImportItem(item: PaymentCapture): PaymentCapture {
    val toName = item.toAssetName?.trim().orEmpty()
    if (toName.isEmpty()) return item
    val correction = resolveTransferCorrection(item, toName) ?: return item
    return item.copy(billType = correction.first, subType = correction.second)
}

internal suspend fun PendingListActivity.performDirectImport(item: PaymentCapture, bill: ImportBill) {
    val self = this
    val requestId = UUID.randomUUID().toString()
    val result = bridge.importBills(listOf(bill), requestId)
    if (result == null) {
        toast("暂时无法写入账单，已保留在待记")
        return
    }
    val first = result.optJSONArray("results")?.optJSONObject(0)
    when (first?.optString("status")) {
        ImportItemStatus.CREATED -> {
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository
                    .updateStatus(item.id, CaptureStatus.RECORDED)
                RuleLearningManager.schedule(self, item.id)
            }
            com.taostudio.tapaccounting.logic.RuleAskCoordinator.showIfNeeded(
                self,
                listOf(
                    RuleLearningManager.RuleLearnEntry(
                        note = item.note.orEmpty(),
                        categoryName = item.categoryName.orEmpty(),
                        billType = item.billType ?: 0,
                    )
                ),
            )
            toast("✓ 已入账")
            removePendingCards(setOf(item.id))
        }
        ImportItemStatus.DUPLICATE -> {
            withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository
                    .updateStatus(item.id, CaptureStatus.RECORDED)
            }
            toast("✓ 已入账")
            removePendingCards(setOf(item.id))
        }
        else -> {
            val error = first?.optString("error").orEmpty()
                .ifBlank { result.optString("error", "未知错误") }
            toast("入账未完成：${humanizeImportError(error)}")
        }
    }
}

internal fun PendingListActivity.humanizeImportError(rawError: String?): String {
    val err = rawError?.trim().orEmpty()
    return when {
        err == "missing_category" -> "请先选择分类"
        err == "missing_asset" -> "请先选择账户"
        err.startsWith("category_not_found:") ->
            "敲敲记账中不存在分类「${err.removePrefix("category_not_found:")}」，请点分类标签重选"
        err.startsWith("asset_not_found:") ->
            "敲敲记账中不存在账户「${err.removePrefix("asset_not_found:")}」，请点账户标签绑定真实资产"
        err == "needs_refund_link" -> "退款账单需在悬浮窗关联原消费账单"
        err == "missing_to_asset" -> "转账缺少转入账户，请先在卡片选择"
        err == "same_asset" -> "转出和转入不能是同一个账户"
        err == "asset_feature_disabled" -> "已在设置中关闭资产功能，无法记转账/还款"
        err.startsWith("currency_mismatch") -> "账单币种和账户币种不一致，请用悬浮窗确认汇率后再入账"
        err == "refund_source_not_found" -> "关联的原账单不存在，请重新选择"
        err == "refund_source_not_expense" -> "退款只能关联支出账单"
        err == "invalid_amountCents" -> "金额无效"
        err == "missing_captureId" -> "缺少待记标识，请刷新后重试"
        err.isNotEmpty() -> err
        else -> "请检查分类与账户映射"
    }
}

