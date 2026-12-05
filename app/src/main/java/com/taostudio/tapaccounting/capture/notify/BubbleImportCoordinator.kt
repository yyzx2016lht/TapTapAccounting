package com.taostudio.tapaccounting.capture.notify

import android.content.Context
import androidx.core.content.ContextCompat
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.CaptureInboxEvents
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.CaptureNoteClassifier
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.ImportBill
import com.taostudio.tapaccounting.capture.contract.ImportItemStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CaptureTypeRules
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.parse.AutoAccountingRuleEngine
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.logic.RuleAskCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.UUID

/**
 * 归类与入账的编排：桥可用性 → 备注落库 → 归类前置拦截 → 退款回填 → 归类 → 入账拦截。
 *
 * 由 `CaptureBubbleManager` 抽取；守卫顺序与文案一字不差平移，禁止调整。
 */
internal suspend fun BubbleCardUi.fineTune(noteText: String?, reason: String?) {
    if (!isActive()) return
    session.draftUpdateJob?.join()
    val latest = persistNote(noteText) ?: session.capture
    session.capture = latest
    CaptureNotifier.refreshAll(app)
    val accepted = runCatching {
        CaptureBridgeClient(app).openQuickRecord(
            buildPrefill(latest, app),
            latest.id,
            UUID.randomUUID().toString(),
        )
    }.getOrDefault(false)
    if (accepted) {
        toast("已交给悬浮窗${reason?.let { "（$it）" } ?: ""}")
        runtime.dismissImmediate(app)
    } else {
        toast("${reason ?: "无法直接入账"}；敲敲记账悬浮窗不可用，已保留待记")
        if (isActive()) showSummary()
    }
}

/** 退款分支的智能记账：去掉退款标记，按普通收入态打开悬浮窗。 */
internal suspend fun BubbleCardUi.fineTuneAsNormalIncome(noteText: String?) {
    if (!isActive()) return
    val latest = persistNote(noteText) ?: session.capture
    session.capture = latest
    CaptureNotifier.refreshAll(app)
    val prefill = buildPrefill(latest, app).apply {
        put("type", LocalBillType.TYPE_INCOME)
        put("subType", LocalBillType.SUBTYPE_NORMAL)
        remove("refund_mode")
        remove("refund_source_bill_id")
        remove("relatedBillId")
    }
    val accepted = runCatching {
        CaptureBridgeClient(app).openQuickRecord(
            prefill,
            latest.id,
            UUID.randomUUID().toString(),
        )
    }.getOrDefault(false)
    if (accepted) {
        toast("已交给悬浮窗")
        runtime.dismissImmediate(app)
    } else {
        toast("敲敲记账悬浮窗不可用，已保留待记")
        if (isActive()) showSummary()
    }
}

internal suspend fun BubbleCardUi.classifyThenResult() {
    val noteText = session.noteInput.text?.toString()?.trim().orEmpty()
    val repository = CaptureApp.from(app).repository
    val bridge = CaptureBridgeClient(app)

    val ping = bridge.pingDetail()
    if (!ping.ok) {
        fineTune(noteText, BubbleRecordPolicy.Block.BRIDGE_UNAVAILABLE.message)
        return
    }

    val base = persistNote(noteText) ?: session.capture
    session.capture = base
    val earlyBlock = BubbleRecordPolicy.preClassificationBlock(base, bridgeAvailable = true)
    if (earlyBlock != null) {
        if (earlyBlock == BubbleRecordPolicy.Block.UNSAFE_BILL_TYPE) {
            views.chipRefund.performClick()
        } else {
            fineTune(noteText, earlyBlock.message)
        }
        return
    }

    if (session.splitEnabled) {
        previewSplitThenConfirm(base)
        return
    }

    // 已关联退款：分类继承原账单，不跑归类，直接进确认。
    val linkedRefundSourceId = if (BubbleRecordPolicy.isRefund(base)) base.refundSourceBillId else null
    var category = base.categoryName?.takeIf { it.isNotBlank() }
    var categoryFromSource = false
    if (category == null && linkedRefundSourceId != null) {
        val source = session.refundSource?.takeIf { it.id == linkedRefundSourceId }
            ?: withContext(Dispatchers.IO) {
                AppDatabase.getDatabase(app).billDao().getBillById(linkedRefundSourceId)
            }?.also { session.refundSource = it }
        category = source?.categoryName?.takeIf { it.isNotBlank() }
        categoryFromSource = category != null
    }
    if (category == null && !base.note.isNullOrBlank()) {
        val classified = withContext(Dispatchers.IO) {
            CaptureNoteClassifier.classifyAndApply(
                context = app,
                client = bridge,
                repository = repository,
                captureId = base.id,
            )
        }
        category = classified?.categoryName?.takeIf { it.isNotBlank() }
        session.capture = classified ?: base
    }
    if (category.isNullOrBlank()) {
        // AI 超时/没给出结果时不要把用户直接甩进悬浮窗：
        // 备注还留在输入框里，点「记这笔」即可重试，或先「保存备注」。
        if (isActive()) {
            session.inputStatusOverride =
                "AI 归类超时或没给出结果，点「记这笔」重试；也可以先「保存备注」"
            session.backgroundStatus = PeekBgStatus.ERROR
            applyState(BubbleState.INPUT)
        }
        return
    }

    session.capture = withContext(Dispatchers.IO) { repository.findById(base.id) } ?: session.capture
    if (isActive()) {
        session.inputStatusOverride = null
        setStatus(if (categoryFromSource) "原账单分类：$category" else "归类：$category")
        applyState(BubbleState.RESULT)
    }
}

