package com.taostudio.tapaccounting.capture.ui

import android.app.Activity
import android.app.Dialog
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
import androidx.appcompat.view.ContextThemeWrapper
import com.taostudio.tapaccounting.ImagePickerActivity
import com.taostudio.tapaccounting.ui.activity.RefundActivity
import com.taostudio.tapaccounting.ui.billdetail.BillDetailSheetActions
import com.taostudio.tapaccounting.ui.billdetail.BillDetailSheetRequest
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
 * 历史 tab 渲染与清理动作（自 [PendingListActivity] 原样抽出）。
 * 仅负责展示/筛选/恢复/删除历史，不改动待记入账链路。
 */

internal fun PendingListActivity.buildHistoryTab(snapshot: Snapshot): View {
    val self = this
    val scroll = ScrollView(this).apply {
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        isFillViewport = true
    }
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(28))
    }

    val recorded = snapshot.historyItems.count { it.status == CaptureStatus.RECORDED }
    val ignored = snapshot.historyItems.count { it.status == CaptureStatus.IGNORED }
    val duplicate = snapshot.historyItems.count { it.status == CaptureStatus.DUPLICATE }

    val header = CaptureUi.card(this)
    header.addView(TextView(this).apply {
        text = "历史记录"
        textSize = 17f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(uiCtx))
    })
    header.addView(TextView(this).apply {
        text = "已入账 $recorded · 已跳过 $ignored · 重复 $duplicate" +
            if (snapshot.historyCount > snapshot.historyItems.size) "（最近 200 条）" else ""
        textSize = 12.5f
        setTextColor(CaptureUi.textSecondary(uiCtx))
        setPadding(0, dp(6), 0, 0)
    })
    header.addView(TextView(this).apply {
        text = "已保留 ${snapshot.eventCount} 条原始报文 · 历史默认保存 1 年"
        textSize = 11.5f
        setTextColor(CaptureUi.textMuted(uiCtx))
        setPadding(0, dp(6), 0, 0)
        setLineSpacing(dp(2).toFloat(), 1f)
    })

    val bulkRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(10), 0, 0)
    }
    bulkRow.addView(
        historyAction("清理 1 年前", CaptureUi.warning(uiCtx), CaptureUi.warningSoft(uiCtx)) {
            confirmClearHistoryOlderThan()
        },
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(8) },
    )
    bulkRow.addView(
        historyAction("清空历史", CaptureUi.danger(uiCtx), CaptureUi.dangerSoft(uiCtx)) {
            confirmClearHistory()
        },
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(8) },
    )
    bulkRow.addView(
        historyAction("原始数据", CaptureUi.brand(uiCtx), CaptureUi.brandSoft(uiCtx)) {
            startActivity(Intent(self, CaptureHistoryActivity::class.java))
        },
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(8) },
    )
    bulkRow.addView(
        historyAction("清理旧数据", CaptureUi.textSecondary(uiCtx), CaptureUi.bgSubtle(uiCtx)) {
            confirmTrimEvents()
        },
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ),
    )
    header.addView(bulkRow)
    root.addView(header)

    val listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    fun renderHistoryList(animate: Boolean) {
        listHost.removeAllViews()
        val items = snapshot.historyItems.filter { item ->
            historyFilter == null || item.status == historyFilter
        }
        if (items.isEmpty()) {
            val empty = CaptureUi.card(this)
            empty.addView(TextView(this).apply {
                text = if (snapshot.historyCount == 0) {
                    "暂无历史记录"
                } else {
                    "当前筛选没有记录。"
                }
                textSize = 13f
                setTextColor(CaptureUi.textMuted(uiCtx))
                gravity = Gravity.CENTER
                setPadding(0, dp(18), 0, dp(18))
            })
            listHost.addView(empty)
        } else {
            items.forEach { item ->
                listHost.addView(buildHistoryCard(item))
            }
        }
        if (animate) {
            CaptureUi.animateFadeSlideIn(listHost)
        }
    }

    val filterRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(12), 0, dp(8))
    }
    val filterViews = mutableListOf<Pair<String?, TextView>>()
    fun updateFilterSelection() {
        filterViews.forEach { (status, tv) ->
            val selected = historyFilter == status
            tv.setTextColor(if (selected) CaptureUi.onBrand(uiCtx) else CaptureUi.textSecondary(uiCtx))
            tv.background = CaptureUi.rippleBg(
                if (selected) CaptureUi.brand(uiCtx) else CaptureUi.bgSegment(uiCtx),
                dp(9),
            )
        }
    }
    listOf(
        null to "全部",
        CaptureStatus.RECORDED to "已入账",
        CaptureStatus.IGNORED to "已跳过",
        CaptureStatus.DUPLICATE to "重复",
    ).forEach { (status, label) ->
        val selected = historyFilter == status
        val chip = historyAction(
            text = label,
            textColor = if (selected) CaptureUi.onBrand(uiCtx) else CaptureUi.textSecondary(uiCtx),
            bgColor = if (selected) CaptureUi.brand(uiCtx) else CaptureUi.bgSegment(uiCtx),
        ) {
            if (historyFilter != status) {
                historyFilter = status
                updateFilterSelection()
                renderHistoryList(animate = true)
            }
        }
        filterViews.add(status to chip)
        filterRow.addView(
            chip,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) },
        )
    }
    root.addView(filterRow)
    root.addView(listHost)
    renderHistoryList(animate = false)

    scroll.addView(root)
    return scroll
}

