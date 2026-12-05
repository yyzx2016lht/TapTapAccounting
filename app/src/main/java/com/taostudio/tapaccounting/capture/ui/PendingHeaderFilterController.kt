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
 * 待记工作台头部/导航/汇总模块（自 [PendingListActivity] 原样抽出）：
 * - 顶部工具栏、分段导航、连接状态；
 * - 规则页分段容器、待记/规则/设置/历史 tab 装配；
 * - 汇总 hero 卡（金额/笔数/全部入账/AI 统一归类）与统计局部刷新。
 *
 * 均为 Activity 作用域的扩展函数：无独立状态、无额外生命周期，避免内存泄漏。
 * 业务口径（PendingImportPlanner / BatchImportOrchestrator）保持一字不改。
 */

internal fun PendingListActivity.buildRoot(): View {
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(CaptureUi.bgPage(uiCtx))
    }

    // 顶部白底导航头（带底部分割线）
    val topBar = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(CaptureUi.bgSurface(uiCtx))
        setPadding(dp(14), dp(12), dp(16), dp(12))
        elevation = dp(1).toFloat()
    }

    val titleRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    titleRow.addView(
        CaptureUi.iconButton(
            context = this,
            res = R.drawable.ic_chevron_left,
            tint = CaptureUi.textPrimary(uiCtx),
            sizeDp = 40,
            iconDp = 22,
            contentDescription = "返回",
        ) { finish() }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(4) }
        },
    )

    titleRow.addView(TextView(this).apply {
        text = "待记账单"
        textSize = 20f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(uiCtx))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(8)
        }
    })

    val statusPill = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = CaptureUi.rippleBg(CaptureUi.bgSubtle(uiCtx), dp(999), dp(1), CaptureUi.border(uiCtx))
        setOnClickListener { load() }
    }
    bridgeDot = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(6) }
        background = CaptureUi.roundedBg(CaptureUi.textMuted(uiCtx), dp(99))
    }
    bridgeBadge = TextView(this).apply {
        text = "加载中…"
        textSize = 11.5f
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.END
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textSecondary(uiCtx))
    }
    statusPill.addView(bridgeDot)
    statusPill.addView(bridgeBadge)
    titleRow.addView(statusPill)
    topBar.addView(titleRow)

    // 分段胶囊导航栏（Segmented Control）
    val segmentTrack = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = CaptureUi.roundedBg(CaptureUi.bgSegment(uiCtx), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { topMargin = dp(10) }
    }
    val tabLabels = listOf("待记", "规则", "设置", "历史")
    tabViews = tabLabels.mapIndexed { index, label ->
        TextView(this).apply {
            text = label
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (currentTab != index) {
                    savedInboxScrollY = 0
                    savedRulesScrollY = 0
                    savedSettingsScrollY = 0
                    currentTab = index
                    updateTabSelection()
                    if (index == 0 && pendingTabNeedsReload) {
                        pendingTabNeedsReload = false
                        load()
                    } else {
                        latestSnapshot?.let { renderCurrentTab(it, animate = true) }
                    }
                }
            }
        }.also { segmentTrack.addView(it) }
    }
    topBar.addView(segmentTrack)
    root.addView(topBar)

    root.addView(View(this).apply {
        setBackgroundColor(CaptureUi.border(uiCtx))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
    })

    bodyFrame = FrameLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
    }
    root.addView(bodyFrame)

    updateTabSelection()
    return root
}

internal fun PendingListActivity.updateTabSelection() {
    tabViews.forEachIndexed { index, tv ->
        val selected = index == currentTab
        tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        tv.setTextColor(if (selected) CaptureUi.textPrimary(uiCtx) else CaptureUi.textSecondary(uiCtx))
        tv.background = if (selected) {
            CaptureUi.roundedBg(CaptureUi.bgSurface(uiCtx), dp(9), dp(1), CaptureUi.border(uiCtx))
        } else {
            null
        }
        tv.elevation = if (selected) dp(1).toFloat() else 0f
    }
}

internal fun PendingListActivity.updateBridgeStatus(available: Boolean, ctx: AccountingContext?) {
    val assetCount = ctx?.assets?.size ?: 0
    val catCount = ctx?.categories?.size ?: 0
    bridgeDot.background = CaptureUi.roundedBg(
        if (available) CaptureUi.success(uiCtx) else CaptureUi.danger(uiCtx),
        dp(99),
    )
    bridgeBadge.text = if (available) {
        "${assetCount} 资产 · ${catCount} 分类"
    } else {
        "未就绪 · 重试"
    }
    bridgeBadge.setTextColor(if (available) CaptureUi.textSecondary(uiCtx) else CaptureUi.danger(uiCtx))
}

