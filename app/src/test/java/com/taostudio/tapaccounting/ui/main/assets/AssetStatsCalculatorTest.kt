package com.taostudio.tapaccounting.ui.main.assets

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class AssetStatsCalculatorTest {

    private fun bill(
        type: Int,
        amount: Double,
        subType: Int = Bill.SUBTYPE_NORMAL,
        accountId: Long? = 1L,
        toAccountId: Long? = null,
        currency: String = "CNY",
        categoryName: String = "",
        time: Long = 0L,
        originalAmount: Double = amount,
        exchangeRate: Double = 1.0,
        fee: Double = 0.0,
        excludeFromStats: Boolean = false
    ): Bill = Bill(
        type = type,
        subType = subType,
        amount = amount,
        originalAmount = originalAmount,
        currency = currency,
        exchangeRate = exchangeRate,
        accountId = accountId,
        toAccountId = toAccountId,
        categoryName = categoryName,
        time = time,
        fee = fee,
        excludeFromStats = excludeFromStats
    )

    private fun formatter(pattern: String): SimpleDateFormat =
        SimpleDateFormat(pattern, Locale.US)

    private fun utcTime(year: Int, month: Int, day: Int, hour: Int = 12): Long {
        val cal = Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day, hour, 0, 0)
        }
        return cal.timeInMillis
    }

    @Test
    fun shortenAmount_formatsLargeValuesAndTrimsZeros() {
        assertEquals("", AssetStatsCalculator.shortenAmount(0.0))
        assertEquals("1K", AssetStatsCalculator.shortenAmount(1_000.0))
        assertEquals("1.23K", AssetStatsCalculator.shortenAmount(1_234.0))
        assertEquals("1.0M", AssetStatsCalculator.shortenAmount(1_000_000.0))
        assertEquals("12.5", AssetStatsCalculator.shortenAmount(12.5))
    }

    @Test
    fun categoryHelpers_splitTopAndSecondLevel() {
        assertEquals("餐饮", AssetStatsCalculator.topLevelCategory("餐饮 > 午餐"))
        assertEquals("午餐", AssetStatsCalculator.secondLevelCategory("餐饮 > 午餐"))
        assertEquals("A", AssetStatsCalculator.topLevelCategory("A - B"))
        assertEquals("B", AssetStatsCalculator.secondLevelCategory("A - B"))
        assertEquals("A", AssetStatsCalculator.topLevelCategory("A/::/B"))
        assertEquals("B", AssetStatsCalculator.secondLevelCategory("A/::/B"))
        assertEquals("餐饮", AssetStatsCalculator.topLevelCategory("退款：餐饮 > 午餐"))
        assertEquals("午餐", AssetStatsCalculator.secondLevelCategory("退款：餐饮 > 午餐"))
        assertEquals("未分类", AssetStatsCalculator.topLevelCategory(""))
        assertEquals("未分类", AssetStatsCalculator.secondLevelCategory(""))
        assertEquals("单级", AssetStatsCalculator.topLevelCategory("单级"))
        assertEquals("单级", AssetStatsCalculator.secondLevelCategory("单级"))
    }

    @Test
    fun isQuickLabel_onlyMatchesKnownChips() {
        assertTrue(AssetStatsCalculator.isQuickLabel("今天"))
        assertTrue(AssetStatsCalculator.isQuickLabel("全部"))
        assertTrue(AssetStatsCalculator.isQuickLabel("去年"))
        assertFalse(AssetStatsCalculator.isQuickLabel("自定义"))
        assertFalse(AssetStatsCalculator.isQuickLabel(null))
    }

    @Test
    fun sideScore_penalisesPointsCloserThanMinGap() {
        assertEquals(0f, AssetStatsCalculator.sideScore(emptyList(), 0.2f), 0.0001f)
        assertEquals(0f, AssetStatsCalculator.sideScore(listOf(0.5f), 0.2f), 0.0001f)
        assertEquals(0.1f, AssetStatsCalculator.sideScore(listOf(0.0f, 0.1f), 0.2f), 0.0001f)
        assertEquals(0f, AssetStatsCalculator.sideScore(listOf(0.0f, 0.5f), 0.2f), 0.0001f)
    }

    @Test
    fun overlapScore_isZeroForSingleSweep() {
        assertEquals(
            0f,
            AssetStatsCalculator.computeOverlapScore(listOf(90f), rotationAngle = 0f, minGap = 0.15f),
            0.0001f
        )
    }

    @Test
    fun findBestInitialRotation_handlesSmallAndEmptyInputs() {
        assertEquals(270f, AssetStatsCalculator.findBestInitialRotation(emptyList()), 0.0001f)
        assertEquals(270f, AssetStatsCalculator.findBestInitialRotation(listOf(10f, 20f)), 0.0001f)
        assertEquals(270f, AssetStatsCalculator.findBestInitialRotation(listOf(0f, 0f, 0f)), 0.0001f)

        val rotation = AssetStatsCalculator.findBestInitialRotation(listOf(3f, 1f, 1f, 1f))
        assertTrue(rotation in 0f..354f)
        assertEquals(0f, rotation % 6f, 0.0001f)
    }

    @Test
    fun calculateRowChunkEnds_endsOnBillBoundaries() {
        val bills = (1..5).map { bill(type = Bill.TYPE_EXPENSE, amount = 1.0, time = it.toLong()) }
        val rows = listOf<Any>(SectionHeaderRow("header", 0.0, 0.0)) + bills.map { BillRow(it) }

        assertEquals(emptyList<Int>(), AssetStatsCalculator.calculateRowChunkEnds(emptyList(), 2, 2))
        assertEquals(listOf(3, 5, 6), AssetStatsCalculator.calculateRowChunkEnds(rows, 2, 2))
        assertEquals(listOf(6), AssetStatsCalculator.calculateRowChunkEnds(rows, 10, 4))
        assertEquals(listOf(2, 3, 4, 5, 6), AssetStatsCalculator.calculateRowChunkEnds(rows, 1, 0))
    }

    @Test
    fun calcSectionIncomeExpense_skipsExcludedAndCountsRefundAsIncome() {
        val bills = listOf(
            bill(type = Bill.TYPE_INCOME, amount = 100.0),
            bill(type = Bill.TYPE_EXPENSE, amount = 40.0),
            bill(type = Bill.TYPE_EXPENSE, subType = Bill.SUBTYPE_REFUND, amount = 10.0),
            bill(type = Bill.TYPE_INCOME, amount = 999.0, excludeFromStats = true),
            bill(type = Bill.TYPE_EXPENSE, amount = 60.0, originalAmount = 100.0),
            bill(type = Bill.TYPE_TRANSFER, amount = 500.0, toAccountId = 2L)
        )

        val (income, expense) = AssetStatsCalculator.calcSectionIncomeExpense(bills, 1L, null)

        assertEquals(110.0, income, 0.0001)
        assertEquals(140.0, expense, 0.0001)
    }

    @Test
    fun amountInAssetCurrency_handlesExpenseIncomeAndTransfers() {
        val expense = bill(type = Bill.TYPE_EXPENSE, amount = 60.0, originalAmount = 100.0)
        assertEquals(
            100.0,
            AssetStatsCalculator.amountInAssetCurrency(expense, 1L, isInflow = false, assetCurrency = null),
            0.0001
        )

        val income = bill(type = Bill.TYPE_INCOME, amount = 50.0)
        assertEquals(
            50.0,
            AssetStatsCalculator.amountInAssetCurrency(income, 1L, isInflow = true, assetCurrency = null),
            0.0001
        )

        val inboundTransfer = bill(
            type = Bill.TYPE_TRANSFER,
            amount = 30.0,
            accountId = 1L,
            toAccountId = 2L
        )
        assertEquals(
            30.0,
            AssetStatsCalculator.amountInAssetCurrency(inboundTransfer, 2L, isInflow = true, assetCurrency = null),
            0.0001
        )

        val outboundTransfer = bill(
            type = Bill.TYPE_TRANSFER,
            amount = 30.0,
            accountId = 1L,
            toAccountId = 2L,
            fee = 2.0
        )
        assertEquals(
            32.0,
            AssetStatsCalculator.amountInAssetCurrency(outboundTransfer, 1L, isInflow = false, assetCurrency = null),
            0.0001
        )

        val foreignIncome = bill(type = Bill.TYPE_INCOME, amount = 50.0, accountId = 9L)
        assertEquals(
            50.0,
            AssetStatsCalculator.amountInAssetCurrency(foreignIncome, 1L, isInflow = true, assetCurrency = null),
            0.0001
        )
    }

    @Test
    fun amountForAssetRow_resolvesInflowFromTransferDirection() {
        val transferToOwner = bill(
            type = Bill.TYPE_TRANSFER,
            amount = 30.0,
            accountId = 1L,
            toAccountId = 2L
        )
        assertEquals(
            30.0,
            AssetStatsCalculator.amountForAssetRow(transferToOwner, 2L, null),
            0.0001
        )

        val transferFromOwner = bill(
            type = Bill.TYPE_TRANSFER,
            amount = 30.0,
            accountId = 1L,
            toAccountId = 2L,
            fee = 2.0
        )
        assertEquals(
            32.0,
            AssetStatsCalculator.amountForAssetRow(transferFromOwner, 1L, null),
            0.0001
        )

        val refund = bill(type = Bill.TYPE_EXPENSE, subType = Bill.SUBTYPE_REFUND, amount = 8.0)
        assertEquals(8.0, AssetStatsCalculator.amountForAssetRow(refund, 1L, null), 0.0001)
    }

    @Test
    fun buildBillRows_groupsByMonthInYearMode() {
        val jan = utcTime(2024, 1, 5)
        val bills = listOf(
            bill(type = Bill.TYPE_EXPENSE, amount = 100.0, time = jan),
            bill(type = Bill.TYPE_INCOME, amount = 50.0, time = jan + 60_000L)
        )

        val rows = AssetStatsCalculator.buildBillRows(
            bills = bills,
            periodMode = PeriodMode.YEAR,
            assetId = 1L,
            assetCurrency = null,
            monthKeyFormat = formatter("yyyy-MM"),
            monthTitleFormat = formatter("MM月"),
            dayTitleFormat = formatter("MM.dd"),
            weekdayFormat = formatter("E")
        )

        assertEquals(3, rows.size)
        val header = rows[0] as SectionHeaderRow
        assertEquals("01月", header.title)
        assertEquals(50.0, header.income, 0.0001)
        assertEquals(100.0, header.expense, 0.0001)
        assertTrue(rows[1] is BillRow)
        assertTrue(rows[2] is BillRow)
    }

    @Test
    fun buildBillRows_groupsByDayInMonthMode() {
        val day = utcTime(2024, 3, 7)
        val bills = listOf(
            bill(type = Bill.TYPE_EXPENSE, amount = 20.0, time = day),
            bill(type = Bill.TYPE_EXPENSE, amount = 30.0, time = day + 60_000L)
        )

        val rows = AssetStatsCalculator.buildBillRows(
            bills = bills,
            periodMode = PeriodMode.MONTH,
            assetId = 1L,
            assetCurrency = null,
            monthKeyFormat = formatter("yyyy-MM"),
            monthTitleFormat = formatter("MM月"),
            dayTitleFormat = formatter("MM.dd"),
            weekdayFormat = formatter("E")
        )

        assertEquals(3, rows.size)
        val header = rows[0] as SectionHeaderRow
        assertTrue(header.title.startsWith("03.07 "))
        assertEquals(50.0, header.expense, 0.0001)
    }

    @Test
    fun buildAssetDetailFormula_usesRefundFormulaForRefundedExpense() {
        val refundedExpense = bill(type = Bill.TYPE_EXPENSE, amount = 60.0, originalAmount = 100.0)

        val formula = AssetStatsCalculator.buildAssetDetailFormula(refundedExpense, 1L) { _, refunded ->
            "refund:$refunded"
        }

        assertEquals("refund:40.0", formula)
    }

    @Test
    fun buildAssetDetailFormula_fallsBackToCrossCurrencyFormula() {
        val plainExpense = bill(type = Bill.TYPE_EXPENSE, amount = 60.0)
        assertNull(
            AssetStatsCalculator.buildAssetDetailFormula(plainExpense, 1L) { _, refunded ->
                "refund:$refunded"
            }
        )

        val foreignExpense = bill(
            type = Bill.TYPE_EXPENSE,
            amount = 60.0,
            currency = "USD",
            exchangeRate = 2.0
        )
        val formula = AssetStatsCalculator.buildAssetDetailFormula(foreignExpense, 1L) { _, refunded ->
            "refund:$refunded"
        }
        assertNotNull(formula)
        assertTrue(formula!!.startsWith("≈"))
    }

    @Test
    fun buildCategoryBreakdown_groupsCategoriesAndBuildsPieModel() {
        val bills = listOf(
            bill(type = Bill.TYPE_EXPENSE, amount = 70.0, categoryName = "餐饮 > 午餐"),
            bill(type = Bill.TYPE_EXPENSE, amount = 30.0, categoryName = "餐饮 > 晚餐"),
            bill(type = Bill.TYPE_EXPENSE, amount = 50.0, categoryName = "交通 > 打车")
        )

        val model = AssetStatsCalculator.buildCategoryBreakdown(
            bills = bills,
            mode = ChartMode.EXPENSE,
            assetId = 1L,
            assetCurrency = null,
            palette = listOf(1, 2, 3)
        )

        assertEquals(listOf("餐饮", "交通"), model.categoryStats.map { it.categoryName })
        assertEquals(100.0, model.categoryStats[0].amount, 0.0001)
        assertEquals(2, model.colorByCategory.size)
        assertNotNull(model.pieModel)
    }
}
