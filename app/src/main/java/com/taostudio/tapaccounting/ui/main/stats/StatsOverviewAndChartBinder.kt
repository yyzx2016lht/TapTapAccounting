package com.taostudio.tapaccounting.ui.main.stats

import android.graphics.Color
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.PieData
import com.github.mikephil.charting.data.PieDataSet
import com.github.mikephil.charting.data.PieEntry
import com.github.mikephil.charting.highlight.Highlight
import com.github.mikephil.charting.listener.OnChartValueSelectedListener
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.RecurringStatus
import com.taostudio.tapaccounting.data.local.entity.SharedMember
import com.taostudio.tapaccounting.logic.BudgetPeriodSummary
import com.taostudio.tapaccounting.logic.BudgetService
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.logic.MemberBudgetAllocation
import com.taostudio.tapaccounting.logic.insight.InsightAction
import com.taostudio.tapaccounting.logic.insight.InsightCardModel
import com.taostudio.tapaccounting.logic.insight.InsightReport
import com.taostudio.tapaccounting.ui.budget.BudgetUi
import com.taostudio.tapaccounting.ui.common.UiMotion
import com.taostudio.tapaccounting.viewscope.LedgerMemberScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Locale

/**
 * 统计页「概览 / 预算 / 成员 / 饼图 / 洞察」渲染绑定。
 *
 * 全部为 `StatsFragment` 的扩展函数，仍运行在 Fragment 的
 * `viewLifecycleOwner.lifecycleScope` 上，不引入任何静态引用。
 */

internal fun StatsFragment.renderStatsOverview(state: StatsUiState, symbol: String): Boolean {
    val budgetMode = isStatsBudgetModeEnabled(state)
    if (budgetMode && !hasAppliedBudgetModeDefaultExpansion) {
        isOverviewExpanded = true
        hasAppliedBudgetModeDefaultExpansion = true
    } else if (!budgetMode) {
        hasAppliedBudgetModeDefaultExpansion = false
    }
    tvBalance.text = getString(
        if (budgetMode) R.string.budget_overview_title else R.string.income_expense_overview
    )
    layoutCategoryTypeSwitcher.visibility = if (budgetMode) View.GONE else View.VISIBLE
    tvCategoryReportTitle.text = getString(
        if (budgetMode) R.string.expense_category_analysis else R.string.proportion_analysis
    )
    rowRecurringEntry.visibility = View.VISIBLE
    if (budgetMode) {
        isCategoryExpense = true
        tvTotalExpenseLabel.setText(R.string.budget_amount_short)
        tvTotalIncomeLabel.setText(R.string.budget_spent_short)
        tvDailyAvgLabel.setText(R.string.budget_remaining_short)
        tvTotalIncome.text = "$symbol${AmountFormatHelper.formatAmount(state.totalExpense)}"
        tvTotalExpense.setTextColor(requireContext().getColor(R.color.stats_segmented_text_active))
        tvTotalIncome.setTextColor(requireContext().getColor(R.color.expense_color))
        renderBudgetModeAmounts(state, symbol)
    } else {
        budgetOverviewJob?.cancel()
        tvBudgetScopeNote.visibility = View.GONE
        tvTotalExpenseLabel.setText(R.string.total_expense)
        tvTotalIncomeLabel.setText(R.string.total_income)
        tvDailyAvgLabel.text = if (state.isMonthMode) "日均支出" else "月均支出"
        tvTotalExpense.text = "$symbol${AmountFormatHelper.formatAmount(state.totalExpense)}"
        tvTotalIncome.text = "$symbol${AmountFormatHelper.formatAmount(state.totalIncome)}"
        tvDailyAvg.text = "$symbol${AmountFormatHelper.formatAmount(state.dailyAvg)}"
        tvTotalExpense.setTextColor(requireContext().getColor(R.color.expense_color))
        tvTotalIncome.setTextColor(requireContext().getColor(R.color.income_color))
        tvDailyAvg.setTextColor(requireContext().getColor(R.color.stats_segmented_text_active))
    }
    updateCategoryTabStyles(isCategoryExpense)
    updateOverviewExpandState()
    return budgetMode
}