internal fun PendingListActivity.renderCurrentTab(snapshot: Snapshot, animate: Boolean = false) {
    val currentScroll = (bodyFrame.getChildAt(0) as? ScrollView)?.scrollY ?: 0
    val targetScroll = when (currentTab) {
        0 -> if (currentScroll > 0) currentScroll else savedInboxScrollY
        2 -> if (currentScroll > 0) currentScroll else savedSettingsScrollY
        else -> 0
    }
    val innerRulesScroll = findInnerScrollView(bodyFrame)?.scrollY ?: 0
    val targetRulesScroll = if (innerRulesScroll > 0) innerRulesScroll else savedRulesScrollY
    bodyFrame.removeAllViews()
    val view = when (currentTab) {
        0 -> buildInboxTab(snapshot)
        1 -> buildRulesTab(snapshot)
        2 -> ruleViews.buildSettingsTab(
            onSimulateExpense = { simulateCapture() },
            onSimulateWcdb = { simulateIncome() },
            onTestRuleSamples = { parseSamples() },
            onCustomSimulateExpense = { billType -> showCustomSimulateDialog(billType) },
        )
        else -> buildHistoryTab(snapshot)
    }
    bodyFrame.addView(view)
    if (animate) {
        CaptureUi.animateFadeSlideIn(view)
    }
    if (targetScroll > 0 && (currentTab == 0 || currentTab == 2)) {
        (view as? ScrollView)?.post {
            (view as? ScrollView)?.scrollTo(0, targetScroll)
        }
    } else if (targetRulesScroll > 0 && currentTab == 1) {
        view.post {
            findInnerScrollView(view)?.scrollTo(0, targetRulesScroll)
        }
    }
}

/** 规则页：顶部固定「数据规则 / 分类规则 / 资产映射」分段，复用现有分类/资产页面。 */
internal fun PendingListActivity.buildRulesTab(snapshot: Snapshot): View {
    val root = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(CaptureUi.bgPage(uiCtx))
    }
    val track = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(dp(4), dp(4), dp(4), dp(4))
        background = CaptureUi.roundedBg(CaptureUi.bgSegment(uiCtx), dp(12))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            leftMargin = dp(14)
            rightMargin = dp(14)
            topMargin = dp(10)
        }
    }
    val content = FrameLayout(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            0,
            1f,
        )
    }
    val sectionTabs = ArrayList<TextView>()

    fun updateSectionSelection() {
        sectionTabs.forEachIndexed { index, tv ->
            val selected = index == rulesSection
            tv.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            tv.setTextColor(if (selected) CaptureUi.textPrimary(uiCtx) else CaptureUi.textSecondary(uiCtx))
            tv.background = if (selected) {
                CaptureUi.roundedBg(CaptureUi.bgSurface(uiCtx), dp(9), dp(1), CaptureUi.border(uiCtx))
            } else {
                null
            }
            tv.elevation = if (selected) dp(1).toFloat() else 0f
        }
    }

    fun renderSection(animate: Boolean = false) {
        content.removeAllViews()
        val sectionView = when (rulesSection) {
            1 -> ruleViews.buildCategoryRuleTab(snapshot.accountingRules, snapshot.accountingContext)
            2 -> ruleViews.buildAssetMappingTab(
                snapshot.assetRules,
                snapshot.accountingContext,
                snapshot.archivedAssets,
            )
            else -> dataRuleViews.buildDataRuleTab(snapshot.ruleBundle)
        }
        content.addView(sectionView)
        if (animate) {
            CaptureUi.animateFadeSlideIn(sectionView)
        }
    }

    listOf("数据规则", "分类规则", "资产映射").forEachIndexed { index, label ->
        val tv = TextView(this).apply {
            text = label
            textSize = 12.5f
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(8), dp(6), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                if (rulesSection != index) {
                    rulesSection = index
                    updateSectionSelection()
                    renderSection(animate = true)
                }
            }
        }
        sectionTabs.add(tv)
        track.addView(tv)
    }
    root.addView(track)
    root.addView(content)
    updateSectionSelection()
    renderSection(animate = false)
    return root
}

internal fun PendingListActivity.currentPlan(items: List<PaymentCapture>): PendingImportPlanner.Plan {
    val ctx = latestSnapshot?.accountingContext
    return PendingImportPlanner.plan(
        items = items,
        assets = ctx?.assets.orEmpty(),
        assetFeatureEnabled = ctx?.assetFeatureEnabled ?: true,
    )
}

