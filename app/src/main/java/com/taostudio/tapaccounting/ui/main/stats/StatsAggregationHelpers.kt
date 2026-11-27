package com.taostudio.tapaccounting.ui.main.stats

import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.BillStatsContribution
import com.taostudio.tapaccounting.logic.StatsAmountResolver
import java.util.Calendar
import java.util.Locale

/**
 * 统计页纯函数集合：统计区间推导、渲染 key 去重、分类名解析与本地分类过滤。
 *
 * 本文件只放无状态逻辑，禁止持有 View / Context / Fragment 引用。
 * 所有取整、比较与 hash 计算必须与原 `StatsFragment` 内实现逐字节一致。
 */

internal fun Calendar.yearMonth(): String = String.format(
    Locale.US,
    "%04d-%02d",
    get(Calendar.YEAR),
    get(Calendar.MONTH) + 1
)

internal fun yearMonthsBetween(range: Pair<String, String>): List<String> {
    val startParts = range.first.split('-')
    val endParts = range.second.split('-')
    if (startParts.size != 2 || endParts.size != 2) return emptyList()
    var year = startParts[0].toIntOrNull() ?: return emptyList()
    var month = startParts[1].toIntOrNull() ?: return emptyList()
    val endYear = endParts[0].toIntOrNull() ?: return emptyList()
    val endMonth = endParts[1].toIntOrNull() ?: return emptyList()
    if (month !in 1..12 || endMonth !in 1..12 || year > endYear ||
        (year == endYear && month > endMonth)
    ) return emptyList()
    return buildList {
        while (year < endYear || year == endYear && month <= endMonth) {
            add(String.format(Locale.US, "%04d-%02d", year, month))
            month += 1
            if (month > 12) {
                month = 1
                year += 1
            }
        }
    }
}

internal fun budgetStatsYearMonthRange(state: StatsUiState): Pair<String, String>? {
    if (state.forcedStartTime == null && state.forcedEndTime == null) {
        return if (state.isMonthMode) {
            val month = String.format(Locale.US, "%04d-%02d", state.year, state.month + 1)
            month to month
        } else {
            String.format(Locale.US, "%04d-01", state.year) to
                String.format(Locale.US, "%04d-12", state.year)
        }
    }
    val start = state.forcedStartTime ?: return null
    val end = state.forcedEndTime ?: return null
    if (end < start || end == Long.MAX_VALUE) return null
    val startCalendar = Calendar.getInstance().apply { timeInMillis = start }
    val endCalendar = Calendar.getInstance().apply { timeInMillis = end }
    val startsAtMonthBoundary = startCalendar.get(Calendar.DAY_OF_MONTH) == 1 &&
        startCalendar.get(Calendar.HOUR_OF_DAY) == 0 &&
        startCalendar.get(Calendar.MINUTE) == 0 &&
        startCalendar.get(Calendar.SECOND) == 0 &&
        startCalendar.get(Calendar.MILLISECOND) == 0
    val expectedEnd = (endCalendar.clone() as Calendar).apply {
        set(Calendar.DAY_OF_MONTH, getActualMaximum(Calendar.DAY_OF_MONTH))
        set(Calendar.HOUR_OF_DAY, 23)
        set(Calendar.MINUTE, 59)
        set(Calendar.SECOND, 59)
        set(Calendar.MILLISECOND, 999)
    }.timeInMillis
    if (!startsAtMonthBoundary || end != expectedEnd) return null
    return startCalendar.yearMonth() to endCalendar.yearMonth()
}

internal fun memberBudgetYearMonth(state: StatsUiState): String? {
    if (state.forcedStartTime == null && state.forcedEndTime == null) {
        return if (state.isMonthMode) {
            String.format(Locale.US, "%04d-%02d", state.year, state.month + 1)
        } else {
            null
        }
    }
    val start = state.forcedStartTime ?: return null
    val end = state.forcedEndTime ?: return null
    val startCalendar = Calendar.getInstance().apply { timeInMillis = start }
    val isMonthStart = startCalendar.get(Calendar.DAY_OF_MONTH) == 1 &&
        startCalendar.get(Calendar.HOUR_OF_DAY) == 0 &&
        startCalendar.get(Calendar.MINUTE) == 0 &&
        startCalendar.get(Calendar.SECOND) == 0 &&
        startCalendar.get(Calendar.MILLISECOND) == 0
    if (!isMonthStart) return null
    val expectedEnd = (startCalendar.clone() as Calendar).apply {
        add(Calendar.MONTH, 1)
        add(Calendar.MILLISECOND, -1)
    }.timeInMillis
    return if (end == expectedEnd) {
        String.format(
            Locale.US,
            "%04d-%02d",
            startCalendar.get(Calendar.YEAR),
            startCalendar.get(Calendar.MONTH) + 1
        )
    } else {
        null
    }
}

