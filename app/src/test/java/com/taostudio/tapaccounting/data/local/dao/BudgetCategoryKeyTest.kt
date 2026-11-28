package com.taostudio.tapaccounting.data.local.dao

import com.taostudio.tapaccounting.data.local.entity.Budget
import org.junit.Assert.assertEquals
import org.junit.Test

class BudgetCategoryKeyTest {

    @Test
    fun `negative synced category key is preserved`() {
        assertEquals(
            -8069123L,
            resolveBudgetCategoryKey(categoryId = null, categoryKey = -8069123L)
        )
    }

    @Test
    fun `total budget keeps the zero slot`() {
        assertEquals(
            Budget.TOTAL_CATEGORY_KEY,
            resolveBudgetCategoryKey(categoryId = null, categoryKey = Budget.TOTAL_CATEGORY_KEY)
        )
    }

    @Test
    fun `local category id wins over stale key`() {
        assertEquals(
            42L,
            resolveBudgetCategoryKey(categoryId = 42L, categoryKey = Budget.TOTAL_CATEGORY_KEY)
        )
    }
}
