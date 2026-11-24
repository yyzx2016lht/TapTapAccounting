package com.taostudio.tapaccounting.ui.main.assets

import com.github.mikephil.charting.data.PieEntry
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillAssetImpactService
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.BillStatsContribution
import com.taostudio.tapaccounting.ui.main.stats.CategoryStat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

internal const val ASSET_STATS_INITIAL_BILL_LIST_SIZE = 50
internal const val ASSET_STATS_BILL_LIST_STEP_SIZE = 200
internal const val ASSET_STATS_PIE_LOADING_MIN_MS = 140L
internal const val ASSET_STATS_PIE_ANIM_DURATION_MS = 560

internal enum class PeriodMode { YEAR, MONTH }
internal enum class ChartMode { EXPENSE, INCOME }
internal enum class DateChipType { YEAR, MONTH }
internal enum class FilterBillType { EXPENSE, INCOME, TRANSFER, REPAYMENT, REFUND, ANY }

internal data class DateChipItem(
    val type: DateChipType,
    val year: Int,
    val month: Int? = null
)

internal data class SectionHeaderRow(
    val title: String,
    val income: Double,
    val expense: Double
)

internal data class BillRow(val bill: Bill)

internal data class PieRenderModel(
    val entries: List<PieEntry>,
    val sliceColors: List<Int>,
    val labelSize: Float,
    val labelByCategory: Map<String, String>,
    val rotation: Float,
    val useOutsideLabel: Boolean
)

internal data class CategoryBreakdownModel(
    val categoryStats: List<CategoryStat>,
    val colorByCategory: Map<String, Int>,
    val pieModel: PieRenderModel?
)

internal data class BillRenderPlan(
    val initialBillCount: Int,
    val stepBillCount: Int,
    val chunkDelayMs: Long,
    val firstRenderDelayMs: Long
)

internal data class AssetStatsCache(
    val asset: Asset,
    val bills: List<Bill>,
    val updatedAtMs: Long
)

/**
 * Pure calculation/formatting helpers for the asset statistics screen.
 *
 * Everything here is side-effect free and must never hold an Activity/View reference, so it can
 * be exercised from plain JVM unit tests.
 */
internal object AssetStatsCalculator {

    private val categorySeparator = Regex("\\s*>\\s*|/::/| - |::|·")

    fun shortenAmount(amount: Double): String {
        val raw = when {
            amount >= 1_000_000 -> String.format(Locale.getDefault(), "%.1fM", amount / 1_000_000)
            amount >= 1_000 -> String.format(Locale.getDefault(), "%.2fK", amount / 1_000)
            amount == 0.0 -> ""
            else -> String.format(Locale.getDefault(), "%.2f", amount)
        }
        return raw
            .replace(Regex("(?<=\\d)0+K$"), "K")
            .replace(Regex("\\.0+K$"), "K")
            .replace(Regex("(?<=\\d)0+$"), "")
            .replace(Regex("\\.$"), "")
    }

    fun topLevelCategory(name: String): String {
        val normalized = BillDisplayFormatter.stripRefundPrefix(name).trim()
        val level = normalized.split(categorySeparator).firstOrNull().orEmpty()
        return if (level.isBlank()) "未分类" else level
    }

    fun secondLevelCategory(name: String): String {
        val normalized = BillDisplayFormatter.stripRefundPrefix(name).trim()
        val parts = normalized.split(categorySeparator)
        val secondLevel = parts.getOrNull(1)?.trim().orEmpty()
        return if (secondLevel.isBlank()) topLevelCategory(name) else secondLevel
    }

    fun isQuickLabel(label: String?): Boolean {
        return label == "今天" ||
            label == "昨天" ||
            label == "前天" ||
            label == "本周" ||
            label == "上周" ||
            label == "本月" ||
            label == "上月" ||
            label == "今年" ||
            label == "去年" ||
            label == "全部"
    }

    fun formatCompactDate(timeMs: Long, now: Calendar = Calendar.getInstance()): String {
        val target = Calendar.getInstance().apply { timeInMillis = timeMs }
        val isCurrentYear = target.get(Calendar.YEAR) == now.get(Calendar.YEAR)
        return if (isCurrentYear) {
            String.format(
                Locale.getDefault(),
                "%02d-%02d",
                target.get(Calendar.MONTH) + 1,
                target.get(Calendar.DAY_OF_MONTH)
            )
        } else {
            String.format(
                Locale.getDefault(),
                "%04d-%02d-%02d",
                target.get(Calendar.YEAR),
                target.get(Calendar.MONTH) + 1,
                target.get(Calendar.DAY_OF_MONTH)
            )
        }
    }

