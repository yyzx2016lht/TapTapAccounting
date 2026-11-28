package com.taostudio.tapaccounting.data.sync

import com.taostudio.tapaccounting.data.sync.protocol.Operation
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SharedSyncPolicyTest {
    @Test
    fun `background sync skips a recently completed ledger with no pending upload`() {
        assertFalse(
            SharedSyncPolicy.shouldRunBackgroundSync(
                pendingUploadCount = 0,
                lastSyncTime = 950_000L,
                now = 1_000_000L
            )
        )
    }

    @Test
    fun `pending upload bypasses background quiet period`() {
        assertTrue(
            SharedSyncPolicy.backgroundMode(
                pendingUploadCount = 1,
                lastSyncTime = 999_999L,
                now = 1_000_000L
            ) == SharedSyncPolicy.BackgroundMode.UPLOAD_ONLY
        )
    }

    @Test
    fun `stale ledger is polled for remote changes`() {
        assertTrue(
            SharedSyncPolicy.backgroundMode(
                pendingUploadCount = 0,
                lastSyncTime = 0L,
                now = SharedSyncPolicy.BACKGROUND_QUIET_PERIOD_MS
            ) == SharedSyncPolicy.BackgroundMode.FULL
        )
    }

    @Test
    fun `pending upload also performs full poll when ledger is stale`() {
        assertTrue(
            SharedSyncPolicy.backgroundMode(
                pendingUploadCount = 2,
                lastSyncTime = 1L,
                now = SharedSyncPolicy.BACKGROUND_QUIET_PERIOD_MS + 1L
            ) == SharedSyncPolicy.BackgroundMode.FULL
        )
    }

    @Test
    fun `explicit recipient refresh bypasses quiet period`() {
        assertTrue(
            SharedSyncPolicy.backgroundMode(
                pendingUploadCount = 0,
                lastSyncTime = 999_999L,
                now = 1_000_000L,
                forceFull = true
            ) == SharedSyncPolicy.BackgroundMode.FULL
        )
    }

    @Test
    fun `ledger with a previous sync error bypasses quiet period`() {
        assertTrue(
            SharedSyncPolicy.backgroundMode(
                pendingUploadCount = 0,
                lastSyncTime = 999_999L,
                now = 1_000_000L,
                hasLastError = true
            ) == SharedSyncPolicy.BackgroundMode.FULL
        )
    }

    @Test
    fun `wins falls back to existing entity revision when sync_operation history is absent`() {
        fun op(type: String, revision: Long, deviceId: String = "device-b") = Operation(
            operationId = "123e4567-e89b-42d3-a456-426614174000",
            type = type,
            entityType = "bill",
            entityId = "123e4567-e89b-42d3-a456-426614174001",
            revision = revision,
            deviceId = deviceId,
            memberId = "123e4567-e89b-42d3-a456-426614174003",
            timestamp = 1_000L
        )

        assertTrue(SharedSyncEngine.wins(null, op("update", revision = 1L), existingRevision = 0L))
        assertFalse(SharedSyncEngine.wins(null, op("update", revision = 2L), existingRevision = 3L, existingDeviceId = "device-b"))
        assertFalse(SharedSyncEngine.wins(null, op("update", revision = 3L, deviceId = "device-a"), existingRevision = 3L, existingDeviceId = "device-b"))
        assertFalse(SharedSyncEngine.wins(null, op("update", revision = 3L, deviceId = "device-b"), existingRevision = 3L, existingDeviceId = "device-b"))
        assertTrue(SharedSyncEngine.wins(null, op("update", revision = 3L, deviceId = "device-c"), existingRevision = 3L, existingDeviceId = "device-b"))
        assertTrue(SharedSyncEngine.wins(null, op("update", revision = 4L), existingRevision = 3L, existingDeviceId = "device-b"))
        assertTrue(SharedSyncEngine.wins(null, op("delete", revision = 4L), existingRevision = 3L, existingDeviceId = "device-b"))
        assertFalse(SharedSyncEngine.wins(null, op("delete", revision = 2L), existingRevision = 3L, existingDeviceId = "device-b"))
    }

    @Test
    fun `worker retries a failed remote pull even with no pending uploads`() {
        assertTrue(
            SharedSyncPolicy.shouldRetryWorker(
                failedLedgerCount = 1,
                pendingUploadCount = 0
            )
        )
    }

    @Test
    fun `worker completes only when all ledgers succeeded and upload queue is empty`() {
        assertFalse(
            SharedSyncPolicy.shouldRetryWorker(
                failedLedgerCount = 0,
                pendingUploadCount = 0
            )
        )
        assertTrue(
            SharedSyncPolicy.shouldRetryWorker(
                failedLedgerCount = 0,
                pendingUploadCount = 1
            )
        )
    }

    @Test
    fun `no shared ledger schedules no background sync`() {
        assertFalse(SharedSyncPolicy.shouldScheduleSync(sharedLedgerCount = 0))
    }

    @Test
    fun `any shared ledger keeps background sync enabled`() {
        assertTrue(SharedSyncPolicy.shouldScheduleSync(sharedLedgerCount = 1))
        assertTrue(SharedSyncPolicy.shouldScheduleSync(sharedLedgerCount = 3))
    }
}
