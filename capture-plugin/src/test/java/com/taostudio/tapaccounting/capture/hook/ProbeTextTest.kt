package com.taostudio.tapaccounting.capture.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ProbeTextTest {

    @Test
    fun currencyThousandsSeparator() {
        assertEquals(100000L, ProbeText.parseAmountCents("¥1,000.00"))
    }

    @Test
    fun contextThousandsSeparator() {
        assertEquals(
            1234567L,
            ProbeText.parseAmountCents("付款金额 12,345.67", requireCurrency = false),
        )
    }

    @Test
    fun plainThousandsWithoutCurrency() {
        assertEquals(100000L, ProbeText.toCents("1,000"))
        assertEquals(
            100000L,
            ProbeText.parseAmountCents("金额 1,000", requireCurrency = false),
        )
        assertEquals(100000L, ProbeText.parseJsonAmountCents("""{"amount": "1,000"}"""))
    }

    @Test
    fun currencyWithoutSeparatorStillWorks() {
        assertEquals(1200L, ProbeText.parseAmountCents("¥12.00"))
    }

    @Test
    fun noAmountReturnsNull() {
        assertNull(ProbeText.parseAmountCents("无金额文本"))
        assertNull(ProbeText.parseAmountCents("无金额文本", requireCurrency = false))
    }
}