    fun formatDateRangeLabel(start: Long, end: Long, now: Calendar = Calendar.getInstance()): String {
        val safeStart = minOf(start, end)
        val safeEnd = maxOf(start, end)
        val startCal = Calendar.getInstance().apply { timeInMillis = safeStart }
        val endCal = Calendar.getInstance().apply { timeInMillis = safeEnd }
        val isSameDay =
            startCal.get(Calendar.YEAR) == endCal.get(Calendar.YEAR) &&
                startCal.get(Calendar.DAY_OF_YEAR) == endCal.get(Calendar.DAY_OF_YEAR)
        if (isSameDay) return formatCompactDate(safeStart, now)
        return "${formatCompactDate(safeStart, now)}~${formatCompactDate(safeEnd, now)}"
    }

    fun baseOriginalAmount(bill: Bill): Double {
        return if (bill.originalAmount > 0.0) {
            kotlin.math.max(bill.originalAmount, bill.amount)
        } else {
            bill.amount
        }
    }

    fun refundedAmountInBillCurrency(bill: Bill): Double {
        if (bill.type != Bill.TYPE_EXPENSE || bill.subType == Bill.SUBTYPE_REFUND) return 0.0
        return (baseOriginalAmount(bill) - bill.amount).coerceAtLeast(0.0)
    }

    fun detailOwnerAssetId(bill: Bill, assetId: Long): Long {
        return when {
            bill.subType == Bill.SUBTYPE_REFUND -> bill.accountId ?: assetId
            bill.type == Bill.TYPE_TRANSFER -> when {
                bill.accountId == assetId || bill.toAccountId == assetId -> assetId
                bill.accountId != null -> bill.accountId
                else -> bill.toAccountId ?: assetId
            }
            else -> bill.accountId ?: assetId
        }
    }

    fun amountInAssetCurrency(
        bill: Bill,
        ownerAssetId: Long,
        isInflow: Boolean,
        assetCurrency: String?
    ): Double {
        val targetCurrency = assetCurrency ?: bill.currency
        return when {
            bill.type == Bill.TYPE_EXPENSE && bill.accountId == ownerAssetId -> {
                val baseExpenseAmount = baseOriginalAmount(bill)
                BillAssetImpactService.convertAmountBetweenCurrencies(
                    baseExpenseAmount,
                    bill.currency,
                    targetCurrency
                )
            }
            bill.type == Bill.TYPE_TRANSFER && isInflow && bill.toAccountId == ownerAssetId -> {
                bill.amount * bill.exchangeRate
            }
            bill.type == Bill.TYPE_TRANSFER && !isInflow && bill.accountId == ownerAssetId -> {
                val sourceAmount = BillAssetImpactService.convertAmountBetweenCurrencies(
                    bill.amount,
                    bill.currency,
                    targetCurrency
                )
                val feeInSource = if (bill.fee > 0.0) {
                    BillAssetImpactService.convertAmountBetweenCurrencies(
                        bill.fee,
                        bill.currency,
                        targetCurrency
                    )
                } else {
                    0.0
                }
                sourceAmount + feeInSource
            }
            else -> BillAssetImpactService.convertAmountBetweenCurrencies(
                bill.amount,
                bill.currency,
                targetCurrency
            )
        }
    }

    fun amountForAssetRow(bill: Bill, ownerAssetId: Long, assetCurrency: String?): Double {
        val isInflow = when {
            bill.subType == Bill.SUBTYPE_REFUND -> true
            bill.type == Bill.TYPE_INCOME -> true
            bill.type == Bill.TYPE_TRANSFER -> bill.toAccountId == ownerAssetId && bill.accountId != ownerAssetId
            else -> false
        }
        return amountInAssetCurrency(bill, ownerAssetId, isInflow, assetCurrency)
    }

    fun amountForBar(
        bill: Bill,
        mode: ChartMode,
        assetId: Long,
        assetCurrency: String?
    ): Double {
        // 不计入统计只影响资产金额，不进入柱状图。
        if (!BillStatsContribution.countsInStats(bill)) return 0.0
        return when (mode) {
            ChartMode.EXPENSE -> {
                if (bill.type == Bill.TYPE_EXPENSE && bill.subType != Bill.SUBTYPE_REFUND) {
                    amountInAssetCurrency(bill, assetId, false, assetCurrency)
                } else {
                    0.0
                }
            }
            ChartMode.INCOME -> {
                if (bill.type == Bill.TYPE_INCOME && bill.subType != Bill.SUBTYPE_REFUND) {
                    amountInAssetCurrency(bill, assetId, true, assetCurrency)
                } else {
                    0.0
                }
            }
        }
    }

