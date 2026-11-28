package com.taostudio.tapaccounting.ui.main.home

import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.viewscope.LedgerViewScopeStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 账本切换回归：切账本瞬间必须清空旧账单，且视图范围 revision 必须递增。
 * 纯 JVM 单测，只覆盖不依赖 Context 的纯函数。
 */
class BookSwitchClearRegressionTest {

    private fun bill(bookName: String) = Bill(
        type = Bill.TYPE_EXPENSE,
        amount = 10.0,
        time = 1L,
        bookName = bookName
    )

    @Test
    fun `switching book requires clearing cached bills`() {
        assertTrue(
            HomeViewModel.HomeUiState.shouldClearCachedBills("账本A", "账本B", 5L, 5L)
        )
    }

    @Test
    fun `bumping revision requires clearing cached bills`() {
        assertTrue(
            HomeViewModel.HomeUiState.shouldClearCachedBills("账本A", "账本A", 5L, 6L)
        )
    }

    @Test
    fun `same book and revision keeps cache`() {
        assertFalse(
            HomeViewModel.HomeUiState.shouldClearCachedBills("账本A", "账本A", 5L, 5L)
        )
    }

    @Test
    fun `clearedForBookSwitch drops old bills and marks loading`() {
        val before = HomeViewModel.HomeUiState(
            monthlyBills = listOf(bill("账本A")),
            filteredByBook = listOf(bill("账本A")),
            selectedBookName = "账本A",
            selectedYear = 2026,
            selectedMonth = 11,
            viewScopeRevision = 5L,
            isLoading = false
        )
        val after = HomeViewModel.HomeUiState.clearedForBookSwitch(before, "账本B", 6L)
        assertEquals("账本B", after.selectedBookName)
        assertEquals(6L, after.viewScopeRevision)
        assertTrue(after.monthlyBills.isEmpty())
        assertTrue(after.filteredByBook.isEmpty())
        assertTrue(after.isLoading)
    }

    @Test
    fun `view scope revision always increments on legacy switch`() {
        assertEquals(6L, LedgerViewScopeStore.nextRevisionAfterClear(5L))
        assertEquals(1L, LedgerViewScopeStore.nextRevisionAfterClear(0L))
    }
}
