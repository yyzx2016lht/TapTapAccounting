package com.taostudio.tapaccounting.logic

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.Calendar

class AccountingFormKeypadActionTest {

    @Test
    fun resolveKeypadConfirmAction_returnsEqualsWhenOperatorPresent() {
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.EQUALS,
            AccountingFormController.resolveKeypadConfirmAction("12+8")
        )
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.EQUALS,
            AccountingFormController.resolveKeypadConfirmAction("50-12.5")
        )
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.EQUALS,
            AccountingFormController.resolveKeypadConfirmAction("3×4")
        )
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.EQUALS,
            AccountingFormController.resolveKeypadConfirmAction("100÷2")
        )
    }

    @Test
    fun resolveKeypadConfirmAction_returnsConfirmForPlainOrEmptyAmount() {
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.CONFIRM,
            AccountingFormController.resolveKeypadConfirmAction("")
        )
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.CONFIRM,
            AccountingFormController.resolveKeypadConfirmAction("28.50")
        )
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.CONFIRM,
            AccountingFormController.resolveKeypadConfirmAction("100")
        )
    }

    @Test
    fun resolveQuickDateChip_identifiesTodayYesterdayAndOther() {
        val nowCal = Calendar.getInstance().apply {
            set(2026, Calendar.NOVEMBER, 23, 14, 30, 0)
        }
        val todayMorning = Calendar.getInstance().apply {
            set(2026, Calendar.NOVEMBER, 23, 8, 0, 0)
        }
        val yesterdayNight = Calendar.getInstance().apply {
            set(2026, Calendar.NOVEMBER, 22, 23, 45, 0)
        }
        val twoDaysAgo = Calendar.getInstance().apply {
            set(2026, Calendar.NOVEMBER, 21, 12, 0, 0)
        }

        assertEquals(
            AccountingFormController.Companion.QuickDateChip.TODAY,
            AccountingFormController.resolveQuickDateChip(todayMorning.timeInMillis, nowCal.timeInMillis)
        )
        assertEquals(
            AccountingFormController.Companion.QuickDateChip.YESTERDAY,
            AccountingFormController.resolveQuickDateChip(yesterdayNight.timeInMillis, nowCal.timeInMillis)
        )
        assertEquals(
            AccountingFormController.Companion.QuickDateChip.NONE,
            AccountingFormController.resolveQuickDateChip(twoDaysAgo.timeInMillis, nowCal.timeInMillis)
        )
        assertEquals(
            AccountingFormController.Companion.QuickDateChip.NONE,
            AccountingFormController.resolveQuickDateChip(0L, nowCal.timeInMillis)
        )
    }
}
