package com.taostudio.tapaccounting.ui.main.stats

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0 闪退回归：总支出/总收入入口 + 分类切换入口。
 *
 * - 概览账单过滤必须与 StatsViewModel.getXxxBills 口径一致（排除退款/不计入统计，转账/还款/退款各自归位）；
 * - 排序/高度纯函数必须与弹窗实现同口径，且空/越界输入不崩；
 * - 分类行排序与主题色落定必须在空 palette 下回退、不抛 ArithmeticException。
 */
class StatsCrashRegressionTest {

    private fun bill(
        id: Long,
        type: Int,
        subType: Int = Bill.SUBTYPE_NORMAL,
        amount: Double = 10.0,
        time: Long = 1_000L,
        category: String = "餐饮",
        excludeFromStats: Boolean = false
    ) = Bill(
        id = id,
        type = type,
        subType = subType,
        amount = amount,
        categoryName = category,
        time = time,
        excludeFromStats = excludeFromStats
    )

    @Test
    fun `overview expense excludes refunds and excluded bills`() {
        val bills = listOf(
            bill(1, Bill.TYPE_EXPENSE, amount = 30.0, time = 3L),
            bill(2, Bill.TYPE_EXPENSE, subType = Bill.SUBTYPE_REFUND, amount = 99.0, time = 4L),
            bill(3, Bill.TYPE_EXPENSE, amount = 40.0, excludeFromStats = true),
            bill(4, Bill.TYPE_INCOME, amount = 100.0)
        )
        val expense = filterOverviewBills(bills, OverviewBillKind.EXPENSE)
        assertEquals(listOf(1L), expense.map { it.id })
    }

    @Test
    fun `overview income excludes refunds and excluded bills`() {
        val bills = listOf(
            bill(1, Bill.TYPE_INCOME, amount = 100.0, time = 2L),
            bill(2, Bill.TYPE_INCOME, subType = Bill.SUBTYPE_REFUND, amount = 50.0, time = 3L),
            bill(3, Bill.TYPE_INCOME, amount = 60.0, excludeFromStats = true)
        )
        val income = filterOverviewBills(bills, OverviewBillKind.INCOME)
        assertEquals(listOf(1L), income.map { it.id })
    }

    @Test
    fun `overview transfer repayment refund route correctly`() {
        val bills = listOf(
            bill(1, Bill.TYPE_TRANSFER, subType = Bill.SUBTYPE_NORMAL),
            bill(2, Bill.TYPE_TRANSFER, subType = Bill.SUBTYPE_REPAYMENT),
            bill(3, Bill.TYPE_EXPENSE, subType = Bill.SUBTYPE_REFUND)
        )
        assertEquals(listOf(1L), filterOverviewBills(bills, OverviewBillKind.TRANSFER).map { it.id })
        assertEquals(listOf(2L), filterOverviewBills(bills, OverviewBillKind.REPAYMENT).map { it.id })
        assertEquals(listOf(3L), filterOverviewBills(bills, OverviewBillKind.REFUND).map { it.id })
    }

    @Test
    fun `overview bills sort newest first by time then id`() {
        val bills = listOf(
            bill(1, Bill.TYPE_EXPENSE, time = 100L),
            bill(2, Bill.TYPE_EXPENSE, time = 300L),
            bill(3, Bill.TYPE_EXPENSE, time = 300L)
        )
        val sorted = sortBillsForSheet(bills, newestFirst = true)
        assertEquals(listOf(3L, 2L, 1L), sorted.map { it.id })
        val oldest = sortBillsForSheet(bills, newestFirst = false)
        assertEquals(listOf(1L, 2L, 3L), oldest.map { it.id })
    }

    @Test
    fun `bill sheet target height caps at 0_9 screen and never zero`() {
        assertEquals(900, computeBillSheetTargetHeight(100, 900, 1000))
        assertEquals(500, computeBillSheetTargetHeight(200, 300, 1000))
        assertTrue(computeBillSheetTargetHeight(0, 0, 1000) >= 1)
        assertTrue(computeBillSheetTargetHeight(10, 20, 0) >= 1)
        // 空列表：chrome + 0，不崩且封顶
        assertTrue(computeBillSheetTargetHeight(120, 0, 1000) >= 1)
    }

    @Test
    fun `ordered items keep first frame non-empty and pin moves to front`() {
        val items = listOf(
            CategoryStat("餐饮", 30.0, 60f, 0.0),
            CategoryStat("交通", 20.0, 40f, 0.0)
        )
        // 构造器非空 items 时首帧不能为空（SubCategoryBottomSheet 回归）。
        val firstFrame = orderedCategoryItems(items, null)
        assertEquals(2, firstFrame.size)
        assertEquals("餐饮", firstFrame[0].categoryName)

        val pinned = orderedCategoryItems(items, "交通")
        assertEquals("交通", pinned[0].categoryName)
        assertEquals("餐饮", pinned[1].categoryName)

        // 不存在的置顶名：保持原序，不崩。
        assertEquals(items, orderedCategoryItems(items, "不存在"))
    }

    @Test
    fun `theme color falls back when palette empty`() {
        val fallback = -0x777778
        // 空 palette 必须回退，不抛 / by zero。
        assertEquals(
            fallback,
            resolveCategoryThemeColor(emptyMap(), emptyList(), "餐饮", 0, fallback)
        )
        assertEquals(
            0xFF0000,
            resolveCategoryThemeColor(mapOf("餐饮" to 0xFF0000), emptyList(), "餐饮", 0, fallback)
        )
        // 非空 palette 按位置取模。
        val palette = listOf(11, 22, 33)
        assertEquals(11, resolveCategoryThemeColor(emptyMap(), palette, "A", 0, fallback))
        assertEquals(22, resolveCategoryThemeColor(emptyMap(), palette, "B", 1, fallback))
        assertEquals(11, resolveCategoryThemeColor(emptyMap(), palette, "C", 3, fallback))
    }
}