    fun amountForPieByMode(
        bill: Bill,
        mode: ChartMode,
        assetId: Long,
        assetCurrency: String?
    ): Double {
        // 不计入统计只影响资产金额，不进入饼图与分类占比。
        if (!BillStatsContribution.countsInStats(bill)) return 0.0
        return when (mode) {
            ChartMode.EXPENSE -> {
                if (bill.type == Bill.TYPE_EXPENSE && bill.subType != Bill.SUBTYPE_REFUND) {
                    amountInAssetCurrency(bill, assetId, false, assetCurrency)
                } else {
                    0.0
                }
            }
            ChartMode.INCOME -> {
                if (bill.type == Bill.TYPE_INCOME && bill.subType != Bill.SUBTYPE_REFUND) {
                    amountInAssetCurrency(bill, assetId, true, assetCurrency)
                } else {
                    0.0
                }
            }
        }
    }

    fun calcSectionIncomeExpense(
        bills: List<Bill>,
        assetId: Long,
        assetCurrency: String?
    ): Pair<Double, Double> {
        var income = 0.0
        var expense = 0.0
        bills.forEach { bill ->
            // 分组头小计同样排除不计入统计（行仍保留显示）。
            if (!BillStatsContribution.countsInStats(bill)) return@forEach
            when {
                bill.subType == Bill.SUBTYPE_REFUND ->
                    income += amountInAssetCurrency(bill, assetId, true, assetCurrency)
                bill.type == Bill.TYPE_INCOME ->
                    income += amountInAssetCurrency(bill, assetId, true, assetCurrency)
                bill.type == Bill.TYPE_EXPENSE ->
                    expense += amountInAssetCurrency(bill, assetId, false, assetCurrency)
            }
        }
        return income to expense
    }

    fun buildBillRows(
        bills: List<Bill>,
        periodMode: PeriodMode,
        assetId: Long,
        assetCurrency: String?,
        monthKeyFormat: SimpleDateFormat,
        monthTitleFormat: SimpleDateFormat,
        dayTitleFormat: SimpleDateFormat,
        weekdayFormat: SimpleDateFormat
    ): List<Any> {
        val rows = mutableListOf<Any>()
        if (periodMode == PeriodMode.YEAR) {
            val groups = linkedMapOf<String, MutableList<Bill>>()
            bills.forEach { bill ->
                val key = monthKeyFormat.format(Date(bill.time))
                groups.getOrPut(key) { mutableListOf() }.add(bill)
            }
            groups.forEach { (_, monthBills) ->
                val title = monthTitleFormat.format(Date(monthBills.first().time))
                val summary = calcSectionIncomeExpense(monthBills, assetId, assetCurrency)
                rows += SectionHeaderRow(title, summary.first, summary.second)
                monthBills.forEach { rows += BillRow(it) }
            }
        } else {
            val groups = linkedMapOf<Int, MutableList<Bill>>()
            val cal = Calendar.getInstance()
            bills.forEach { bill ->
                cal.timeInMillis = bill.time
                val day = cal.get(Calendar.DAY_OF_MONTH)
                groups.getOrPut(day) { mutableListOf() }.add(bill)
            }
            groups.forEach { (_, dayBills) ->
                val firstDate = Date(dayBills.first().time)
                val title = "${dayTitleFormat.format(firstDate)} ${weekdayFormat.format(firstDate)}"
                val summary = calcSectionIncomeExpense(dayBills, assetId, assetCurrency)
                rows += SectionHeaderRow(title, summary.first, summary.second)
                dayBills.forEach { rows += BillRow(it) }
            }
        }
        return rows
    }

    fun calculateRowChunkEnds(
        rows: List<Any>,
        initialBillCount: Int,
        stepBillCount: Int
    ): List<Int> {
        if (rows.isEmpty()) return emptyList()
        val result = mutableListOf<Int>()
        var nextTarget = initialBillCount.coerceAtLeast(1)
        var billCount = 0
        rows.forEachIndexed { index, row ->
            if (row is BillRow) billCount++
            if (billCount >= nextTarget) {
                result += (index + 1)
                nextTarget += stepBillCount.coerceAtLeast(1)
            }
        }
        if (result.isEmpty() || result.last() != rows.size) {
            result += rows.size
        }
        return result
    }

