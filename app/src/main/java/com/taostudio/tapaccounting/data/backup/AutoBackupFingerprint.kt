package com.taostudio.tapaccounting.data.backup

import java.security.MessageDigest

data class AutoBackupPlan(
    val shouldPublishLocal: Boolean,
    val shouldUploadCloud: Boolean,
    val shouldMarkCloudPending: Boolean,
    val skippedUnchanged: Boolean
)

object AutoBackupFingerprint {
    fun computeContentHash(modules: List<BackupV2Module>, mode: String): String {
        val lines = mutableListOf(mode.lowercase())
        modules.sortedBy { it.name }.forEach { m ->
            lines += "${m.name}|${m.itemCount}|${m.byteSize}|${m.sha256}"
        }
        val raw = lines.joinToString("\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    fun plan(
        contentHash: String,
        lastLocalHash: String?,
        lastCloudHash: String?,
        hasExistingLocalBackup: Boolean,
        cloudEnabled: Boolean,
        isWifiConnected: Boolean,
        cloudWifiOnly: Boolean,
        cloudPending: Boolean
    ): AutoBackupPlan {
        val localNeedsUpdate = contentHash != lastLocalHash || !hasExistingLocalBackup
        val cloudNeedsUpdate = cloudEnabled && (contentHash != lastCloudHash || cloudPending)
        val canUploadCloudNow = cloudNeedsUpdate && (!cloudWifiOnly || isWifiConnected)
        val shouldMarkCloudPending = cloudNeedsUpdate && !canUploadCloudNow
        val skippedUnchanged = !localNeedsUpdate && !cloudNeedsUpdate
        return AutoBackupPlan(
            shouldPublishLocal = localNeedsUpdate,
            shouldUploadCloud = canUploadCloudNow,
            shouldMarkCloudPending = shouldMarkCloudPending,
            skippedUnchanged = skippedUnchanged
        )
    }
}