internal suspend fun BubbleCardUi.importFromResult(dismissImmediatelyOnSuccess: Boolean = false) {
    session.draftUpdateJob?.join()
    val repository = CaptureApp.from(app).repository
    val latest = withContext(Dispatchers.IO) { repository.findById(session.capture.id) } ?: session.capture
    session.capture = latest

    val bridge = CaptureBridgeClient(app)
    val bridgeOk = bridge.pingDetail().ok
    val block = BubbleRecordPolicy.importBlock(latest, bridgeAvailable = bridgeOk)
    if (block != null) {
        if (block == BubbleRecordPolicy.Block.UNSAFE_BILL_TYPE) {
            views.chipRefund.performClick()
        } else {
            fineTune(latest.note, block.message)
        }
        return
    }

    val result = bridge.importBills(listOf(latest.toImportBill()), UUID.randomUUID().toString())
    if (result == null) {
        if (isActive()) {
            setStatus("入账失败：暂时无法写入账单\n已保留在待记，可重试或点「修改」", ContextCompat.getColor(app, R.color.danger_color))
            applyState(BubbleState.RESULT)
        }
        return
    }

    val first = result.optJSONArray("results")?.optJSONObject(0)
    when (first?.optString("status").orEmpty()) {
        ImportItemStatus.CREATED -> {
            withContext(Dispatchers.IO) {
                repository.updateStatus(latest.id, CaptureStatus.RECORDED)
                RuleLearningManager.schedule(app, latest.id)
            }
            RuleAskCoordinator.showIfNeeded(
                app,
                listOf(
                    RuleLearningManager.RuleLearnEntry(
                        note = latest.note.orEmpty(),
                        categoryName = latest.categoryName.orEmpty(),
                        billType = latest.billType ?: 0,
                    )
                ),
            )
            CaptureNotifier.refreshAll(app)
            if (dismissImmediatelyOnSuccess) {
                toast("✓ 退款已关联并入账")
                runtime.dismissImmediate(app)
            } else if (isActive()) {
                val cat = latest.categoryName?.takeIf { it.isNotBlank() }
                setStatus("✓ 已记" + (cat?.let { " · 归类：$it" } ?: ""), ContextCompat.getColor(app, R.color.income_color))
                applyState(BubbleState.RECORDED)
            }
        }

        ImportItemStatus.DUPLICATE -> {
            withContext(Dispatchers.IO) {
                repository.updateStatus(latest.id, CaptureStatus.RECORDED)
            }
            CaptureNotifier.refreshAll(app)
            if (dismissImmediatelyOnSuccess) {
                toast("✓ 退款已关联并入账")
                runtime.dismissImmediate(app)
            } else if (isActive()) {
                val cat = latest.categoryName?.takeIf { it.isNotBlank() }
                setStatus("✓ 已记" + (cat?.let { " · 归类：$it" } ?: ""), ContextCompat.getColor(app, R.color.income_color))
                applyState(BubbleState.RECORDED)
            }
        }

        else -> {
            val error = first?.optString("error").orEmpty()
                .ifBlank { result.optString("error", "未知错误") }
            if (isActive()) {
                val cat = latest.categoryName?.takeIf { it.isNotBlank() }
                setStatus(
                    "归类：${cat ?: "—"}\n入账未完成：${humanizeImportError(error)}",
                    ContextCompat.getColor(app, R.color.danger_color),
                )
                applyState(BubbleState.RESULT)
            }
        }
    }
}

internal suspend fun BubbleCardUi.saveNoteOnly() {
    val noteText = session.noteInput.text?.toString()?.trim().orEmpty()
    val repository = CaptureApp.from(app).repository
    val updated = withContext(Dispatchers.IO) {
        val existing = repository.findById(session.capture.id)
        if (existing != null && noteText == existing.note?.trim().orEmpty()) {
            existing
        } else {
            repository.updateNoteAndReclassify(app, session.capture.id, noteText)
        }
    }
    // 本地备注规则没命中、且有备注时，才做一次轻量 AI 归类；保存备注，不入账。
    val classified = if (updated != null && noteText.isNotEmpty() && updated.categoryName.isNullOrBlank()) {
        withContext(Dispatchers.IO) {
            CaptureNoteClassifier.classifyAndApply(
                context = app,
                client = CaptureBridgeClient(app),
                repository = repository,
                captureId = session.capture.id,
            )
        }
    } else {
        updated
    }
    CaptureNotifier.refreshAll(app)
    val catHint = classified
        ?.takeIf { !it.categoryName.isNullOrBlank() }
        ?.let { item ->
            when (item.categorySource) {
                CategorySource.AI -> " · 智能归类：${item.categoryName}"
                CategorySource.MANUAL -> " · 分类：${item.categoryName}"
                else -> " · 自动归类：${item.categoryName}"
            }
        }
        .orEmpty()
    toast(if (noteText.isNotEmpty()) "已留底备注：$noteText$catHint" else "已保存")
    runtime.dismissImmediate(app)
}