/**
 * 预算入口小卡标题的区间归属：年视图（全年 01~12）不再沿用「本月」文案。
 * 纯函数，供 [StatsFragment.updateFeatureEntryStatus] 与单测共用。
 */
internal enum class BudgetEntryPeriod {
    MONTHLY,
    YEARLY,
    RANGE
}

/**
 * 统计概览三格点击路由（预算错位回归核心）。
 *
 * 背景：预算模式把三格文案换成「预算 / 已支出(同期支出) / 剩余」，
 * 但点击仍沿用「支出 / 收入」旧槽位，导致点预算看支出、点已支出看收入。
 * 所有分支收敛到这里，Fragment 只做 startActivity / showBottomSheet。
 */
internal enum class StatsOverviewSlot {
    FIRST,
    SECOND,
    THIRD
}

internal enum class StatsOverviewClickAction {
    SHOW_EXPENSE_BILLS,
    SHOW_INCOME_BILLS,
    OPEN_BUDGET_MANAGE,
    OPEN_BUDGET_YEAR,
    NONE
}

internal fun resolveStatsOverviewClickAction(
    budgetMode: Boolean,
    slot: StatsOverviewSlot,
    isYearRange: Boolean
): StatsOverviewClickAction = if (!budgetMode) {
    when (slot) {
        StatsOverviewSlot.FIRST -> StatsOverviewClickAction.SHOW_EXPENSE_BILLS
        StatsOverviewSlot.SECOND -> StatsOverviewClickAction.SHOW_INCOME_BILLS
        StatsOverviewSlot.THIRD -> StatsOverviewClickAction.NONE
    }
} else {
    when (slot) {
        StatsOverviewSlot.FIRST -> if (isYearRange) {
            StatsOverviewClickAction.OPEN_BUDGET_YEAR
        } else {
            StatsOverviewClickAction.OPEN_BUDGET_MANAGE
        }
        StatsOverviewSlot.SECOND -> StatsOverviewClickAction.SHOW_EXPENSE_BILLS
        StatsOverviewSlot.THIRD -> if (isYearRange) {
            StatsOverviewClickAction.OPEN_BUDGET_YEAR
        } else {
            StatsOverviewClickAction.OPEN_BUDGET_MANAGE
        }
    }
}

/** 预算模式第二格标题：年视图「同期支出账单」，月视图「已支出账单」。 */
internal fun budgetSpentBillsTitle(isYearRange: Boolean): String =
    if (isYearRange) "同期支出账单" else "已支出账单"

/** 预算落地页：单月进月预算管理，多月进年度预算（取结束年份）。 */
internal sealed interface BudgetDestination {
    data class Manage(val yearMonth: String?, val bookName: String) : BudgetDestination
    data class Year(val year: Int, val bookName: String) : BudgetDestination
}

internal fun resolveBudgetDestination(
    range: Pair<String, String>?,
    bookName: String
): BudgetDestination {
    if (range != null && range.first != range.second) {
        val year = range.second.take(4).toIntOrNull()
            ?: range.first.take(4).toIntOrNull()
            ?: 0
        return BudgetDestination.Year(year, bookName)
    }
    return BudgetDestination.Manage(range?.first, bookName)
}

internal fun budgetEntryPeriodOf(periodRange: Pair<String, String>?): BudgetEntryPeriod = when {
    periodRange == null -> BudgetEntryPeriod.MONTHLY
    periodRange.first.endsWith("-01") &&
        periodRange.second == periodRange.first.take(4) + "-12" -> BudgetEntryPeriod.YEARLY
    else -> BudgetEntryPeriod.RANGE
}