    fun buildCategoryBreakdown(
        bills: List<Bill>,
        mode: ChartMode,
        assetId: Long,
        assetCurrency: String?,
        palette: List<Int>
    ): CategoryBreakdownModel {
        val categoryMap = linkedMapOf<String, Double>()
        var total = 0.0
        bills.forEach { bill ->
            val amount = amountForPieByMode(bill, mode, assetId, assetCurrency)
            if (amount <= 0.0) return@forEach
            val category = topLevelCategory(bill.categoryName)
            categoryMap[category] = (categoryMap[category] ?: 0.0) + amount
            total += amount
        }
        if (total <= 0.0) return CategoryBreakdownModel(emptyList(), emptyMap(), null)

        val sortedStats = categoryMap.toList().sortedByDescending { it.second }
        val colorByName = sortedStats.mapIndexed { index, pair ->
            pair.first to palette[index % palette.size]
        }.toMap()
        val categoryStats = sortedStats.map { (name, amount) ->
            CategoryStat(
                categoryName = name,
                amount = amount,
                percentage = (amount / total * 100.0).toFloat(),
                amountDiffFromLastPeriod = 0.0
            )
        }

        return CategoryBreakdownModel(
            categoryStats = categoryStats,
            colorByCategory = colorByName,
            pieModel = buildPieRenderModel(sortedStats, total, colorByName, palette.first())
        )
    }

    fun buildPieRenderModel(
        sortedStats: List<Pair<String, Double>>,
        total: Double,
        colorByName: Map<String, Int>,
        fallbackColor: Int
    ): PieRenderModel? {
        val minPercent = 2.0
        val filteredStats = sortedStats
            .filter { (_, amount) -> (amount / total * 100.0) >= minPercent }
            .sortedBy { it.second }
        if (filteredStats.isEmpty()) return null

        val entries = filteredStats.map { PieEntry(it.second.toFloat(), it.first) }
        val sliceColors = filteredStats.map { (name, _) -> colorByName[name] ?: fallbackColor }
        val labelByCategory = filteredStats.associate { (name, amount) ->
            val pct = (amount / total * 100.0)
            name to "${name} ${String.format(Locale.getDefault(), "%.1f%%", pct)}"
        }
        val useOutsideLabel = true
        val labelSize = when {
            filteredStats.size >= 12 -> 7.5f
            filteredStats.size >= 9 -> 8.0f
            else -> 9.0f
        }
        val rotation = findBestInitialRotation(entries.map { it.value })

        return PieRenderModel(
            entries = entries,
            sliceColors = sliceColors,
            labelSize = labelSize,
            labelByCategory = labelByCategory,
            rotation = rotation,
            useOutsideLabel = useOutsideLabel
        )
    }

    fun findBestInitialRotation(values: List<Float>): Float {
        if (values.size <= 2) return 270f
        val total = values.sum().takeIf { it > 0f } ?: return 270f
        val sweeps = values.map { it / total * 360f }

        var bestAngle = 270f
        var bestScore = Float.MAX_VALUE
        for (candidate in 0 until 360 step 6) {
            val score = computeOverlapScore(sweeps, candidate.toFloat(), minGap = 0.15f)
            if (score < bestScore) {
                bestScore = score
                bestAngle = candidate.toFloat()
            }
        }
        return bestAngle
    }

    fun computeOverlapScore(sweeps: List<Float>, rotationAngle: Float, minGap: Float): Float {
        var start = rotationAngle
        val leftY = mutableListOf<Float>()
        val rightY = mutableListOf<Float>()

        sweeps.forEach { sweep ->
            val center = start + sweep / 2f
            val rad = Math.toRadians(center.toDouble())
            val y = sin(rad).toFloat()
            val x = cos(rad).toFloat()
            if (x >= 0f) rightY.add(y) else leftY.add(y)
            start += sweep
        }

        return sideScore(leftY, minGap) + sideScore(rightY, minGap)
    }

    fun sideScore(points: List<Float>, minGap: Float): Float {
        if (points.size <= 1) return 0f
        val sorted = points.sorted()
        var score = 0f
        for (i in 1 until sorted.size) {
            val gap = sorted[i] - sorted[i - 1]
            if (gap < minGap) score += (minGap - gap)
        }
        return score
    }

    fun buildAssetDetailFormula(
        bill: Bill,
        ownerAssetId: Long,
        refundDeductFormula: (Bill, Double) -> String
    ): String? {
        return when {
            bill.type == Bill.TYPE_EXPENSE && bill.accountId == ownerAssetId -> {
                val refundedAmount = refundedAmountInBillCurrency(bill)
                if (refundedAmount > 0.0) {
                    refundDeductFormula(bill, refundedAmount)
                } else {
                    BillDisplayFormatter.buildCrossCurrencyDetailFormula(bill, "CNY")
                }
            }
            else -> BillDisplayFormatter.buildCrossCurrencyDetailFormula(bill, "CNY")
        }
    }
}