internal suspend fun BubbleCardUi.ignoreCapture() {
    val repository = CaptureApp.from(app).repository
    val latest = withContext(Dispatchers.IO) { repository.findById(session.capture.id) }
    if (latest == null) {
        toast("这笔待记已不存在")
        runtime.dismissImmediate(app)
        return
    }
    if (latest.status == CaptureStatus.RECORDED) {
        toast("这笔已经入账，未跳过")
        runtime.dismissImmediate(app)
        return
    }
    withContext(Dispatchers.IO) {
        repository.updateStatus(latest.id, CaptureStatus.IGNORED)
    }
    CaptureInboxEvents.notifyChanged()
    CaptureNotifier.refreshAll(app)
    toast("已跳过，可在待记列表底部恢复")
    runtime.dismissImmediate(app)
}

internal suspend fun BubbleCardUi.importAsNormalIncome() {
    val repository = CaptureApp.from(app).repository
    val latest = withContext(Dispatchers.IO) { repository.findById(session.capture.id) } ?: session.capture
    val now = System.currentTimeMillis()
    val normalized = latest.copy(
        billType = LocalBillType.TYPE_INCOME,
        subType = LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink = false,
        refundSourceBillId = null,
        updatedAt = now,
    )
    withContext(Dispatchers.IO) {
        repository.markAsNormalIncome(latest.id)
    }
    val result = CaptureBridgeClient(app).importBills(
        listOf(
            normalized.toImportBill().copy(asNormalIncome = true)
        ),
        UUID.randomUUID().toString(),
    )
    if (result == null) {
        if (isActive()) {
            setStatus("入账失败：暂时无法写入账单\n已保留在待记", ContextCompat.getColor(app, R.color.danger_color))
            applyState(BubbleState.RESULT)
        }
        return
    }
    val first = result.optJSONArray("results")?.optJSONObject(0)
    val status = first?.optString("status").orEmpty()
    if (status == ImportItemStatus.CREATED || status == ImportItemStatus.DUPLICATE) {
        withContext(Dispatchers.IO) {
            repository.updateStatus(latest.id, CaptureStatus.RECORDED)
            if (status == ImportItemStatus.CREATED) {
                RuleLearningManager.schedule(app, latest.id)
            }
        }
        if (status == ImportItemStatus.CREATED) {
            RuleAskCoordinator.showIfNeeded(
                app,
                listOf(
                    RuleLearningManager.RuleLearnEntry(
                        note = normalized.note.orEmpty(),
                        categoryName = normalized.categoryName.orEmpty(),
                        billType = LocalBillType.TYPE_INCOME,
                    )
                ),
            )
        }
        CaptureNotifier.refreshAll(app)
        if (isActive()) {
            setStatus("✓ 已按普通收入记", ContextCompat.getColor(app, R.color.income_color))
            applyState(BubbleState.RECORDED)
        }
    } else {
        val error = first?.optString("error").orEmpty()
            .ifBlank { result.optString("error", "未知错误") }
        if (isActive()) {
            setStatus("入账未完成：${humanizeImportError(error)}", ContextCompat.getColor(app, R.color.danger_color))
            applyState(BubbleState.RESULT)
        }
    }
}

/** 落账预填 JSON：还款优先默认账本，手续费由规则引擎预先解析。 */
internal fun buildPrefill(item: PaymentCapture, context: Context): JSONObject {
    val defaultBook = if (CaptureTypeRules.isRepayment(item.billType, item.subType)) {
        BookAccountManager.getDefaultBook(context)
    } else {
        null
    }
    val feeCents = AutoAccountingRuleEngine.extractFeeCents(item)
    return BubbleImportMapper.buildPrefill(item, defaultBook, feeCents)
}

/** 待记转导入账单；`asNormalIncome` 仅在用户显式选择「按普通收入记」时为 true。 */
internal fun PaymentCapture.toImportBill(asNormalIncome: Boolean = false): ImportBill =
    BubbleImportMapper.toImportBill(
        this,
        AutoAccountingRuleEngine.extractFeeCents(this),
        asNormalIncome
    )

internal fun humanizeSplitError(rawError: String?, rawMessage: String?): String =
    BubbleImportMapper.humanizeSplitError(rawError, rawMessage)

internal fun humanizeImportError(rawError: String?): String =
    BubbleImportMapper.humanizeImportError(rawError)