internal fun StatsFragment.renderBudgetModeAmounts(state: StatsUiState, symbol: String) {
    budgetOverviewJob?.cancel()
    tvTotalExpense.text = "—"
    tvDailyAvg.text = "—"
    tvDailyAvg.setTextColor(requireContext().getColor(R.color.stats_segmented_text_active))
    val range = budgetStatsYearMonthRange(state) ?: return
    if (range.first != range.second) {
        renderPeriodBudgetAmounts(state, symbol, range)
        return
    }
    budgetOverviewJob = viewLifecycleOwner.lifecycleScope.launch {
        val (totalBudget, spentAmount) = withContext(Dispatchers.IO) {
            val budgetBookName = budgetBookNameOf(state)
            val db = AppDatabase.getDatabase(requireContext())
            val budgets = db.budgetDao().getTotalBudgetsBetween(
                    startYearMonth = range.first,
                    endYearMonth = range.second,
                    bookName = budgetBookName
                )
                .filter { state.selectedCurrency == null || state.selectedCurrency == it.currency }
            val budgetTotal = budgets.takeIf { it.isNotEmpty() }?.sumOf { it.amount }
            val spent = if (state.selectedCurrency == null) {
                val budgetService = BudgetService(db.budgetDao(), db.billDao(), db.categoryDao())
                yearMonthsBetween(range).sumOf { yearMonth ->
                    budgetService.getMonthSpend(budgetBookName, categoryId = null, yearMonth)
                }
            } else {
                state.totalExpense
            }
            budgetTotal to spent
        }
        if (!isStatsBudgetModeEnabled(state)) return@launch
        tvTotalIncome.text = "$symbol${AmountFormatHelper.formatAmount(spentAmount)}"
        tvBudgetScopeNote.visibility = if (kotlin.math.abs(spentAmount - state.totalExpense) >= 0.01) {
            View.VISIBLE
        } else {
            View.GONE
        }
        if (totalBudget == null) {
            tvTotalExpense.setText(R.string.budget_not_set_short)
            tvDailyAvg.text = "—"
            return@launch
        }
        val remaining = totalBudget - spentAmount
        tvTotalExpense.text = "$symbol${AmountFormatHelper.formatAmount(totalBudget)}"
        tvDailyAvg.text = "$symbol${AmountFormatHelper.formatAmount(remaining)}"
        // 按用量占比上色，而不是"还剩多少"：剩 79.81（已花 95%）涂绿色，
        // 语义上是"好"，用户完全看不出快超支了。三档与 BudgetAdapter 一致。
        tvDailyAvg.setTextColor(budgetUsageColor(spentAmount, totalBudget))
    }
}

internal fun StatsFragment.budgetUsageColor(spent: Double, budget: Double): Int =
    BudgetUi.usageColor(requireContext(), spent, budget)

internal fun StatsFragment.renderPeriodBudgetAmounts(
    state: StatsUiState,
    symbol: String,
    range: Pair<String, String>
) {
    budgetOverviewJob = viewLifecycleOwner.lifecycleScope.launch {
        val summary = withContext(Dispatchers.IO) { loadPeriodBudgetSummary(state, range) }
        if (!isStatsBudgetModeEnabled(state)) return@launch
        tvBudgetScopeNote.visibility = View.GONE
        when {
            summary.mixedCurrency -> {
                tvTotalExpense.setText(R.string.budget_mixed_currency_short)
                tvDailyAvg.text = "—"
            }
            summary.budgetedMonths == 0 -> {
                tvTotalExpense.setText(R.string.budget_not_set_short)
                tvDailyAvg.text = "—"
            }
            else -> {
                val remaining = summary.remaining
                tvTotalExpenseLabel.text = getString(R.string.budget_amount_months_fmt, summary.budgetedMonths)
                tvTotalIncomeLabel.setText(R.string.budget_same_period_spent_short)
                tvDailyAvgLabel.setText(
                    if (remaining >= 0.0) R.string.budget_surplus_short else R.string.budget_overspent_short
                )
                tvTotalExpense.text = "$symbol${AmountFormatHelper.formatAmount(summary.budget)}"
                tvTotalIncome.text = "$symbol${AmountFormatHelper.formatAmount(summary.spent)}"
                tvDailyAvg.text = "$symbol${AmountFormatHelper.formatAmount(kotlin.math.abs(remaining))}"
                tvDailyAvg.setTextColor(budgetUsageColor(summary.spent, summary.budget))
            }
        }
    }
}

