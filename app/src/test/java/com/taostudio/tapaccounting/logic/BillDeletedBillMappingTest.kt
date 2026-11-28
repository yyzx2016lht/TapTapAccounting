package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class BillDeletedBillMappingTest {

    private fun bill(id: Long = 7L): Bill = Bill(
        id = id,
        type = Bill.TYPE_EXPENSE,
        subType = Bill.SUBTYPE_REFUND,
        amount = 12.5,
        originalAmount = 30.0,
        currency = "USD",
        exchangeRate = 7.1,
        categoryId = 3L,
        accountId = 4L,
        toAccountId = 5L,
        categoryName = "餐饮",
        accountName = "信用卡",
        toAccountName = "储蓄卡",
        time = 1_700_000_000_000L,
        remark = "退款",
        fee = 0.5,
        bookName = "旅行账本",
        relatedBillId = 6L,
        excludeFromStats = true
    )

    @Test
    fun `all recyclable fields are copied`() {
        val deleted = billToDeletedBill(bill(), deletedAt = 123L)
        assertEquals(7L, deleted.originalBillId)
        assertEquals(Bill.TYPE_EXPENSE, deleted.type)
        assertEquals(Bill.SUBTYPE_REFUND, deleted.subType)
        assertEquals(12.5, deleted.amount, 0.0)
        assertEquals(30.0, deleted.originalAmount, 0.0)
        assertEquals("USD", deleted.currency)
        assertEquals(7.1, deleted.exchangeRate, 0.0)
        assertEquals(3L, deleted.categoryId)
        assertEquals(4L, deleted.accountId)
        assertEquals(5L, deleted.toAccountId)
        assertEquals("餐饮", deleted.categoryName)
        assertEquals("信用卡", deleted.accountName)
        assertEquals("储蓄卡", deleted.toAccountName)
        assertEquals(1_700_000_000_000L, deleted.time)
        assertEquals("退款", deleted.remark)
        assertEquals(0.5, deleted.fee, 0.0)
        assertEquals("旅行账本", deleted.bookName)
        assertEquals(6L, deleted.relatedBillId)
        assertEquals(true, deleted.excludeFromStats)
        assertEquals(123L, deleted.deletedAt)
    }

    @Test
    fun `default deletedAt is a fresh timestamp`() {
        val before = System.currentTimeMillis()
        val deleted = billToDeletedBill(bill())
        val after = System.currentTimeMillis()
        assertEquals(true, deleted.deletedAt in before..after)
    }

    @Test
    fun `bills deleted in the same batch can share one timestamp`() {
        val first = billToDeletedBill(bill(1L), deletedAt = 999L)
        val second = billToDeletedBill(bill(2L), deletedAt = 999L)
        assertEquals(999L, first.deletedAt)
        assertEquals(999L, second.deletedAt)
        assertNotEquals(first.originalBillId, second.originalBillId)
    }
}
