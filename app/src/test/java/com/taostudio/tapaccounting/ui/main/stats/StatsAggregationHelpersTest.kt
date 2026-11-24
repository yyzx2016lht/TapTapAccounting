package com.taostudio.tapaccounting.ui.main.stats

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

class StatsAggregationHelpersTest {

    // ---- yearMonthsBetween ----

    @Test
    fun `yearMonthsBetween expands a single month`() {
        assertEquals(listOf("2025-03"), yearMonthsBetween("2025-03" to "2025-03"))
    }

    @Test
    fun `yearMonthsBetween crosses the year boundary`() {
        assertEquals(
            listOf("2024-11", "2024-12", "2025-01", "2025-02"),
            yearMonthsBetween("2024-11" to "2025-02")
        )
    }

    @Test
    fun `yearMonthsBetween rejects malformed and reversed ranges`() {
        assertTrue(yearMonthsBetween("2025/03" to "2025-04").isEmpty())
        assertTrue(yearMonthsBetween("2025-13" to "2025-12").isEmpty())
        assertTrue(yearMonthsBetween("2025-05" to "2025-04").isEmpty())
        assertTrue(yearMonthsBetween("2026-01" to "2025-12").isEmpty())
        assertTrue(yearMonthsBetween("abcd-01" to "2025-12").isEmpty())
    }

    // ---- Calendar.yearMonth ----

    @Test
    fun `yearMonth formats with zero padding`() {
        val january = Calendar.getInstance().apply {
            set(2025, Calendar.JANUARY, 15, 12, 0, 0)
            set(Calendar.MILLISECOND, 0)
        }
        val december = Calendar.getInstance().apply {
            set(2025, Calendar.DECEMBER, 31, 23, 59, 59)
            set(Calendar.MILLISECOND, 999)
        }
        assertEquals("2025-01", january.yearMonth())
        assertEquals("2025-12", december.yearMonth())
    }

    // ---- budgetStatsYearMonthRange ----

    @Test
    fun `budget range follows month and year mode`() {
        assertEquals(
            "2025-03" to "2025-03",
            budgetStatsYearMonthRange(StatsUiState(year = 2025, month = 2, isMonthMode = true))
        )
        assertEquals(
            "2025-01" to "2025-12",
            budgetStatsYearMonthRange(StatsUiState(year = 2025, month = 2, isMonthMode = false))
        )
    }

    @Test
    fun `budget range is null for partial custom filters`() {
        assertEquals(null, budgetStatsYearMonthRange(StatsUiState(forcedStartTime = 1L)))
        assertEquals(null, budgetStatsYearMonthRange(StatsUiState(forcedEndTime = 1L)))
    }

    // ---- render keys ----

    @Test
    fun `screen render key is deterministic`() {
        val state = sampleState()
        assertEquals(
            buildScreenRenderKey(state, setOf("餐饮")),
            buildScreenRenderKey(state, setOf("餐饮"))
        )
    }

    @Test
    fun `screen render key reacts to totals, filters and bill count`() {
        val base = sampleState()
        val baseKey = buildScreenRenderKey(base, emptySet())
        assertNotEquals(baseKey, buildScreenRenderKey(base.copy(totalExpense = 99.0), emptySet()))
        assertNotEquals(baseKey, buildScreenRenderKey(base.copy(dateLabel = "2024-12"), emptySet()))
        assertNotEquals(baseKey, buildScreenRenderKey(base, setOf("餐饮")))
        assertNotEquals(
            baseKey,
            buildScreenRenderKey(base.copy(bills = listOf(expense(1.0, "餐饮"))), emptySet())
        )
    }

    @Test
    fun `category fingerprint is deterministic and sensitive to every field`() {
        val items = listOf(
            CategoryStat("餐饮", 30.0, 60f, 1.5),
            CategoryStat("交通", 20.0, 40f, -2.5)
        )
        assertEquals(categoryStatsFingerprint(items), categoryStatsFingerprint(items))
        assertNotEquals(categoryStatsFingerprint(items), categoryStatsFingerprint(items.take(1)))
        assertNotEquals(
            categoryStatsFingerprint(items),
            categoryStatsFingerprint(listOf(items[0].copy(percentage = 61f)) + items.drop(1))
        )
        assertNotEquals(
            categoryStatsFingerprint(items),
            categoryStatsFingerprint(listOf(items[0].copy(amountDiffFromLastPeriod = 1.6)) + items.drop(1))
        )
    }