internal fun StatsFragment.budgetBookNameOf(state: StatsUiState): String =
    state.viewScope?.singleBookName ?: state.selectedBookName ?: ""

internal suspend fun StatsFragment.loadPeriodBudgetSummary(
    state: StatsUiState,
    range: Pair<String, String>
): BudgetPeriodSummary.Summary {
    val budgetBookName = budgetBookNameOf(state)
    val db = AppDatabase.getDatabase(requireContext())
    val budgets = db.budgetDao()
        .getTotalBudgetsBetween(range.first, range.second, budgetBookName)
        .filter { state.selectedCurrency == null || state.selectedCurrency == it.currency }
    val monthSpend = if (state.selectedCurrency == null) {
        val budgetService = BudgetService(db.budgetDao(), db.billDao(), db.categoryDao())
        budgets.map { it.yearMonth }.distinct().associateWith { yearMonth ->
            budgetService.getMonthSpend(budgetBookName, categoryId = null, yearMonth)
        }
    } else {
        state.timeReports
            .groupBy { it.dateString.take(7) }
            .mapValues { (_, reports) -> reports.sumOf { it.expense } }
    }
    val now = Calendar.getInstance()
    val currentYearMonth = String.format(
        Locale.US, "%04d-%02d", now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1
    )
    return BudgetPeriodSummary.summarize(budgets, monthSpend, currentYearMonth)
}

internal fun StatsFragment.renderMemberStats(state: StatsUiState, symbol: String) {
    memberStatsJob?.cancel()
    val bookName = state.selectedBookName ?: run {
        layoutMemberStats.removeAllViews()
        hasSharedMembers = false
        updateMemberStatsVisibility()
        return
    }
    memberStatsJob = viewLifecycleOwner.lifecycleScope.launch {
        val budgetYearMonth = memberBudgetYearMonth(state)
        val supportsMonthlyBudget = budgetYearMonth != null
        val (members, totalBudget) = withContext(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(requireContext())
            val ledger = db.sharedLedgerDao().getByBookName(bookName)
                ?: return@withContext emptyList<SharedMember>() to null
            val allMembers = db.sharedMemberDao().getByLedgerId(ledger.id).sortedBy { it.joinOrder }
            val members = if (state.viewScope?.scope?.members == LedgerMemberScope.MINE) {
                allMembers.filter { it.isLocal }
            } else {
                allMembers
            }
            val budget = if (supportsMonthlyBudget) {
                db.budgetDao().getTotalBudget(requireNotNull(budgetYearMonth), bookName)?.takeIf {
                    state.selectedCurrency == null || state.selectedCurrency == it.currency
                }
            } else {
                null
            }
            members to budget
        }
        layoutMemberStats.removeAllViews()
        hasSharedMembers = members.isNotEmpty()
        updateMemberStatsVisibility()
        members.forEach { member ->
            val name = member.resolvedName()
            val stat = state.memberStats.firstOrNull { it.memberId == member.memberId }
                ?: MemberStat(member.memberId, 0.0, 0.0)
            val card = layoutInflater.inflate(R.layout.item_stats_member_summary, layoutMemberStats, false)
            card.findViewById<TextView>(R.id.tv_member_avatar).apply {
                text = name.firstOrNull()?.toString().orEmpty()
                setBackgroundResource(
                    if (member.isLocal) R.drawable.bg_stats_member_avatar_local
                    else R.drawable.bg_stats_member_avatar_remote
                )
                contentDescription = "$name 的头像"
            }
            card.findViewById<TextView>(R.id.tv_member_name).text = name
            card.findViewById<TextView>(R.id.tv_member_role).text =
                if (member.isLocal) "我 · 本机成员" else "另一位成员"
            card.findViewById<TextView>(R.id.tv_member_expense).text =
                "$symbol${AmountFormatHelper.formatAmount(stat.expense)}"
            card.findViewById<View>(R.id.row_member_budget_remaining).visibility =
                if (supportsMonthlyBudget) View.VISIBLE else View.GONE
            card.findViewById<TextView>(R.id.tv_member_budget_remaining).apply {
                val memberLimit = totalBudget?.let {
                    MemberBudgetAllocation.amountFor(it.amount, it.memberBudgetAllocations, member.memberId)
                }
                val remaining = memberLimit?.minus(stat.expense)
                text = when {
                    !supportsMonthlyBudget -> "—"
                    remaining == null -> getString(R.string.budget_not_set_short)
                    else -> "$symbol${AmountFormatHelper.formatAmount(remaining)}"
                }
                setTextColor(requireContext().getColor(
                    if (remaining != null && remaining < 0.0) R.color.expense_color
                    else R.color.stats_segmented_text_active
                ))
            }
            layoutMemberStats.addView(card)
        }
    }
}

