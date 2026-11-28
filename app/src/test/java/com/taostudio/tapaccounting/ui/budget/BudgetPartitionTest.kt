package com.taostudio.tapaccounting.ui.budget

import com.taostudio.tapaccounting.data.local.entity.Budget
import com.taostudio.tapaccounting.logic.BudgetService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class BudgetPartitionTest {

    private fun overview(
        categoryId: Long?,
        categoryKey: Long = categoryId ?: Budget.TOTAL_CATEGORY_KEY,
        categoryName: String? = null
    ) = BudgetService.BudgetOverview(
        budget = Budget(
            bookId = 1L,
            bookName = "家庭",
            categoryId = categoryId,
            categoryKey = categoryKey,
            categoryName = categoryName,
            yearMonth = "2026-11",
            amount = 1000.0,
            createdAt = 1L,
            updatedAt = 1L
        ),
        progress = BudgetService.buildProgress(
            budgetAmount = 1000.0,
            usedAmount = 100.0,
            alertThreshold = 0.8,
            yearMonth = "2026-11",
            nowMillis = 1_792_800_000_000L
        )
    )

    @Test
    fun `partition keeps total budget apart from synced category budget`() {
        val total = overview(categoryId = null, categoryKey = Budget.TOTAL_CATEGORY_KEY)
        val synced = overview(
            categoryId = null,
            categoryKey = -8069123L,
            categoryName = "吃的 - 三餐"
        )
        val local = overview(categoryId = 42L, categoryName = "交通")

        val (totalResult, categories) = partitionBudgets(listOf(total, synced, local))

        assertSame(total, totalResult)
        assertEquals(listOf(synced, local), categories)
        assertEquals("吃的 - 三餐", categories.first().budget.categoryName)
    }

    @Test
    fun `synced category budget is not mistaken for total when total is absent`() {
        val synced = overview(
            categoryId = null,
            categoryKey = -8069123L,
            categoryName = "吃的 - 三餐"
        )

        val (totalResult, categories) = partitionBudgets(listOf(synced))

        assertNull(totalResult)
        assertEquals(listOf(synced), categories)
    }
}