internal fun PendingListActivity.buildHistoryCard(item: PaymentCapture): View {
    val card = CaptureUi.card(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(10) }
        isClickable = true
        isFocusable = true
        background = CaptureUi.rippleBg(
            fillColor = CaptureUi.bgSurface(uiCtx),
            radiusPx = dp(16),
            strokeWidthPx = dp(1),
            strokeColor = CaptureUi.border(uiCtx),
        )
        setOnClickListener { openHistoryItem(item) }
    }

    val top = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    top.addView(TextView(this).apply {
        textSize = 10.5f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(7), dp(2), dp(7), dp(2))
        CaptureUi.styleSourceBadge(this, uiCtx, item.source)
    })
    top.addView(TextView(this).apply {
        text = CaptureMerchant.preferred(item)?.takeIf { it.isNotBlank() } ?: "未知商户"
        textSize = 13.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTextColor(CaptureUi.textPrimary(uiCtx))
        setTypeface(typeface, Typeface.BOLD)
        setPadding(dp(8), 0, dp(6), 0)
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    })
    top.addView(TextView(this).apply {
        text = formatAmount(item.amountCents)
        textSize = 15.5f
        setTypeface(typeface, Typeface.BOLD)
        fontFeatureSettings = "tnum"
        setTextColor(
            if (item.billType == LocalBillType.TYPE_INCOME) CaptureUi.success(uiCtx) else CaptureUi.textPrimary(uiCtx)
        )
    })
    card.addView(top)

    val detail = listOfNotNull(
        rowTimeFormat.format(Date(item.paidAt)),
        historyStatusLabel(item.status),
        item.categoryName?.takeIf { it.isNotBlank() }?.let { "分类 $it" },
        item.note?.takeIf { it.isNotBlank() }?.let { "备注 $it" },
    ).joinToString(" · ")
    card.addView(TextView(this).apply {
        text = detail
        textSize = 11.5f
        setTextColor(CaptureUi.textMuted(uiCtx))
        setPadding(0, dp(5), 0, 0)
    })

    val actions = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(8), 0, 0)
    }
    if (item.status == CaptureStatus.IGNORED || item.status == CaptureStatus.DUPLICATE) {
        actions.addView(
            historyAction("恢复待记", CaptureUi.brand(uiCtx), CaptureUi.brandSoft(uiCtx)) {
                mutate { repo ->
                    if (item.status == CaptureStatus.DUPLICATE && !item.groupId.isNullOrBlank()) {
                        repo.unmerge(item.id)
                    } else {
                        repo.updateStatus(item.id, CaptureStatus.PENDING)
                    }
                }
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) },
        )
    }
    if (item.status == CaptureStatus.RECORDED && !item.rawJson.isNullOrBlank()) {
        actions.addView(
            historyAction("原文", CaptureUi.textSecondary(uiCtx), CaptureUi.bgSubtle(uiCtx)) {
                showRawPayload(item)
            },
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(8) },
        )
    }
    actions.addView(
        historyAction("删除", CaptureUi.danger(uiCtx), CaptureUi.dangerSoft(uiCtx)) {
            confirmDeleteHistory(item)
        },
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ),
    )
    card.addView(actions)
    return card
}

internal fun PendingListActivity.historyAction(
    text: String,
    textColor: Int,
    bgColor: Int,
    onClick: () -> Unit,
): TextView = TextView(this).apply {
    this.text = text
    textSize = 12f
    setTypeface(typeface, Typeface.BOLD)
    gravity = Gravity.CENTER
    setTextColor(textColor)
    setPadding(dp(10), dp(7), dp(10), dp(7))
    background = CaptureUi.rippleBg(bgColor, dp(9))
    setOnClickListener { onClick() }
}