internal fun StatsFragment.updateMemberStatsVisibility() {
    updateOverviewExpandState()
}

internal fun StatsFragment.updateFeatureEntryStatus(state: StatsUiState) {
    val yearMonth = String.format(Locale.getDefault(), "%04d-%02d", state.year, state.month + 1)
    val normalizedBook = state.selectedBookName
        ?.let { BookAccountManager.normalizeBookName(it) }
        .orEmpty()
    val daoBookName = if (normalizedBook == BookAccountManager.ALL_BOOK) "" else normalizedBook
    val supportsBudgetSummary = state.viewScope?.supportsBudgetSummary != false
    val periodRange = budgetStatsYearMonthRange(state)?.takeIf { it.first != it.second }
    val key = if (periodRange != null) {
        "${periodRange.first}~${periodRange.second}|${budgetBookNameOf(state)}|" +
            "${state.selectedCurrency}|${state.totalExpense}|${state.viewScope?.signature.orEmpty()}"
    } else {
        "$yearMonth|$daoBookName|${state.viewScope?.signature.orEmpty()}"
    }
    if (key == lastFeatureEntryStatusKey) return
    lastFeatureEntryStatusKey = key
    tvBudgetEntryTitle.setText(
        when (budgetEntryPeriodOf(periodRange)) {
            BudgetEntryPeriod.YEARLY -> R.string.budget_yearly_title
            BudgetEntryPeriod.RANGE -> R.string.budget_period_title
            BudgetEntryPeriod.MONTHLY -> R.string.budget_monthly_total
        }
    )
    featureEntryStatusJob?.cancel()
    featureEntryStatusJob = viewLifecycleOwner.lifecycleScope.launch {
        val status = withContext(Dispatchers.IO) {
            // P2-9: use application context
        val db = AppDatabase.getDatabase(requireNotNull(activity).application)
            val budgetService = BudgetService(db.budgetDao(), db.billDao(), db.categoryDao())
            val periodSummary = if (supportsBudgetSummary && periodRange != null) {
                loadPeriodBudgetSummary(state, periodRange)
            } else {
                null
            }
            val budgets = if (supportsBudgetSummary && periodRange == null) {
                budgetService.getMonthBudgetsWithProgress(daoBookName, yearMonth)
            } else {
                emptyList()
            }
            val budgetProgress = budgets
                .filter {
                    it.budget.categoryKey != com.taostudio.tapaccounting.data.local.entity.Budget.TOTAL_CATEGORY_KEY &&
                        it.progress.status == BudgetService.BudgetStatus.EXCEEDED
                }
                .maxByOrNull { -it.progress.remaining }
                ?: budgets.firstOrNull {
                    it.budget.categoryKey == com.taostudio.tapaccounting.data.local.entity.Budget.TOTAL_CATEGORY_KEY
                }
                ?: budgets.maxByOrNull { it.progress.percent }

            fun isBookInView(bookName: String): Boolean {
                val scope = state.viewScope
                return if (scope != null) {
                    BookAccountManager.normalizeBookName(bookName) in scope.selectedBookNames
                } else {
                    daoBookName.isBlank() || BookAccountManager.normalizeBookName(bookName) == daoBookName
                }
            }

            val pendingCount = db.recurringPatternDao()
                .getByStatus(RecurringStatus.SUGGESTED)
                .count { isBookInView(it.bookName) }
            val confirmed = db.recurringPatternDao()
                .getByStatus(RecurringStatus.CONFIRMED)
                .filter { isBookInView(it.bookName) }
            val now = System.currentTimeMillis()
            val dueSoonAt = now + 3L * 24L * 3600_000L
            val dueSoonCount = confirmed.count { pattern ->
                val expectedAt = pattern.nextExpectedAt ?: return@count false
                expectedAt in now..dueSoonAt
            }

            val budgetText = if (!supportsBudgetSummary) {
                "当前查看范围不汇总预算"
            } else if (periodSummary != null) {
                when {
                    periodSummary.mixedCurrency -> getString(R.string.budget_period_mixed_currency)
                    periodSummary.budgetedMonths == 0 -> getString(R.string.budget_entry_status_empty)
                    periodSummary.overMonths > 0 -> getString(
                        R.string.budget_period_over_fmt,
                        periodSummary.overMonths,
                        periodSummary.budgetedMonths
                    )
                    else -> getString(R.string.budget_period_ok_fmt, periodSummary.budgetedMonths)
                }
            } else budgetProgress?.let {
                val progress = it.progress
                when {
                    progress.status == BudgetService.BudgetStatus.EXCEEDED &&
                        it.budget.categoryKey != com.taostudio.tapaccounting.data.local.entity.Budget.TOTAL_CATEGORY_KEY ->
                        getString(
                            R.string.budget_entry_over_category_fmt,
                            it.budget.categoryName ?: getString(R.string.budget_monthly_total),
                            -progress.remaining
                        )
                    progress.status == BudgetService.BudgetStatus.EXCEEDED ->
                        getString(R.string.budget_status_exceeded)
                    progress.remaining >= 0 ->
                        if (progress.isMonthClosed) {
                            // 月份已结束：不再显示"每天 ¥0"，改为说明状态（COMFORT-REVIEW 第 17 条）
                            getString(R.string.budget_month_closed_remaining_fmt, progress.remaining)
                        } else {
                            getString(
                                R.string.budget_entry_remaining_daily_fmt,
                                progress.remaining,
                                progress.dailyRemainingAllowance
                            )
                        }
                    else -> getString(
                        R.string.budget_entry_status_fmt,
                        progress.percent * 100
                    )
                }
            } ?: getString(R.string.budget_entry_status_empty)

            val recurringText = when {
                pendingCount > 0 -> getString(R.string.recurring_entry_status_pending, pendingCount)
                dueSoonCount > 0 -> getString(R.string.recurring_entry_status_due, dueSoonCount)
                confirmed.isNotEmpty() -> getString(R.string.recurring_entry_status_confirmed, confirmed.size)
                else -> getString(R.string.recurring_entry_status_empty)
            }

            budgetText to recurringText
        }
        tvBudgetStatus.text = status.first
        tvRecurringStatus.text = status.second
    }
}

