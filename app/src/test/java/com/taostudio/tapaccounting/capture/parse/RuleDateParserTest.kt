package com.taostudio.tapaccounting.capture.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleDateParserTest {

    @Test
    fun `parses chinese date without Date parse`() {
        val millis = RuleDateParser.parseMillis("2026年11月6日 22:30:43")
        assertNotNull(millis)
        assertTrue(millis!! > 0L)
    }

    @Test
    fun `parses iso and slash formats`() {
        assertNotNull(RuleDateParser.parseMillis("2026-11-06 22:30:43"))
        assertNotNull(RuleDateParser.parseMillis("2026/11/06 22:30"))
        assertNotNull(RuleDateParser.parseMillis("2026.11.06"))
    }

    @Test
    fun `numeric seconds and millis`() {
        assertEquals(1_793_975_443_000L, RuleDateParser.parseMillis("1793975443"))
        assertEquals(1_793_975_443_000L, RuleDateParser.parseMillis("1793975443000"))
    }

    @Test
    fun `invalid date returns null`() {
        assertNull(RuleDateParser.parseMillis("不是时间"))
    }
}