internal fun PendingListActivity.summaryAmounts(plan: PendingImportPlanner.Plan): Pair<String, String> {
    val expense = plan.expenseCents
    val income = plan.incomeCents
    val transfer = plan.transferCents
    return when {
        expense > 0L -> {
            val amount = "-${formatAmount(expense)}"
            val label = when {
                income > 0L && transfer > 0L ->
                    "支出 · 另有收入/退款 +${formatAmount(income)} · 转账/还款 ${formatAmount(transfer)}"
                income > 0L -> "支出 · 另有收入/退款 +${formatAmount(income)}"
                transfer > 0L -> "支出 · 转账/还款 ${formatAmount(transfer)}"
                else -> "合计支出"
            }
            amount to label
        }
        income > 0L -> {
            val amount = "+${formatAmount(income)}"
            val label = if (transfer > 0L) {
                "合计收入/退款 · 转账/还款 ${formatAmount(transfer)}"
            } else {
                "合计收入/退款"
            }
            amount to label
        }
        transfer > 0L -> formatAmount(transfer) to "合计转账/还款"
        else -> formatAmount(0L) to "合计支出"
    }
}

internal fun PendingListActivity.updateSummaryImportButton() {
    val button = summaryImportButton ?: return
    val items = latestSnapshot?.pendingItems.orEmpty()
    val plan = currentPlan(items)
    val canImportAll = plan.ready.isNotEmpty() || plan.missingCategory.isNotEmpty()
    button.text = if (isAiBusy) "自动归类中…" else "全部入账 · ${plan.ready.size} 笔"
    button.isEnabled = !isAiBusy
    button.setTextColor(if (canImportAll) CaptureUi.onBrand(uiCtx) else CaptureUi.textMuted(uiCtx))
    button.background = CaptureUi.rippleBg(
        fillColor = if (canImportAll) CaptureUi.brand(uiCtx) else CaptureUi.bgSegment(uiCtx),
        radiusPx = dp(11),
    )
}

/** 只刷新统计文字和按钮，不重建 hero、不改变滚动位置。 */
internal fun PendingListActivity.updateSummaryStatsOnly() {
    val items = latestSnapshot?.pendingItems ?: return
    if (items.isEmpty()) return
    val plan = currentPlan(items)
    val expenseCents = plan.expenseCents
    val incomeCents = plan.incomeCents
    val readyCount = plan.ready.size
    val missingCount = plan.missingCategory.size
    val transferCount = plan.transfersReady.size + plan.transfersIncomplete.size
    val blockedCount = plan.blocked.size
    val possibleDupCount = plan.possibleDuplicates.size
    summaryStatsTitleView?.text = "${items.size} 笔待入账"
    summaryStatsSubView?.apply {
        val base = when {
            items.all { it.splitRequested } -> "已勾选拆分 ${items.size} 笔，请逐笔点“拆分入账”"
            missingCount == 0 && transferCount == 0 -> "全部已匹配分类，可直接全部入账"
            missingCount == 0 -> "全部已匹配分类 · 转账/还款 $transferCount（逐笔确认）"
            else -> "可入账 $readyCount · 待分类 $missingCount · 转账/还款 $transferCount（逐笔确认）"
        }
        var full = base
        if (blockedCount > 0) full = "$full · 另有 $blockedCount 笔需处理"
        if (possibleDupCount > 0) full = "$full · $possibleDupCount 笔可能已记（逐笔确认）"
        text = full
        val allClear = missingCount == 0 && transferCount == 0 && blockedCount == 0 &&
            possibleDupCount == 0 && readyCount > 0
        setTextColor(if (allClear) CaptureUi.success(uiCtx) else CaptureUi.textSecondary(uiCtx))
    }
    val amounts = summaryAmounts(plan)
    val showIncomePrimary = expenseCents == 0L && incomeCents > 0L
    summaryAmountView?.apply {
        text = amounts.first
        setTextColor(if (showIncomePrimary) CaptureUi.success(uiCtx) else CaptureUi.textPrimary(uiCtx))
    }
    summaryAmountLabelView?.text = amounts.second
    updateSummaryImportButton()
}

