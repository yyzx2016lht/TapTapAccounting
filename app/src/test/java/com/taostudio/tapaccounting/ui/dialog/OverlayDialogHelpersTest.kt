package com.taostudio.tapaccounting.ui.dialog

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.util.Calendar

/**
 * Pure JVM tests for helpers extracted out of [OverlayDialogs].
 * 只覆盖纯函数，不依赖 Android framework / 真机。
 */
class OverlayDialogHelpersTest {

    // —— escapeLikeWildcards ——

    @Test
    fun escapeLikeWildcards_plainQueryUntouched() {
        assertEquals("coffee", escapeLikeWildcards("coffee"))
        assertEquals("", escapeLikeWildcards(""))
    }

    @Test
    fun escapeLikeWildcards_escapesPercent() {
        assertEquals("50\\%", escapeLikeWildcards("50%"))
        assertEquals("\\%\\%", escapeLikeWildcards("%%"))
    }

    @Test
    fun escapeLikeWildcards_escapesUnderscore() {
        assertEquals("a\\_b", escapeLikeWildcards("a_b"))
        assertEquals("\\_\\_", escapeLikeWildcards("__"))
    }

    @Test
    fun escapeLikeWildcards_escapesBackslashFirst() {
        assertEquals("a\\\\b", escapeLikeWildcards("a\\b"))
        assertEquals("\\\\", escapeLikeWildcards("\\"))
    }

    @Test
    fun escapeLikeWildcards_combinedWildcards() {
        assertEquals("\\%\\_\\\\", escapeLikeWildcards("%_\\"))
    }

    @Test
    fun escapeLikeWildcards_leavesCjkUntouched() {
        assertEquals("餐饮\\_早餐", escapeLikeWildcards("餐饮_早餐"))
    }

    // —— customTimePickerMaxDayOf ——

    @Test
    fun maxDayOf_leapFebruary() {
        assertEquals(29, customTimePickerMaxDayOf(2024, 2))
        assertEquals(29, customTimePickerMaxDayOf(2000, 2))
        assertEquals(29, customTimePickerMaxDayOf(1600, 2))
    }

    @Test
    fun maxDayOf_nonLeapFebruary() {
        assertEquals(28, customTimePickerMaxDayOf(2025, 2))
        assertEquals(28, customTimePickerMaxDayOf(1900, 2))
        assertEquals(28, customTimePickerMaxDayOf(2100, 2))
    }

    @Test
    fun maxDayOf_thirtyDayMonths() {
        assertEquals(30, customTimePickerMaxDayOf(2023, 4))
        assertEquals(30, customTimePickerMaxDayOf(2023, 6))
        assertEquals(30, customTimePickerMaxDayOf(2023, 9))
        assertEquals(30, customTimePickerMaxDayOf(2023, 11))
    }

    @Test
    fun maxDayOf_thirtyOneDayMonths() {
        assertEquals(31, customTimePickerMaxDayOf(2023, 1))
        assertEquals(31, customTimePickerMaxDayOf(2023, 3))
        assertEquals(31, customTimePickerMaxDayOf(2023, 5))
        assertEquals(31, customTimePickerMaxDayOf(2023, 7))
        assertEquals(31, customTimePickerMaxDayOf(2023, 8))
        assertEquals(31, customTimePickerMaxDayOf(2023, 10))
        assertEquals(31, customTimePickerMaxDayOf(2023, 12))
    }

    // —— buildCustomTimePickerCalendar ——

    @Test
    fun buildCalendar_keepsValidDate() {
        val cal = buildCustomTimePickerCalendar(2024, 2, 29, 13, 45)
        assertEquals(2024, cal.get(Calendar.YEAR))
        assertEquals(Calendar.FEBRUARY, cal.get(Calendar.MONTH))
        assertEquals(29, cal.get(Calendar.DAY_OF_MONTH))
        assertEquals(13, cal.get(Calendar.HOUR_OF_DAY))
        assertEquals(45, cal.get(Calendar.MINUTE))
        assertEquals(0, cal.get(Calendar.SECOND))
        assertEquals(0, cal.get(Calendar.MILLISECOND))
    }

    @Test
    fun buildCalendar_clampsDayToMonthEnd() {
        val cal = buildCustomTimePickerCalendar(2025, 2, 31, 0, 0)
        assertEquals(Calendar.FEBRUARY, cal.get(Calendar.MONTH))
        assertEquals(28, cal.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun buildCalendar_clampsDayInThirtyDayMonth() {
        val cal = buildCustomTimePickerCalendar(2023, 4, 31, 8, 5)
        assertEquals(Calendar.APRIL, cal.get(Calendar.MONTH))
        assertEquals(30, cal.get(Calendar.DAY_OF_MONTH))
    }

    @Test
    fun buildCalendar_handlesMonthBoundaryTimes() {
        val cal = buildCustomTimePickerCalendar(2023, 12, 31, 23, 59)
        assertEquals(2023, cal.get(Calendar.YEAR))
        assertEquals(Calendar.DECEMBER, cal.get(Calendar.MONTH))
        assertEquals(31, cal.get(Calendar.DAY_OF_MONTH))
        assertEquals(23, cal.get(Calendar.HOUR_OF_DAY))
        assertEquals(59, cal.get(Calendar.MINUTE))
    }

    // —— categorySectionKey ——

    @Test
    fun sectionKey_includesDbTypeAndName() {
        assertEquals("0::餐饮", categorySectionKey(0, "餐饮"))
        assertEquals("1::餐饮", categorySectionKey(1, "餐饮"))
        assertNotEquals(categorySectionKey(0, "餐饮"), categorySectionKey(1, "餐饮"))
    }
}
