package com.taostudio.tapaccounting.data.backup

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutoBackupFingerprintTest {
    private fun modules() = listOf(
        BackupV2Module("b", 1L, 10L, "a".repeat(64)),
        BackupV2Module("a", 2L, 20L, "b".repeat(64))
    )

    @Test
    fun `same content with different order has same hash`() {
        val m1 = modules()
        val m2 = m1.reversed()
        assertEquals(
            AutoBackupFingerprint.computeContentHash(m1, "lite"),
            AutoBackupFingerprint.computeContentHash(m2, "lite")
        )
    }

    @Test
    fun `different mode has different hash`() {
        val m = modules()
        assertTrue(
            AutoBackupFingerprint.computeContentHash(m, "lite") !=
                AutoBackupFingerprint.computeContentHash(m, "full")
        )
    }

    @Test
    fun `unchanged content with local file and cloud synced is skipped`() {
        val hash = AutoBackupFingerprint.computeContentHash(modules(), "lite")
        val plan = AutoBackupFingerprint.plan(
            contentHash = hash,
            lastLocalHash = hash,
            lastCloudHash = hash,
            hasExistingLocalBackup = true,
            cloudEnabled = true,
            isWifiConnected = true,
            cloudWifiOnly = true,
            cloudPending = false
        )
        assertTrue(plan.skippedUnchanged)
        assertFalse(plan.shouldPublishLocal)
        assertFalse(plan.shouldUploadCloud)
        assertFalse(plan.shouldMarkCloudPending)
    }

    @Test
    fun `unchanged content without local file publishes local`() {
        val hash = AutoBackupFingerprint.computeContentHash(modules(), "lite")
        val plan = AutoBackupFingerprint.plan(
            contentHash = hash,
            lastLocalHash = hash,
            lastCloudHash = hash,
            hasExistingLocalBackup = false,
            cloudEnabled = true,
            isWifiConnected = true,
            cloudWifiOnly = true,
            cloudPending = false
        )
        assertTrue(plan.shouldPublishLocal)
        assertFalse(plan.skippedUnchanged)
    }

    @Test
    fun `changed content wifi-only without wifi marks cloud pending`() {
        val plan = AutoBackupFingerprint.plan(
            contentHash = "new",
            lastLocalHash = "old",
            lastCloudHash = "old",
            hasExistingLocalBackup = true,
            cloudEnabled = true,
            isWifiConnected = false,
            cloudWifiOnly = true,
            cloudPending = false
        )
        assertTrue(plan.shouldPublishLocal)
        assertFalse(plan.shouldUploadCloud)
        assertTrue(plan.shouldMarkCloudPending)
        assertFalse(plan.skippedUnchanged)
    }

    @Test
    fun `unchanged content with cloud pending and wifi uploads cloud`() {
        val plan = AutoBackupFingerprint.plan(
            contentHash = "same",
            lastLocalHash = "same",
            lastCloudHash = "same",
            hasExistingLocalBackup = true,
            cloudEnabled = true,
            isWifiConnected = true,
            cloudWifiOnly = true,
            cloudPending = true
        )
        assertFalse(plan.shouldPublishLocal)
        assertTrue(plan.shouldUploadCloud)
        assertFalse(plan.shouldMarkCloudPending)
        assertFalse(plan.skippedUnchanged)
    }
}