internal fun PendingListActivity.buildSummaryHeroCard(items: List<PaymentCapture>): View {
    val plan = currentPlan(items)
    val expenseCents = plan.expenseCents
    val incomeCents = plan.incomeCents
    val readyItems = plan.ready
    val missingCategoryItems = plan.missingCategory
    val unmappedCount = plan.missingCategory.size
    val transferCount = plan.transfersReady.size + plan.transfersIncomplete.size
    val blockedCount = plan.blocked.size
    val possibleDupCount = plan.possibleDuplicates.size

    val card = CaptureUi.card(
        activity = this,
        paddingH = 16,
        paddingV = 15,
        radiusDp = 16,
        fillColor = CaptureUi.bgSurface(uiCtx),
        strokeColor = CaptureUi.brandBorder(uiCtx),
    ).apply {
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { bottomMargin = dp(12) }
    }

    // 上行：左侧笔数标题（weight=1）+ 右侧总金额（WRAP_CONTENT，永不重叠）
    val headerRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    val statsTitle = TextView(this).apply {
        text = "${items.size} 笔待入账"
        textSize = 16.5f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(CaptureUi.textPrimary(uiCtx))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
    }
    summaryStatsTitleView = statsTitle
    headerRow.addView(statsTitle)

    val showIncomePrimary = expenseCents == 0L && incomeCents > 0L
    val amounts = summaryAmounts(plan)
    val amountView = TextView(this).apply {
        text = amounts.first
        textSize = 20f
        setTypeface(typeface, Typeface.BOLD)
        fontFeatureSettings = "tnum"
        maxLines = 1
        isSingleLine = true
        gravity = Gravity.END
        setTextColor(if (showIncomePrimary) CaptureUi.success(uiCtx) else CaptureUi.textPrimary(uiCtx))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(12) }
    }
    summaryAmountView = amountView
    headerRow.addView(amountView)
    card.addView(headerRow)

    // 中行：状态说明（可换行）+ 收入/转账分项
    val statsSub = TextView(this).apply {
        val base = when {
            items.all { it.splitRequested } && items.isNotEmpty() ->
                "已勾选拆分 ${items.size} 笔，请逐笔点“拆分入账”"
            unmappedCount == 0 && transferCount == 0 -> "全部已匹配分类，可直接全部入账"
            unmappedCount == 0 -> "全部已匹配分类 · 转账/还款 $transferCount（逐笔确认）"
            else -> "可入账 ${readyItems.size} · 待分类 $unmappedCount · 转账/还款 $transferCount（逐笔确认）"
        }
        var full = base
        if (blockedCount > 0) full = "$full · 另有 $blockedCount 笔需处理"
        if (possibleDupCount > 0) full = "$full · $possibleDupCount 笔可能已记（逐笔确认）"
        text = full
        textSize = 12f
        val allClear = unmappedCount == 0 && transferCount == 0 && blockedCount == 0 &&
            possibleDupCount == 0 && readyItems.isNotEmpty()
        setTextColor(if (allClear) CaptureUi.success(uiCtx) else CaptureUi.textSecondary(uiCtx))
        setPadding(0, dp(4), 0, 0)
    }
    summaryStatsSubView = statsSub
    card.addView(statsSub)

    val amountLabel = TextView(this).apply {
        text = amounts.second
        textSize = 11f
        setTextColor(CaptureUi.textMuted(uiCtx))
        setPadding(0, dp(2), 0, 0)
    }
    summaryAmountLabelView = amountLabel
    card.addView(amountLabel)

    // 下行：批量入账主按钮 + AI 统一归类次按钮
    val batchRow = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, dp(12), 0, 0)
    }

    val canImportAll = readyItems.isNotEmpty() || missingCategoryItems.isNotEmpty()
    val importAllBtn = CaptureUi.button(
        activity = this,
        text = if (isAiBusy) "自动归类中…" else "全部入账 · ${readyItems.size} 笔",
        textColor = if (canImportAll) CaptureUi.onBrand(uiCtx) else CaptureUi.textMuted(uiCtx),
        bgColor = if (canImportAll) CaptureUi.brand(uiCtx) else CaptureUi.bgSegment(uiCtx),
        onClick = {
            if (isAiBusy) return@button
            val latestItems = latestSnapshot?.pendingItems.orEmpty()
            val latestPlan = currentPlan(latestItems)
            val latestReady = latestPlan.ready
            val latestMissing = latestPlan.missingCategory
            when {
                latestReady.isNotEmpty() || latestMissing.isNotEmpty() ->
                    confirmAndBatchImport(latestReady, latestMissing)
                latestItems.any { it.splitRequested } ->
                    toast("勾选拆分的账单请逐笔点“拆分入账”")
                latestPlan.transfersReady.isNotEmpty() || latestPlan.transfersIncomplete.isNotEmpty() ->
                    toast("转账/还款请在卡片上逐笔点「直接入账」确认")
                latestPlan.possibleDuplicates.isNotEmpty() ->
                    toast("${latestPlan.possibleDuplicates.size} 笔可能已记，请逐笔确认")
                latestPlan.blocked.isNotEmpty() ->
                    toast("有 ${latestPlan.blocked.size} 笔金额/币种异常，请逐笔处理")
                else -> toast("没有可入账的账单")
            }
        },
    )
    summaryImportButton = importAllBtn
    batchRow.addView(
        importAllBtn,
        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(8) },
    )
    val aiClassifyBtn = CaptureUi.button(
        activity = this,
        text = if (isAiBusy) "归类中…" else "AI 统一归类",
        textColor = CaptureUi.aiTeal(uiCtx),
        bgColor = CaptureUi.aiTealSoft(uiCtx),
        strokeColor = CaptureUi.aiTealBorder(uiCtx),
        onClick = { classifyPendingWithAi() },
    )
    batchRow.addView(
        aiClassifyBtn,
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT),
    )
    card.addView(batchRow)

    return card
}

