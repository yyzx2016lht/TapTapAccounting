package com.taostudio.tapaccounting.capture.notify

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.view.View
import androidx.core.content.ContextCompat
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.capture.CaptureApp
import com.taostudio.tapaccounting.capture.bridge.CaptureBridgeClient
import com.taostudio.tapaccounting.capture.bridge.RuleLearningManager
import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.ui.PendingListActivity
import com.taostudio.tapaccounting.capture.ui.RefundLinkController
import com.taostudio.tapaccounting.capture.ui.SplitConfirmSheet
import com.taostudio.tapaccounting.capture.ui.SplitDraftStore
import com.taostudio.tapaccounting.logic.RuleAskCoordinator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.Locale
import java.util.UUID

/** 图片拆单的客户端超时（内层）。 */
internal const val IMAGE_SPLIT_TIMEOUT_MS = 60_000L

/** 文字拆单的客户端超时，与界面文案「最多 45 秒」及 bridge 口径对齐。 */
internal const val TEXT_SPLIT_TIMEOUT_MS = 45_000L

/** 图片拆单外层保护超时（比内层 60 秒多 10 秒），确保内层专属超时提示先触发。 */
internal const val IMAGE_SPLIT_OUTER_GUARD_MS = IMAGE_SPLIT_TIMEOUT_MS + 10_000L

/** 勾选文字拆分时放宽至 45 秒，普通归类维持 25 秒。 */
internal fun classifyBusyTimeoutMs(splitEnabled: Boolean): Long =
    if (splitEnabled) TEXT_SPLIT_TIMEOUT_MS else AI_TIMEOUT_MS

/**
 * 拆分（文字 / 图片）预览与确认流程。
 *
 * 由 `CaptureBubbleManager` 抽取：只操作 `BubbleCardUi` 的会话与视图，
 * 窗口生命周期仍归 [BubbleWindowManager] / `BubblePeekRenderer`。
 */
internal suspend fun BubbleCardUi.importGroupAndToast(
    capture: PaymentCapture,
    items: List<CaptureBridgeClient.SplitItem>,
    totalCents: Long,
) {
    val result = CaptureBridgeClient(app).importBillGroup(
        capture = capture,
        items = items,
        requestId = UUID.randomUUID().toString(),
    )
    if (result == null) {
        toast("暂时无法写入账单，拆分结果已保留在待记")
        return
    }
    if (result.ok || result.duplicate) {
        withContext(Dispatchers.IO) {
            CaptureApp.from(app).repository
                .updateStatus(capture.id, CaptureStatus.RECORDED)
        }
        // 已入账，气泡侧草稿使命结束；残留会误导下次打开待记。
        SplitDraftStore.clearDirect(app, capture.id)
        if (!result.duplicate) {
            val billType = capture.billType ?: LocalBillType.TYPE_EXPENSE
            RuleAskCoordinator.showIfNeeded(
                app,
                items.map {
                    RuleLearningManager.RuleLearnEntry(
                        note = it.name,
                        categoryName = it.categoryName.orEmpty(),
                        billType = billType,
                    )
                },
            )
        }
        CaptureNotifier.refreshAll(app)
        toast(
            if (result.duplicate) {
                "这笔已入账，未重复建单"
            } else {
                "已拆成 ${items.size} 笔；账单页显示明细，资产详情按 " +
                    "¥" + String.format(Locale.CHINA, "%.2f", totalCents / 100.0) +
                    " 合并显示"
            }
        )
    } else {
        toast("拆分入账失败：${humanizeSplitError(result.error, result.message)}")
    }
}