/**
 * 历史卡片点击的主操作：
 * - 已记：打开底部账单详情弹层（尊重独立详情页开关；没有关联账单时降级到操作菜单）；
 * - 已不计/重复：弹出恢复/删除/原始报文操作。
 */
internal fun PendingListActivity.openHistoryItem(item: PaymentCapture) {
    val self = this
    if (item.status != CaptureStatus.RECORDED) {
        showHistoryActions(item)
        return
    }
    scope.launch {
        val app = CaptureApp.from(self)
        val bill = withContext(Dispatchers.IO) {
            val link = app.database.externalImportDao().getByCaptureId(item.id) ?: return@withContext null
            app.database.billDao().getBillById(link.billId)
        }
        if (self.isFinishing || self.isDestroyed) return@launch
        if (bill != null) {
            showHistoryBillDetailSheet(bill)
        } else {
            showHistoryActions(item)
        }
    }
}

internal fun PendingListActivity.showHistoryBillDetailSheet(bill: Bill) {
    val self = this
    val sheetContext = ContextThemeWrapper(self, R.style.Theme_TapAccounting)
    billDetailSheetController.show(
        request = BillDetailSheetRequest(bill = bill),
        actions = object : BillDetailSheetActions(
            context = sheetContext,
            scope = self.scope,
            onDataChanged = { load() },
            undoAnchor = { self.findViewById(android.R.id.content) },
        ) {
            override fun onRefund(bill: Bill) {
                RefundActivity.start(self, bill.id)
            }

            override fun onEditRefund(originalBill: Bill, refundBill: Bill) {
                RefundActivity.start(self, originalBill.id, refundBill.id)
            }

            override fun onLinkedBillClick(bill: Bill) {
                showHistoryBillDetailSheet(bill)
            }
        },
    )
}

internal fun PendingListActivity.showHistoryActions(item: PaymentCapture) {
    var sheetDialog: Dialog? = null
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val headerBox = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(this))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = this,
            title = item.merchant?.takeIf { it.isNotBlank() } ?: "历史记录",
            subtitle = "${CaptureUi.friendlySourceLabel(item.source)} · ${formatAmount(item.amountCents)} · ${historyStatusLabel(item.status)}",
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)

    val list = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(2), dp(18), dp(14))
    }
    if (item.status == CaptureStatus.IGNORED || item.status == CaptureStatus.DUPLICATE) {
        list.addView(
            CaptureUi.button(
                activity = this,
                text = "恢复为待记",
                textColor = CaptureUi.brand(uiCtx),
                bgColor = CaptureUi.brandSoft(uiCtx),
                strokeColor = CaptureUi.brandBorder(uiCtx),
                radiusDp = 11,
                paddingV = 11,
                textSizeSp = 13.5f,
            ) {
                sheetDialog?.dismiss()
                mutate { repo ->
                    if (item.status == CaptureStatus.DUPLICATE && !item.groupId.isNullOrBlank()) {
                        repo.unmerge(item.id)
                    } else {
                        repo.updateStatus(item.id, CaptureStatus.PENDING)
                    }
                }
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            },
        )
    }
    if (!item.rawJson.isNullOrBlank()) {
        list.addView(
            CaptureUi.button(
                activity = this,
                text = "查看原始数据",
                textColor = CaptureUi.textPrimary(uiCtx),
                bgColor = CaptureUi.bgSubtle(uiCtx),
                strokeColor = CaptureUi.border(uiCtx),
                radiusDp = 11,
                paddingV = 11,
                textSizeSp = 13.5f,
            ) {
                sheetDialog?.dismiss()
                showRawPayload(item)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(8) }
            },
        )
    }
    list.addView(
        CaptureUi.button(
            activity = this,
            text = "删除这条历史",
            textColor = CaptureUi.danger(uiCtx),
            bgColor = CaptureUi.dangerSoft(uiCtx),
            strokeColor = CaptureUi.dangerBorder(uiCtx),
            radiusDp = 11,
            paddingV = 11,
            textSizeSp = 13.5f,
        ) {
            sheetDialog?.dismiss()
            confirmDeleteHistory(item)
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
        },
    )
    list.addView(
        CaptureUi.button(
            activity = this,
            text = "关闭",
            textColor = CaptureUi.textSecondary(uiCtx),
            bgColor = CaptureUi.bgSubtle(uiCtx),
            strokeColor = CaptureUi.border(uiCtx),
            radiusDp = 11,
            paddingV = 10,
            textSizeSp = 13f,
            bold = false,
        ) { sheetDialog?.dismiss() },
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    root.addView(list)
    sheetDialog = CaptureUi.showBottomSheet(this, root, cancelable = true)
}