internal fun StatsFragment.refreshFeatureEntryStatus() {
    lastFeatureEntryStatusKey = null
    if (isFeatureEntryViewsInitialized()) {
        updateFeatureEntryStatus(viewModel.uiState.value)
    }
}

internal fun StatsFragment.scheduleCategoryChartUpdate(state: StatsUiState, listSize: Int) {
    val isHeavyRender = state.bills.size > StatsFragment.CHART_ANIMATE_MAX_BILLS ||
        listSize > StatsFragment.CHART_ANIMATE_MAX_ITEMS
    val delayMs = if (isHeavyRender) StatsFragment.CHART_HEAVY_RENDER_DELAY_MS else 0L
    chartRenderJob?.cancel()
    chartRenderJob = viewLifecycleOwner.lifecycleScope.launch {
        val effectiveDelay = if (delayMs <= 0L) 18L else delayMs
        perfStage = if (effectiveDelay == 18L) "chart:nextFrame" else "chart:delayed(${effectiveDelay}ms)"
        delay(effectiveDelay)
        if (!isAdded) return@launch
        perfStage = "chart:delayedRender"
        updateCategoryChart(viewModel.uiState.value)
    }
}

internal fun StatsFragment.playEnterAnimationIfNeeded() {
    if (hasPlayedEnterAnimation) return
    hasPlayedEnterAnimation = true
    val targets = listOf(topPanel, statsContentContainer)
    targets.forEach { view ->
        view.animate().cancel()
        view.alpha = 0.94f
        view.animate()
            .alpha(1f)
            .setDuration(StatsFragment.ENTER_ANIM_DURATION_MS)
            .start()
    }
}