    @Test
    fun `category list and chart render keys are stable across identical input`() {
        val list = listOf(CategoryStat("餐饮", 30.0, 60f, 1.5))
        assertEquals(buildCategoryListRenderKey(list, true, "¥"), buildCategoryListRenderKey(list, true, "¥"))
        assertNotEquals(buildCategoryListRenderKey(list, true, "¥"), buildCategoryListRenderKey(list, false, "¥"))

        val state = sampleState()
        assertEquals(
            buildChartRenderKey(state, list, 30.0, true),
            buildChartRenderKey(state, list, 30.0, true)
        )
        assertNotEquals(
            buildChartRenderKey(state, list, 30.0, true),
            buildChartRenderKey(state, list, 30.0, false)
        )
    }

    // ---- category name extraction ----

    @Test
    fun `extractTopLevelCategory keeps the first segment`() {
        assertEquals("餐饮", extractTopLevelCategory("餐饮 > 午餐"))
        assertEquals("餐饮", extractTopLevelCategory("餐饮/::/午餐"))
        assertEquals("餐饮", extractTopLevelCategory("餐饮·午餐"))
        assertEquals("餐饮", extractTopLevelCategory("餐饮"))
        assertEquals("餐饮", extractTopLevelCategory("退款：餐饮 > 午餐"))
        assertEquals("餐饮", extractTopLevelCategory("退款·餐饮 > 午餐"))
        assertEquals("未分类", extractTopLevelCategory("   "))
    }

    @Test
    fun `extractSecondLevelCategory prefers the second segment`() {
        assertEquals("午餐", extractSecondLevelCategory("餐饮 > 午餐"))
        assertEquals("午餐", extractSecondLevelCategory("餐饮/::/午餐"))
        assertEquals("餐饮", extractSecondLevelCategory("餐饮"))
        assertEquals("餐饮", extractSecondLevelCategory("餐饮 >   "))
        assertEquals("未分类", extractSecondLevelCategory("   "))
    }

    // ---- category matching ----

    @Test
    fun `matchesSelectedCategories passes everything when selection is empty`() {
        assertTrue(matchesSelectedCategories(expense(10.0, "餐饮 > 午餐"), emptySet()))
        assertTrue(matchesSelectedCategories(expense(10.0, ""), emptySet()))
    }

    @Test
    fun `matchesSelectedCategories matches top and nested segments`() {
        val bill = expense(10.0, "餐饮 > 午餐")
        assertTrue(matchesSelectedCategories(bill, setOf("餐饮")))
        assertTrue(matchesSelectedCategories(bill, setOf("午餐")))
        assertFalse(matchesSelectedCategories(bill, setOf("交通")))
    }

    @Test
    fun `matchesSelectedCategories strips refund prefix and rejects blank categories`() {
        assertTrue(matchesSelectedCategories(expense(10.0, "退款：餐饮 > 午餐"), setOf("餐饮")))
        assertFalse(matchesSelectedCategories(expense(10.0, "   "), setOf("餐饮")))
    }

    // ---- applyCategoryFilter ----

    @Test
    fun `applyCategoryFilter returns the same state when nothing is selected`() {
        val state = sampleState()
        assertSame(state, applyCategoryFilter(state, emptySet()))
    }