internal fun PendingListActivity.showRawPayload(item: PaymentCapture) {
    var sheetDialog: Dialog? = null
    val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val headerBox = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(4), dp(18), dp(10))
    }
    headerBox.addView(CaptureUi.sheetHandle(this))
    headerBox.addView(
        CaptureUi.sheetHeader(
            activity = this,
            title = "原始数据",
            subtitle = CaptureUi.friendlySourceLabel(item.source),
        ) { sheetDialog?.dismiss() },
    )
    root.addView(headerBox)

    val text = TextView(this).apply {
        this.text = item.rawJson.orEmpty()
        textSize = 11.5f
        typeface = Typeface.MONOSPACE
        setTextColor(CaptureUi.textSecondary(uiCtx))
        setTextIsSelectable(true)
        setLineSpacing(0f, 1.25f)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = CaptureUi.roundedBg(CaptureUi.bgSubtle(uiCtx), dp(10), dp(1), CaptureUi.border(uiCtx))
    }
    val scrollWrap = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(2), dp(18), dp(12))
        addView(text)
    }
    root.addView(
        ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            addView(scrollWrap)
        },
    )
    val footer = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(18), dp(8), dp(18), dp(14))
        addView(
            CaptureUi.button(
                activity = this@showRawPayload,
                text = "关闭",
                textColor = CaptureUi.textSecondary(uiCtx),
                bgColor = CaptureUi.bgSubtle(uiCtx),
                strokeColor = CaptureUi.border(uiCtx),
                radiusDp = 11,
                paddingV = 10,
                textSizeSp = 13f,
            ) { sheetDialog?.dismiss() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
    }
    root.addView(footer)
    sheetDialog = CaptureUi.showBottomSheet(this, root, cancelable = true)
}

internal fun PendingListActivity.historyStatusLabel(status: String): String = when (status) {
    CaptureStatus.RECORDED -> "已入账"
    CaptureStatus.IGNORED -> "已跳过"
    CaptureStatus.DUPLICATE -> "重复"
    else -> status
}

internal fun PendingListActivity.confirmDeleteHistory(item: PaymentCapture) {
    CaptureUi.showConfirmDialog(
        activity = this,
        title = "删除历史记录",
        message = "只删除这条待记历史，不影响已经写入的账单。",
        positiveText = "删除",
        positiveDanger = true,
        negativeText = "取消",
    ) {
        mutate { repo -> repo.deleteById(item.id) }
    }
}

internal fun PendingListActivity.confirmClearHistoryOlderThan() {
    val self = this
    val cutoff = System.currentTimeMillis() - 365L * 24 * 60 * 60 * 1000
    CaptureUi.showConfirmDialog(
        activity = this,
        title = "清理历史",
        message = "删除 1 年前已入账、已跳过和重复的待记历史；账单本身不受影响。",
        positiveText = "清理",
        positiveDanger = true,
        negativeText = "取消",
    ) {
        scope.launch {
            val count = withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository
                    .deleteHistoryOlderThan(cutoff)
            }
            toast("已清理 $count 条历史")
            load()
        }
    }
}

internal fun PendingListActivity.confirmClearHistory() {
    val self = this
    CaptureUi.showConfirmDialog(
        activity = this,
        title = "清空历史",
        message = "删除全部已入账、已跳过和重复的待记历史；账单本身不受影响。",
        positiveText = "清空",
        positiveDanger = true,
        negativeText = "取消",
    ) {
        scope.launch {
            val count = withContext(Dispatchers.IO) {
                CaptureApp.from(self).repository.clearHistory()
            }
            toast("已清空 $count 条历史")
            load()
        }
    }
}

internal fun PendingListActivity.confirmTrimEvents() {
    val self = this
    CaptureUi.showConfirmDialog(
        activity = this,
        title = "清理旧数据",
        message = "原始数据仅用于排查问题，只保留最近 2000 条，删除更早的记录。",
        positiveText = "清理",
        positiveDanger = true,
        negativeText = "取消",
    ) {
        scope.launch {
            val count = withContext(Dispatchers.IO) {
                CaptureApp.from(self).eventRepository.trimToLatest(2000)
            }
            toast("已清理 $count 条旧数据")
            load()
        }
    }
}