internal fun buildScreenRenderKey(state: StatsUiState, selectedCategories: Set<String>): Long {
    var acc = 1469598103934665603L
    acc = (acc xor state.year.toLong()).times(1099511628211L)
    acc = (acc xor state.month.toLong()).times(1099511628211L)
    acc = (acc xor if (state.isMonthMode) 1L else 0L).times(1099511628211L)
    acc = (acc xor state.dateLabel.hashCode().toLong()).times(1099511628211L)
    acc = (acc xor state.totalExpense.toRawBits()).times(1099511628211L)
    acc = (acc xor state.totalIncome.toRawBits()).times(1099511628211L)
    acc = (acc xor state.balance.toRawBits()).times(1099511628211L)
    acc = (acc xor state.dailyAvg.toRawBits()).times(1099511628211L)
    acc = (acc xor state.totalTransfer.toRawBits()).times(1099511628211L)
    acc = (acc xor state.totalRepayment.toRawBits()).times(1099511628211L)
    acc = (acc xor state.totalRefund.toRawBits()).times(1099511628211L)
    acc = (acc xor state.viewScope?.signature.hashCode().toLong()).times(1099511628211L)
    acc = (acc xor selectedCategories.hashCode().toLong()).times(1099511628211L)
    acc = (acc xor categoryStatsFingerprint(state.categoryStatsExpense)).times(1099511628211L)
    acc = (acc xor categoryStatsFingerprint(state.categoryStatsIncome)).times(1099511628211L)
    return acc xor state.bills.size.toLong()
}

internal fun buildCategoryListRenderKey(
    list: List<CategoryStat>,
    isExpense: Boolean,
    symbol: String
): Long {
    var acc = if (isExpense) 1L else 2L
    acc = (acc * 31) + symbol.hashCode().toLong()
    list.forEach {
        acc = (acc * 31) + it.categoryName.hashCode().toLong()
        acc = (acc * 31) + it.amount.toRawBits()
        acc = (acc * 31) + it.percentage.toRawBits().toLong()
        acc = (acc * 31) + it.amountDiffFromLastPeriod.toRawBits()
    }
    return acc
}

internal fun buildChartRenderKey(
    state: StatsUiState,
    list: List<CategoryStat>,
    visibleTotal: Double,
    isCategoryExpense: Boolean
): Long {
    var acc = if (isCategoryExpense) 17L else 29L
    acc = (acc * 31) + (state.selectedCurrency?.hashCode()?.toLong() ?: 0L)
    acc = (acc * 31) + state.bills.size.toLong()
    acc = (acc * 31) + visibleTotal.toRawBits()
    list.forEach {
        acc = (acc * 31) + it.categoryName.hashCode().toLong()
        acc = (acc * 31) + it.amount.toRawBits()
        acc = (acc * 31) + it.percentage.toRawBits().toLong()
    }
    return acc
}

internal fun categoryStatsFingerprint(items: List<CategoryStat>): Long {
    var acc = 1125899906842597L
    items.forEach { item ->
        acc = (acc * 31) + item.categoryName.hashCode().toLong()
        acc = (acc * 31) + item.amount.toRawBits()
        acc = (acc * 31) + item.percentage.toRawBits().toLong()
        acc = (acc * 31) + item.amountDiffFromLastPeriod.toRawBits()
    }
    return acc
}

internal fun extractTopLevelCategory(name: String): String {
    val normalized = name.removePrefix("退款：").removePrefix("退款·").trim()
    return normalized
        .split(Regex("\\s*>\\s*|/::/| - |::|·"))
        .firstOrNull()
        ?.trim()
        .orEmpty()
        .ifEmpty { "未分类" }
}

internal fun extractSecondLevelCategory(name: String): String {
    val normalized = name.removePrefix("退款：").removePrefix("退款·").trim()
    val parts = normalized.split(Regex("\\s*>\\s*|/::/| - |::|·"))
    return when {
        parts.size >= 2 -> parts[1].trim().ifEmpty { parts[0].trim().ifEmpty { "未分类" } }
        parts.isNotEmpty() -> parts[0].trim().ifEmpty { "未分类" }
        else -> "未分类"
    }
}

internal fun isQuickLabel(label: String?): Boolean {
    return label == "\u4eca\u5929" ||
        label == "\u6628\u5929" ||
        label == "\u524d\u5929" ||
        label == "\u672c\u5468" ||
        label == "\u4e0a\u5468" ||
        label == "\u672c\u6708" ||
        label == "\u4e0a\u6708" ||
        label == "\u4eca\u5e74" ||
        label == "\u53bb\u5e74" ||
        label == "\u5168\u90e8"
}

