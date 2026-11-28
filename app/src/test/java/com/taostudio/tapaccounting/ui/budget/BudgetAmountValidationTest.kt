package com.taostudio.tapaccounting.ui.budget

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BudgetAmountValidationTest {

    @Test
    fun `normal amounts parse with optional whitespace`() {
        assertEquals(1200.0, BudgetUi.parseAmount("1200")!!, 0.0)
        assertEquals(99.5, BudgetUi.parseAmount(" 99.5 ")!!, 0.0)
        assertEquals(
            BudgetUi.MAX_BUDGET_AMOUNT,
            BudgetUi.parseAmount("1000000000")!!,
            0.0
        )
    }

    @Test
    fun `zero negative and blank amounts are rejected`() {
        assertNull(BudgetUi.parseAmount("0"))
        assertNull(BudgetUi.parseAmount("-1"))
        assertNull(BudgetUi.parseAmount(""))
        assertNull(BudgetUi.parseAmount("   "))
        assertNull(BudgetUi.parseAmount(null))
    }

    @Test
    fun `non numeric and non finite amounts are rejected`() {
        assertNull(BudgetUi.parseAmount("abc"))
        assertNull(BudgetUi.parseAmount("12.3.4"))
        assertNull(BudgetUi.parseAmount("NaN"))
        assertNull(BudgetUi.parseAmount("Infinity"))
        assertNull(BudgetUi.parseAmount("-Infinity"))
    }

    @Test
    fun `astronomical keypad typos are rejected below the sane ceiling`() {
        // 键盘多按几个 0 的典型误触：800 亿
        assertNull(BudgetUi.parseAmount("80000000000"))
        assertNull(BudgetUi.parseAmount("1000000001"))
    }
}
