package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiEntryGuardTest {

    @Test
    fun suppressesClickWithinWindowAfterKeypadClose() {
        val closedAt = 10_000L
        assertTrue(TransferConstraintGuard.shouldSuppressAiEntry(closedAt, closedAt))
        assertTrue(TransferConstraintGuard.shouldSuppressAiEntry(closedAt, closedAt + 100))
        assertTrue(
            TransferConstraintGuard.shouldSuppressAiEntry(
                closedAt,
                closedAt + TransferConstraintGuard.AI_ENTRY_GUARD_WINDOW_MS - 1
            )
        )
    }

    @Test
    fun allowsClickAfterWindowExpires() {
        val closedAt = 10_000L
        assertFalse(
            TransferConstraintGuard.shouldSuppressAiEntry(
                closedAt,
                closedAt + TransferConstraintGuard.AI_ENTRY_GUARD_WINDOW_MS
            )
        )
        assertFalse(TransferConstraintGuard.shouldSuppressAiEntry(closedAt, closedAt + 1_000))
    }

    @Test
    fun neverSuppressesWithoutKeypadClose() {
        assertFalse(TransferConstraintGuard.shouldSuppressAiEntry(0L, 10_000L))
        assertFalse(TransferConstraintGuard.shouldSuppressAiEntry(-1L, 10_000L))
    }

    @Test
    fun ignoresClickBeforeCloseTimestamp() {
        val closedAt = 10_000L
        assertFalse(TransferConstraintGuard.shouldSuppressAiEntry(closedAt, closedAt - 1))
    }

    @Test
    fun refundDeleteRequiresConfirmOnlyForRefundSubtype() {
        assertTrue(TransferConstraintGuard.requiresRefundDeleteConfirm(Bill.SUBTYPE_REFUND))
        assertFalse(TransferConstraintGuard.requiresRefundDeleteConfirm(Bill.SUBTYPE_NORMAL))
    }
}