/** 快捷 chip 对应的「日界对齐」时间区间；[Pair.first] 为开始，[Pair.second] 为结束。 */
internal fun statsQuickRangeFor(label: String): Pair<Long?, Long?> {
    var customStart: Long? = null
    var customEnd: Long? = null
    when (label) {
        "\u4eca\u5929" -> {
            val cal = Calendar.getInstance()
            setDayStart(cal)
            customStart = cal.timeInMillis
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u6628\u5929" -> {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            setDayStart(cal)
            customStart = cal.timeInMillis
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u524d\u5929" -> {
            val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -2) }
            setDayStart(cal)
            customStart = cal.timeInMillis
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u672c\u5468" -> {
            val cal = Calendar.getInstance().apply {
                firstDayOfWeek = Calendar.MONDAY
                set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
            }
            setDayStart(cal)
            customStart = cal.timeInMillis
            cal.add(Calendar.DAY_OF_YEAR, 6)
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u4e0a\u5468" -> {
            val cal = Calendar.getInstance().apply {
                firstDayOfWeek = Calendar.MONDAY
                set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
                add(Calendar.WEEK_OF_YEAR, -1)
            }
            setDayStart(cal)
            customStart = cal.timeInMillis
            cal.add(Calendar.DAY_OF_YEAR, 6)
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u672c\u6708" -> {
            val cal = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1) }
            setDayStart(cal)
            customStart = cal.timeInMillis
            cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u4e0a\u6708" -> {
            val cal = Calendar.getInstance().apply {
                add(Calendar.MONTH, -1)
                set(Calendar.DAY_OF_MONTH, 1)
            }
            setDayStart(cal)
            customStart = cal.timeInMillis
            cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u4eca\u5e74" -> {
            val cal = Calendar.getInstance().apply {
                set(Calendar.MONTH, Calendar.JANUARY)
                set(Calendar.DAY_OF_MONTH, 1)
            }
            setDayStart(cal)
            customStart = cal.timeInMillis
            cal.set(Calendar.MONTH, Calendar.DECEMBER)
            cal.set(Calendar.DAY_OF_MONTH, 31)
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u53bb\u5e74" -> {
            val cal = Calendar.getInstance().apply {
                add(Calendar.YEAR, -1)
                set(Calendar.MONTH, Calendar.JANUARY)
                set(Calendar.DAY_OF_MONTH, 1)
            }
            setDayStart(cal)
            customStart = cal.timeInMillis
            cal.set(Calendar.MONTH, Calendar.DECEMBER)
            cal.set(Calendar.DAY_OF_MONTH, 31)
            setDayEnd(cal)
            customEnd = cal.timeInMillis
        }
        "\u5168\u90e8" -> {
            customStart = null
            customEnd = null
        }
    }
    return customStart to customEnd
}

private fun setDayStart(cal: Calendar) {
    cal.set(Calendar.HOUR_OF_DAY, 0)
    cal.set(Calendar.MINUTE, 0)
    cal.set(Calendar.SECOND, 0)
    cal.set(Calendar.MILLISECOND, 0)
}

private fun setDayEnd(cal: Calendar) {
    cal.set(Calendar.HOUR_OF_DAY, 23)
    cal.set(Calendar.MINUTE, 59)
    cal.set(Calendar.SECOND, 59)
    cal.set(Calendar.MILLISECOND, 999)
}