internal fun BubbleCardUi.showSplitConfirm(base: PaymentCapture, preview: CaptureBridgeClient.SplitPreviewResult) {
    if (!isActive()) return
    // 拆单结果一出来立刻落盘：之后无论点取消、返回还是去 App 细调，明细都不会丢。
    if (preview.items.isNotEmpty()) {
        SplitDraftStore.saveDirect(app, base.id, preview.items)
    }
    session.inputStatusOverride = null
    runtime.cancelAutoDismiss()
    session.state = BubbleState.SPLIT
    session.root.removeAllViews()
    session.root.setPadding(0, 0, 0, 0)
    session.root.background = null
    session.root.addView(
        SplitConfirmSheet.buildOverlayContent(
            context = app,
            capture = base,
            preview = preview,
            onCancel = {
                // 只关气泡，已落盘草稿保留；进 App 待记列表还能接着改。
                runtime.dismissImmediate(app)
                toast("拆分草稿已保留，可在待记列表继续编辑")
            },
            onEdit = {
                // 草稿已落盘，关气泡后直接拉对待记列表，省去用户自己找入口。
                runtime.dismissImmediate(app)
                runCatching {
                    app.startActivity(
                        Intent(app, PendingListActivity::class.java)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            },
            onConfirm = { items ->
                val total = base.amountCents ?: 0L
                runtime.dismissImmediate(app)
                runtime.scope.launch { importGroupAndToast(base, items, total) }
            },
            onDraftChanged = { latest ->
                SplitDraftStore.saveDirect(app, base.id, latest)
            },
        )
    )
    if (runtime.isPeeking) {
        session.backgroundStatus = PeekBgStatus.READY
        runtime.extendPeekDeadline()
        runtime.updatePeekBadge(session)
        runtime.pulsePeek(app)
    }
}

/**
 * 勾选拆分时：调用 App 只拆条目/金额，再弹确认页；不勾选不会走这里。
 * 取消确认页只关闭气泡，待记保持 PENDING。
 */
internal suspend fun BubbleCardUi.previewSplitThenConfirm(base: PaymentCapture) {
    val amountCents = base.amountCents ?: 0L
    val billType = base.billType ?: LocalBillType.TYPE_EXPENSE
    if (amountCents <= 0L) {
        fineTune(base.note, BubbleRecordPolicy.Block.AMOUNT_MISSING.message)
        return
    }
    if (isActive()) setStatus("正在按备注拆分，最多 45 秒…", Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
    val preview = CaptureBridgeClient(app).previewSplit(
        captureId = base.id,
        note = base.note,
        totalCents = amountCents,
        billType = billType,
    )
    if (!preview.ok) {
        val errText = "拆分未完成：${humanizeSplitError(preview.error, preview.message)}"
        if (isActive()) {
            session.inputStatusOverride = errText
            session.backgroundStatus = PeekBgStatus.ERROR
            applyState(BubbleState.INPUT)
        }
        toast(errText)
        return
    }
    showSplitConfirm(base, preview)
}

/** 图片拆单：把当前待记按小票识别成多条明细，再走同一个确认页。 */
internal suspend fun BubbleCardUi.previewImageSplitThenConfirm(base: PaymentCapture, imageUris: List<Uri>) {
    val amountCents = base.amountCents ?: 0L
    val billType = base.billType ?: LocalBillType.TYPE_EXPENSE
    if (amountCents <= 0L) {
        fineTune(base.note, BubbleRecordPolicy.Block.AMOUNT_MISSING.message)
        return
    }
    if (billType != LocalBillType.TYPE_EXPENSE && billType != LocalBillType.TYPE_INCOME) {
        toast("图片拆单只支持普通支出/收入")
        return
    }
    if (isActive()) setStatus("正在识别图片并拆分…", Color.parseColor(BubbleStyle.CARD_TEXT_SECONDARY))
    val preview = withTimeoutOrNull(IMAGE_SPLIT_TIMEOUT_MS) {
        CaptureBridgeClient(app).previewImageSplitMulti(
            captureId = base.id,
            totalCents = amountCents,
            billType = billType,
            imageUris = imageUris,
        )
    }
    if (preview == null) {
        val timeoutText = "图片拆单超时，备注已保留，可重试或先「保存备注」"
        if (isActive()) {
            session.inputStatusOverride = timeoutText
            session.backgroundStatus = PeekBgStatus.ERROR
            applyState(BubbleState.INPUT)
        }
        toast(timeoutText)
        return
    }
    if (!preview.ok) {
        val errText = "拆分未完成：${humanizeSplitError(preview.error, preview.message)}"
        if (isActive()) {
            session.inputStatusOverride = errText
            session.backgroundStatus = PeekBgStatus.ERROR
            applyState(BubbleState.INPUT)
        }
        toast(errText)
        return
    }
    showSplitConfirm(base, preview)
}

/**
 * 拆分 chip 的选中态：开启后主色填充，并在同一行露出「选图」。
 * 用单选按钮式的视觉，避免用户误以为是普通筛选。
 */
internal fun BubbleCardUi.styleSplitChip(active: Boolean) {
    views.chipSplit.text = if (active) "✓ 拆分" else "拆分"
    views.chipSplit.setTextColor(Color.parseColor(if (active) BubbleStyle.PRIMARY_BTN_TEXT else BubbleStyle.CHIP_TEXT))
    views.chipSplit.background = GradientDrawable().apply {
        if (active) {
            setColor(Color.parseColor(BubbleStyle.PRIMARY_BTN_BG))
        } else {
            setColor(Color.parseColor(BubbleStyle.CHIP_BG))
            setStroke(dp(1), Color.parseColor(BubbleStyle.CHIP_STROKE))
        }
        cornerRadius = dp(10).toFloat()
    }
    // 图片入口只在拆分开启后出现；和拆分按钮同一行，窗口高度不变。
    views.chipImage.visibility = if (active) View.VISIBLE else View.GONE
}

/**
 * 退款显示「关联退款」并隐藏拆分；普通收入/支出都显示「拆分」，
 * 拆分开启后再出现「选图」。与悬浮窗口径一致：只有退款不能拆。
 */
internal fun BubbleCardUi.refreshLinkSplitRow() {
    // SL-05 已修复：全仓统一 `> 0L` 口径（`0L`/null 视为未链），
    // 与 `RefundLinkController.isLinkedRefund` / `buildPrefill` 一致。
    val linked = RefundLinkController.isLinkedRefund(session.capture)
    styleSplitChip(session.splitEnabled)
    val chips = splitRowVisibility(
        isRefund = BubbleRecordPolicy.isRefund(session.capture),
        splitEnabled = session.splitEnabled,
    )
    views.chipRefund.text = if (linked) "更换关联" else "关联退款"
    views.chipRefund.visibility = if (chips.showRefundLink) View.VISIBLE else View.GONE
    views.chipSplit.visibility = if (chips.showSplit) View.VISIBLE else View.GONE
    views.chipImage.visibility = if (chips.showImage) View.VISIBLE else View.GONE
}

/** 拆分 / 选图 / 关联退款三颗 chip 的点击接线（由 `BubbleCardUi` 构造时调用一次）。 */
internal fun BubbleCardUi.wireSplitChips() {
    views.chipSplit.setOnClickListener {
        session.splitEnabled = !session.splitEnabled
        session.capture = session.capture.copy(splitRequested = session.splitEnabled)
        styleSplitChip(session.splitEnabled)
        runtime.scope.launch {
            withContext(Dispatchers.IO) {
                runCatching {
                    CaptureApp.from(app).repository
                        .updateSplitRequested(session.capture.id, session.splitEnabled)
                }
            }
        }
    }
    styleSplitChip(session.splitEnabled)

    views.chipImage.setOnClickListener {
        if (!session.splitEnabled) return@setOnClickListener
        val amountCents = session.capture.amountCents ?: 0L
        val billType = session.capture.billType ?: LocalBillType.TYPE_EXPENSE
        if (amountCents <= 0L) {
            toast("金额缺失，无法拆单")
            return@setOnClickListener
        }
        if (billType != LocalBillType.TYPE_EXPENSE && billType != LocalBillType.TYPE_INCOME) {
            toast("图片拆单只支持普通支出/收入")
            return@setOnClickListener
        }
        runtime.suspendForPicker(app)
        ImagePickerActivity.launch(
            context = app,
            maxItems = 5,
            onPicked = { uris ->
                runtime.resumeFromPicker(app)
                imageSplitHandler?.invoke(uris)
            },
            onCancelled = {
                runtime.resumeFromPicker(app)
                toast("已取消选图，待记仍保留")
            },
        )
    }

    views.chipRefund.setOnClickListener { openBubbleRefundPicker() }
}