    @Test
    fun `applyCategoryFilter recomputes totals and category stats for the selection`() {
        val state = sampleState().copy(
            bills = listOf(
                expense(30.0, "餐饮 > 午餐"),
                expense(20.0, "交通 > 地铁"),
                income(100.0, "工资")
            ),
            categoryStatsExpense = listOf(
                CategoryStat("餐饮", 30.0, 60f, 5.0),
                CategoryStat("交通", 20.0, 40f, -5.0)
            ),
            categoryStatsIncome = listOf(CategoryStat("工资", 100.0, 100f, 0.0))
        )

        val filtered = applyCategoryFilter(state, setOf("餐饮"))

        assertEquals(30.0, filtered.totalExpense, 0.001)
        assertEquals(0.0, filtered.totalIncome, 0.001)
        assertEquals(-30.0, filtered.balance, 0.001)
        assertEquals(1, filtered.bills.size)
        assertEquals(listOf("餐饮"), filtered.categoryStatsExpense.map { it.categoryName })
        assertEquals(30.0, filtered.categoryStatsExpense.single().amount, 0.001)
        assertEquals(5.0, filtered.categoryStatsExpense.single().amountDiffFromLastPeriod, 0.001)
        assertTrue(filtered.categoryStatsIncome.isEmpty())
    }

    @Test
    fun `applyCategoryFilter keeps member totals scoped to the filtered bills`() {
        val state = sampleState().copy(
            bills = listOf(
                expense(30.0, "餐饮 > 午餐").copy(memberId = "m1"),
                expense(20.0, "交通 > 地铁").copy(memberId = "m2")
            )
        )

        val filtered = applyCategoryFilter(state, setOf("餐饮"))

        assertEquals(1, filtered.memberStats.size)
        assertEquals("m1", filtered.memberStats.single().memberId)
        assertEquals(30.0, filtered.memberStats.single().expense, 0.001)
    }

    @Test
    fun `applyCategoryFilter drops bills excluded from stats`() {
        val state = sampleState().copy(
            bills = listOf(
                expense(30.0, "餐饮 > 午餐"),
                expense(40.0, "餐饮 > 晚餐", excludeFromStats = true)
            )
        )

        val filtered = applyCategoryFilter(state, setOf("餐饮"))

        assertEquals(30.0, filtered.totalExpense, 0.001)
        assertEquals(2, filtered.bills.size)
    }

    // ---- quick chips ----

    @Test
    fun `isQuickLabel recognises every preset chip and nothing else`() {
        listOf("今天", "昨天", "前天", "本周", "上周", "本月", "上月", "今年", "去年", "全部")
            .forEach { assertTrue(it, isQuickLabel(it)) }
        assertFalse(isQuickLabel(null))
        assertFalse(isQuickLabel("自定义"))
        assertFalse(isQuickLabel("2025-03"))
    }

    @Test
    fun `quick range for all time is unbounded`() {
        assertEquals(null to null, statsQuickRangeFor("全部"))
    }

    @Test
    fun `quick range for today is one full day`() {
        val (start, end) = statsQuickRangeFor("今天")
        requireNotNull(start)
        requireNotNull(end)
        val startCal = Calendar.getInstance().apply { timeInMillis = start }
        val endCal = Calendar.getInstance().apply { timeInMillis = end }
        assertEquals(0, startCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(0, startCal.get(Calendar.MINUTE))
        assertEquals(23, endCal.get(Calendar.HOUR_OF_DAY))
        assertEquals(59, endCal.get(Calendar.MINUTE))
        assertEquals(59, endCal.get(Calendar.SECOND))
        assertEquals(999, endCal.get(Calendar.MILLISECOND))
        assertTrue(end > start)
    }

    // ---- helpers ----

    private fun sampleState() = StatsUiState(
        year = 2025,
        month = 2,
        isMonthMode = true,
        dateLabel = "2025-03",
        totalExpense = 50.0,
        totalIncome = 100.0,
        balance = 50.0,
        dailyAvg = 1.6,
        totalTransfer = 0.0,
        totalRepayment = 0.0,
        totalRefund = 0.0
    )

    private fun expense(
        amount: Double,
        categoryName: String,
        excludeFromStats: Boolean = false
    ) = Bill(
        type = Bill.TYPE_EXPENSE,
        amount = amount,
        categoryName = categoryName,
        time = 1L,
        excludeFromStats = excludeFromStats
    )

    private fun income(amount: Double, categoryName: String) = Bill(
        type = Bill.TYPE_INCOME,
        amount = amount,
        categoryName = categoryName,
        time = 1L
    )
}