/** 分类匹配纯函数：`selected` 为空视为不过滤（避免与 StatsFragment 扩展函数同名遮蔽导致递归）。 */
internal fun matchesCategorySelection(bill: Bill, selected: Set<String>): Boolean {
    if (selected.isEmpty()) return true
    val normalized = BillDisplayFormatter.stripRefundPrefix(bill.categoryName).trim()
    if (normalized.isBlank()) return false
    val segments = normalized.split(Regex("\\s*>\\s*|/::/| - |::|·"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
    if (segments.isEmpty()) return false
    if (segments.first() in selected) return true
    return segments.any { it in selected }
}

/** 分类过滤：调用侧沿用 Fragment 当前选中的分类集合。 */
internal fun StatsFragment.matchesSelectedCategories(
    bill: Bill,
    selected: Set<String> = selectedCategories
): Boolean = matchesCategorySelection(bill, selected)

/** 概览账单种类：与 StatsViewModel.getXxxBills 口径逐字节一致，供单测回归。 */
internal enum class OverviewBillKind { EXPENSE, INCOME, TRANSFER, REPAYMENT, REFUND }

internal fun filterOverviewBills(bills: List<Bill>, kind: OverviewBillKind): List<Bill> {
    val filtered = when (kind) {
        OverviewBillKind.EXPENSE ->
            bills.filter { !it.excludeFromStats && it.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && it.type == Bill.TYPE_EXPENSE && it.subType != Bill.SUBTYPE_REFUND }
        OverviewBillKind.INCOME ->
            bills.filter { !it.excludeFromStats && it.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && it.type == Bill.TYPE_INCOME && it.subType != Bill.SUBTYPE_REFUND }
        OverviewBillKind.TRANSFER ->
            bills.filter { !it.excludeFromStats && it.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && it.type == Bill.TYPE_TRANSFER && it.subType != Bill.SUBTYPE_REPAYMENT && it.subType != Bill.SUBTYPE_REFUND }
        OverviewBillKind.REPAYMENT ->
            bills.filter { !it.excludeFromStats && it.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && it.type == Bill.TYPE_TRANSFER && it.subType == Bill.SUBTYPE_REPAYMENT }
        OverviewBillKind.REFUND ->
            bills.filter { !it.excludeFromStats && it.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && it.subType == Bill.SUBTYPE_REFUND }
    }
    return filtered.sortedWith(compareByDescending<Bill> { it.time }.thenByDescending { it.id })
}

/** 账单弹窗排序：与 BillListBottomSheet.applySort 同口径。 */
internal fun sortBillsForSheet(bills: List<Bill>, newestFirst: Boolean): List<Bill> =
    if (newestFirst) {
        bills.sortedWith(compareByDescending<Bill> { it.time }.thenByDescending { it.id })
    } else {
        bills.sortedWith(compareBy<Bill> { it.time }.thenBy { it.id })
    }

/** 账单弹窗目标高度：chrome + 列表，封顶 0.9 屏。与 BillListBottomSheet.computeTargetSheetHeight 同口径。 */
internal fun computeBillSheetTargetHeight(
    chromeHeight: Int,
    listHeight: Int,
    screenHeightPx: Int,
    maxRatio: Float = 0.9f
): Int {
    if (screenHeightPx <= 0) return (chromeHeight + listHeight).coerceAtLeast(1)
    val target = chromeHeight.coerceAtLeast(0) + listHeight.coerceAtLeast(0)
    return target.coerceAtMost((screenHeightPx * maxRatio).toInt()).coerceAtLeast(1)
}

/** 分类行排序（含置顶搬移）：与 CategoryStatsAdapter.displayItems 同口径，可单测。 */
internal fun orderedCategoryItems(
    items: List<CategoryStat>,
    pinnedCategory: String?
): List<CategoryStat> {
    val pinned = pinnedCategory ?: return items
    val index = items.indexOfFirst { it.categoryName == pinned }
    if (index <= 0) return items
    return buildList {
        add(items[index])
        items.forEachIndexed { i, stat -> if (i != index) add(stat) }
    }
}

/**
 * 主题色落定：colorMap 优先，否则按位置取 palette，palette 为空时回退 [fallbackColor]。
 * Adapter 侧传入 Color.GRAY，单测侧传入任意哨兵值即可验证“空 palette 不崩”。
 */
internal fun resolveCategoryThemeColor(
    colorMap: Map<String, Int>,
    palette: List<Int>,
    categoryName: String,
    position: Int,
    fallbackColor: Int
): Int = colorMap[categoryName]
    ?: if (palette.isNotEmpty()) palette[position % palette.size] else fallbackColor

internal fun applyCategoryFilter(
    state: StatsUiState,
    selectedCategories: Set<String>
): StatsUiState {
    if (selectedCategories.isEmpty()) return state
    val filteredBills = state.bills.filter { bill ->
        matchesCategorySelection(bill, selectedCategories)
    }
    var totalExpense = 0.0
    var totalIncome = 0.0
    var totalTransfer = 0.0
    var totalRepayment = 0.0
    var totalRefund = 0.0
    val categoryExpenseMap = linkedMapOf<String, Double>()
    val categoryIncomeMap = linkedMapOf<String, Double>()
    val memberTotals = linkedMapOf<String, DoubleArray>()

    filteredBills.forEach { bill ->
        if (bill.excludeFromStats) return@forEach
        val amount = StatsAmountResolver.resolve(bill, state.selectedCurrency)
        val contribution = BillStatsContribution.from(bill, amount)
        bill.memberId?.let { memberId ->
            val totals = memberTotals.getOrPut(memberId) { doubleArrayOf(0.0, 0.0) }
            totals[0] += contribution.expense
            totals[1] += contribution.income
        }
        val isRefund = bill.subType == Bill.SUBTYPE_REFUND
        val isRepayment = bill.type == Bill.TYPE_TRANSFER && bill.subType == Bill.SUBTYPE_REPAYMENT
        when {
            isRefund -> {
                totalRefund += contribution.refund
                totalExpense += contribution.expense
                if (contribution.expense != 0.0) {
                    val top = extractTopLevelCategory(bill.categoryName)
                    categoryExpenseMap[top] = (categoryExpenseMap[top] ?: 0.0) + contribution.expense
                }
            }
            isRepayment -> totalRepayment += amount
            bill.type == Bill.TYPE_TRANSFER -> totalTransfer += amount
            bill.type == Bill.TYPE_EXPENSE -> {
                totalExpense += contribution.expense
                val top = extractTopLevelCategory(bill.categoryName)
                categoryExpenseMap[top] = (categoryExpenseMap[top] ?: 0.0) + contribution.expense
            }
            bill.type == Bill.TYPE_INCOME -> {
                totalIncome += contribution.income
                val top = extractTopLevelCategory(bill.categoryName)
                categoryIncomeMap[top] = (categoryIncomeMap[top] ?: 0.0) + contribution.income
            }
        }
    }

    val expenseTotal = categoryExpenseMap.values.sum()
    val incomeTotal = categoryIncomeMap.values.sum()
    val prevExpenseDiffByCat = state.categoryStatsExpense.associate { it.categoryName to it.amountDiffFromLastPeriod }
    val prevIncomeDiffByCat = state.categoryStatsIncome.associate { it.categoryName to it.amountDiffFromLastPeriod }

    val categoryStatsExpense = categoryExpenseMap.map { (name, amount) ->
        CategoryStat(
            categoryName = name,
            amount = amount,
            percentage = if (expenseTotal > 0) ((amount / expenseTotal) * 100f).toFloat() else 0f,
            amountDiffFromLastPeriod = if (name in selectedCategories) (prevExpenseDiffByCat[name] ?: 0.0) else 0.0
        )
    }.filter { it.amount > 0 }.sortedByDescending { it.amount }

    val categoryStatsIncome = categoryIncomeMap.map { (name, amount) ->
        CategoryStat(
            categoryName = name,
            amount = amount,
            percentage = if (incomeTotal > 0) ((amount / incomeTotal) * 100f).toFloat() else 0f,
            amountDiffFromLastPeriod = if (name in selectedCategories) (prevIncomeDiffByCat[name] ?: 0.0) else 0.0
        )
    }.sortedByDescending { it.amount }

    val avgRatio = if (state.totalExpense > 0.0) totalExpense / state.totalExpense else 0.0
    return state.copy(
        totalExpense = totalExpense,
        totalIncome = totalIncome,
        totalTransfer = totalTransfer,
        totalRepayment = totalRepayment,
        totalRefund = totalRefund,
        balance = totalIncome - totalExpense,
        dailyAvg = if (state.totalExpense > 0.0) state.dailyAvg * avgRatio else 0.0,
        memberStats = memberTotals.map { MemberStat(it.key, it.value[0], it.value[1]) },
        categoryStatsExpense = categoryStatsExpense,
        categoryStatsIncome = categoryStatsIncome,
        bills = filteredBills
    )
}

/** 使用 Fragment 当前筛选集的过滤重载，调用点与拆分前保持一致。 */
internal fun StatsFragment.applyCategoryFilter(state: StatsUiState): StatsUiState =
    applyCategoryFilter(state, selectedCategories)
