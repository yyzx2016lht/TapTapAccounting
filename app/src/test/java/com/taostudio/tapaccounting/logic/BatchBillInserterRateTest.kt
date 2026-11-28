package com.taostudio.tapaccounting.logic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class BatchBillInserterRateTest {

    @Test
    fun `CNY 汇率固定为 1`() {
        assertEquals(1.0, BatchBillInserter.resolveExchangeRateOrThrow("CNY", null), 0.0)
        assertEquals(1.0, BatchBillInserter.resolveExchangeRateOrThrow("cny", 7.2), 0.0)
    }

    @Test
    fun `非 CNY 有效汇率返回倒数`() {
        assertEquals(0.05, BatchBillInserter.resolveExchangeRateOrThrow("JPY", 20.0), 1e-12)
        assertEquals(0.125, BatchBillInserter.resolveExchangeRateOrThrow("USD", 8.0), 1e-12)
    }

    @Test
    fun `非 CNY 缺汇率明确抛错而不是静默按 1 记账`() {
        val error = assertThrows(IllegalStateException::class.java) {
            BatchBillInserter.resolveExchangeRateOrThrow("JPY", null)
        }
        assertTrue(error.message.orEmpty().contains("JPY"))
        assertTrue(error.message.orEmpty().contains("汇率"))
    }

    @Test
    fun `非 CNY 汇率非正数同样抛错`() {
        assertThrows(IllegalStateException::class.java) {
            BatchBillInserter.resolveExchangeRateOrThrow("USD", 0.0)
        }
        assertThrows(IllegalStateException::class.java) {
            BatchBillInserter.resolveExchangeRateOrThrow("USD", -1.0)
        }
    }
}