internal fun StatsFragment.playModeSwitchAnimation(state: StatsUiState) {
    if (state.bills.size >= StatsFragment.CHART_ANIMATE_MAX_BILLS) return
    val now = SystemClock.elapsedRealtime()
    if (now - lastModeSwitchAnimAt < StatsFragment.MODE_SWITCH_ANIM_MIN_INTERVAL_MS) return
    lastModeSwitchAnimAt = now
    tvDateSelector.animate().cancel()
    tvDateSelector.alpha = 0.86f
    tvDateSelector.animate()
        .alpha(1f)
        .setDuration(UiMotion.FAST)
        .setInterpolator(UiMotion.STANDARD_EASING)
        .start()
    animateContentTransition()
}

internal fun StatsFragment.setupPieChart() {
    pieChart.description.isEnabled = false
    pieChart.legend.isEnabled = false
    pieChart.isDrawHoleEnabled = true
    pieChart.setHoleColor(ContextCompat.getColor(requireContext(), R.color.surface_card))
    pieChart.setUsePercentValues(true)
    pieChart.setTransparentCircleColor(ContextCompat.getColor(requireContext(), R.color.surface_card))
    pieChart.setTransparentCircleAlpha(0)
    pieChart.setCenterTextColor(ContextCompat.getColor(requireContext(), R.color.text_primary))
    pieChart.holeRadius = 58f
    pieChart.rotationAngle = 270f
    pieChart.isRotationEnabled = true
    pieChart.setEntryLabelColor(Color.TRANSPARENT)
    pieChart.setExtraOffsets(36f, 20f, 36f, 20f)
    pieChart.setNoDataText("暂无图表数据")
    pieChart.setNoDataTextColor(ContextCompat.getColor(requireContext(), R.color.text_tertiary))
    pieChart.useSmallSliceLabelRenderer()
    pieChart.setOnChartValueSelectedListener(object : OnChartValueSelectedListener {
        override fun onValueSelected(e: Entry?, h: Highlight?) {
            val label = (e as? PieEntry)?.label ?: return
            val index = categoryAdapter.findPositionByCategory(label)
            if (index >= 0) {
                categoryAdapter.pinCategory(label)
                (rvCategoryList.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(0, 0)
                rvCategoryList.post { rvCategoryList.smoothScrollToPosition(0) }
            }
        }

        override fun onNothingSelected() {
            categoryAdapter.clearPinCategory()
        }
    })
}

internal fun StatsFragment.updateCategoryChart(rawState: StatsUiState) {
    val state = applyCategoryFilter(rawState)
    // 空 palette 兜底：避免 palette[i % 0] / palette[0] 崩溃（ArithmeticException / IndexOutOfBounds）。
    val palette = chartColors.ifEmpty { listOf(android.graphics.Color.GRAY) }
    runCatching { categoryAdapter.setColors(palette) }
    val targetStats = if (isCategoryExpense) state.categoryStatsExpense else state.categoryStatsIncome
    val total = targetStats.sumOf { it.amount }

    if (targetStats.isNotEmpty() && total > 0) {
        // 按原始顺序（大→小，与下方列表一致）建立「分类名→颜色」映射
        val colorByName = targetStats.mapIndexed { i, stat ->
            stat.categoryName to palette[i % palette.size]
        }.toMap()

        val sortedStats = targetStats.sortedBy { it.amount }
        val labeledCount = sortedStats.count { it.percentage >= PIE_MIN_LABEL_PERCENT }
        val pieEntries = sortedStats.map { PieEntry(it.amount.toFloat(), it.categoryName) }
        val sliceColors = sortedStats.map { colorByName[it.categoryName] ?: palette[0] }
        val labelSize = when {
            labeledCount >= 12 -> 8.0f
            labeledCount >= 9 -> 8.5f
            else -> 9.5f
        }

        val pieDataSet = SmallSliceLabelPieDataSet(pieEntries, total).apply {
            colors = sliceColors
            xValuePosition = PieDataSet.ValuePosition.OUTSIDE_SLICE
            yValuePosition = PieDataSet.ValuePosition.OUTSIDE_SLICE
            valueLinePart1OffsetPercentage = 100f
            valueLinePart1Length = if (labeledCount >= 8) 0.24f else 0.30f
            valueLinePart2Length = if (labeledCount >= 8) 0.45f else 0.65f
            selectionShift = 4f
            setValueLineVariableLength(true)
            setUsingSliceColorAsValueLineColor(true)
            valueTextSize = labelSize
            setValueTextColors(sliceColors)
            valueFormatter = object : com.github.mikephil.charting.formatter.ValueFormatter() {
                override fun getFormattedValue(value: Float): String = ""
                override fun getPieLabel(value: Float, pieEntry: PieEntry): String {
                    if (!shouldShowLabel(pieEntry)) return ""
                    val pct = if (total > 0) (pieEntry.value / total * 100f) else 0f
                    return "${pieEntry.label} ${String.format(java.util.Locale.getDefault(), "%.1f%%", pct)}"
                }
            }
        }

        pieChart.data = PieData(pieDataSet)
        val centerTitle = if (isCategoryExpense) "支出占比" else "收入占比"
        val symbol = state.selectedCurrency?.let { runCatching { CurrencyManager.getSymbol(it) }.getOrDefault("¥") } ?: "¥"
        pieChart.centerText = "$centerTitle\n$symbol${AmountFormatHelper.formatAmount(total)}"
        pieChart.rotationAngle = computeBalancedPieRotation(pieEntries.map { it.value }, total)
        pieChart.setCenterTextSize(12f)
        context?.let { pieChart.setCenterTextColor(ContextCompat.getColor(it, R.color.text_primary)) }
        pieChart.setDrawEntryLabels(false)
        if (isAdded) runCatching { pieChart.animateY(260) }

        // 把颜色映射同步给列表 Adapter，使图标背景色/进度条颜色与饼图一致
        runCatching { categoryAdapter.setColorMap(colorByName) }
    } else {
        pieChart.clear()
    }

    pieChart.legend.isEnabled = false
    pieChart.invalidate()
}

internal fun StatsFragment.animateContentTransition() {
    val container = statsContentContainer ?: return
    container.animate().cancel()
    container.alpha = 0.6f
    container.translationY = 12f
    container.animate()
        .alpha(1f)
        .translationY(0f)
        .setDuration(UiMotion.NORMAL)
        .setInterpolator(UiMotion.STANDARD_EASING)
        .start()
    val overview = view?.findViewById<View>(R.id.tv_balance)?.parent as? View
    overview?.let {
        it.animate().cancel()
        it.alpha = 0.7f
        it.animate()
            .alpha(1f)
            .setDuration(UiMotion.FAST)
            .setInterpolator(UiMotion.STANDARD_EASING)
            .start()
    }
}

internal fun StatsFragment.updateOverviewExpandState() {
    val budgetMode = isStatsBudgetModeEnabled(viewModel.uiState.value)
    val hasExpandableContent = !budgetMode || hasSharedMembers
    btnOverviewExpandArea.visibility = if (hasExpandableContent) View.VISIBLE else View.GONE
    layoutOverviewExtra.visibility =
        if (isOverviewExpanded && !budgetMode) View.VISIBLE else View.GONE
    layoutMemberStatsSection.visibility =
        if (isOverviewExpanded && hasSharedMembers) View.VISIBLE else View.GONE
    if (ivOverviewExpand is ImageView) {
        (ivOverviewExpand as ImageView).animate().rotation(if (isOverviewExpanded) 180f else 0f).setDuration(180).start()
    }
}

internal fun StatsFragment.updateModeTabStyles(isMonthMode: Boolean) {
    val ctx = context ?: return
    val activeColor = ContextCompat.getColor(ctx, R.color.stats_segmented_text_active)
    val inactiveColor = ContextCompat.getColor(ctx, R.color.stats_segmented_text_inactive)
    btnModeMonth.setTextColor(if (isMonthMode) activeColor else inactiveColor)
    btnModeYear.setTextColor(if (isMonthMode) inactiveColor else activeColor)
    indicatorModeMonth.setBackgroundColor(if (isMonthMode) activeColor else Color.TRANSPARENT)
    indicatorModeYear.setBackgroundColor(if (isMonthMode) Color.TRANSPARENT else activeColor)
}

internal fun StatsFragment.updateCategoryTabStyles(isExpenseTab: Boolean) {
    val ctx = context ?: return
    val activeColor = ContextCompat.getColor(ctx, R.color.stats_segmented_text_active)
    val inactiveColor = ContextCompat.getColor(ctx, R.color.stats_segmented_text_inactive)
    val expTv = btnCategoryExpense.findViewByType(TextView::class.java)
    val incTv = btnCategoryIncome.findViewByType(TextView::class.java)
    expTv?.setTextColor(if (isExpenseTab) activeColor else inactiveColor)
    incTv?.setTextColor(if (isExpenseTab) inactiveColor else activeColor)
    btnCategoryExpense.setBackgroundResource(if (isExpenseTab) R.drawable.bg_stats_segmented_selected else R.drawable.bg_stats_segmented_unselected)
    btnCategoryIncome.setBackgroundResource(if (isExpenseTab) R.drawable.bg_stats_segmented_unselected else R.drawable.bg_stats_segmented_selected)
    btnCategoryExpense.elevation = if (isExpenseTab) 2f else 0f
    btnCategoryIncome.elevation = if (isExpenseTab) 0f else 2f
}

private fun <T : View> View.findViewByType(clazz: Class<T>): T? {
    if (clazz.isInstance(this)) return this as T
    if (this is ViewGroup) {
        for (i in 0 until childCount) {
            val child = getChildAt(i).findViewByType(clazz)
            if (child != null) return child
        }
    }
    return null
}

internal fun StatsFragment.renderInsights(report: InsightReport) {
    val visible = Prefs.isInsightCardsEnabled(requireContext()) && report.comparisonLabel.isNotEmpty()
    cardInsights.visibility = if (visible) View.VISIBLE else View.GONE
    if (!visible) {
        insightCardAdapter.submitList(emptyList())
        return
    }
    tvInsightComparison.text = report.comparisonLabel
    insightCardAdapter.submitList(report.cards)
    rvInsightCards.visibility = if (report.cards.isEmpty()) View.GONE else View.VISIBLE
    tvInsightEmpty.visibility = if (report.cards.isEmpty()) View.VISIBLE else View.GONE
}

internal fun StatsFragment.onInsightClick(card: InsightCardModel) {
    when (val action = card.action) {
        is InsightAction.OpenCategory -> showSubCategoryDetails(action.categoryName, isExpense = true)
        is InsightAction.OpenBill -> {
            val bill = viewModel.uiState.value.bills.firstOrNull { it.id == action.billId } ?: return
            BillListBottomSheet(card.title, listOf(bill)).show(childFragmentManager, "insight_bill")
        }
        null -> Unit
    }
}
