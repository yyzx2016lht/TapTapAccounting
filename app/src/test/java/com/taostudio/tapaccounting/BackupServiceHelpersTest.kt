package com.taostudio.tapaccounting

import com.taostudio.tapaccounting.data.backup.BackupModuleId
import com.taostudio.tapaccounting.data.backup.BackupPasswordKdfParameters
import com.taostudio.tapaccounting.data.local.entity.Asset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM coverage for helpers extracted out of BackupActivity in Wave 2.
 * These functions must stay Android-free so refactors of the Activity layer cannot
 * silently change CSV asset mapping, WebDAV defaults, backup module selection or KDF matching.
 */
class BackupServiceHelpersTest {

    private fun backupOptions(
        assets: Boolean = false,
        categories: Boolean = false,
        bills: Boolean = false,
        rules: Boolean = false,
        chatMessages: Boolean = false,
        chatMedia: Boolean = false,
        banners: Boolean = false
    ) = BackupOptions(
        backupAssets = assets,
        backupCategories = categories,
        backupBills = bills,
        backupRules = rules,
        backupChatMessages = chatMessages,
        backupChatMedia = chatMedia,
        backupSettingsGeneralBasic = false,
        backupSettingsGeneralAssets = false,
        backupSettingsGeneralCloud = false,
        backupSettingsDisplayEntries = false,
        backupSettingsDisplayBills = false,
        backupSettingsDisplayMultiBill = false,
        backupSettingsAiCore = false,
        backupSettingsAiChat = false,
        backupSettingsBooks = false,
        backupSettingsAdvancedRuntime = false,
        backupBanners = banners
    )

    private fun restoreOptions(
        assets: Boolean = false,
        bills: Boolean = false,
        budgets: Boolean = false,
        chatMessages: Boolean = false,
        chatMedia: Boolean = false,
        settingsAiCore: Boolean = false
    ) = RestoreOptions(
        restoreAssets = assets,
        restoreCategories = false,
        restoreBills = bills,
        restoreRules = false,
        restoreBudgets = budgets,
        restoreRecurringPatterns = false,
        restoreChatMessages = chatMessages,
        restoreChatMedia = chatMedia,
        restoreSettingsGeneralBasic = false,
        restoreSettingsGeneralAssets = false,
        restoreSettingsGeneralCloud = false,
        restoreSettingsDisplayEntries = false,
        restoreSettingsDisplayBills = false,
        restoreSettingsDisplayMultiBill = false,
        restoreSettingsAiCore = settingsAiCore,
        restoreSettingsAiChat = false,
        restoreSettingsBooks = false,
        restoreSettingsAdvancedRuntime = false,
        restoreSettingsGeneralLegacy = false,
        restoreSettingsDisplayLegacy = false,
        restoreSettingsAdvancedLegacy = false,
        restoreBanners = false
    )

    @Test
    fun `csv asset names drop placeholders and trim real names`() {
        assertEquals("", normalizeAssetImportName(""))
        assertEquals("", normalizeAssetImportName("   "))
        assertEquals("", normalizeAssetImportName("选择资产"))
        assertEquals("", normalizeAssetImportName("未知账户"))
        assertEquals("招商银行", normalizeAssetImportName("  招商银行  "))
    }

    @Test
    fun `csv asset category inference keeps credit-card keywords`() {
        assertEquals("CREDIT_CARD", inferImportedAssetCategory("招商信用卡"))
        assertEquals("CREDIT_CARD", inferImportedAssetCategory("花呗"))
        assertEquals("CREDIT_CARD", inferImportedAssetCategory("京东白条"))
        assertEquals("CREDIT_CARD", inferImportedAssetCategory("美团月付"))
        assertEquals("FUND", inferImportedAssetCategory("余额宝"))
        assertEquals("FUND", inferImportedAssetCategory("现金"))
    }

    @Test
    fun `webdav defaults are applied only for blank values`() {
        assertEquals("TapAccount", normalizeWebDavRemoteDir(""))
        assertEquals("TapAccount", normalizeWebDavRemoteDir("   "))
        assertEquals("MyBackups", normalizeWebDavRemoteDir("  MyBackups "))
        assertEquals("device", normalizeWebDavDeviceName(""))
        assertEquals("Pixel_7", normalizeWebDavDeviceName(" Pixel_7 "))
    }

    @Test
    fun `backup file size formats kilobytes and megabytes`() {
        assertTrue(formatBackupFileSize(512L).endsWith(" KB"))
        assertTrue(formatBackupFileSize(1536L).endsWith(" KB"))
        assertTrue(formatBackupFileSize(2L * 1024 * 1024).endsWith(" MB"))
    }

    @Test
    fun `kdf matching compares iterations and salt content`() {
        val base = BackupPasswordKdfParameters(salt = byteArrayOf(1, 2, 3, 4), iterations = 120_000)
        val sameContent = BackupPasswordKdfParameters(salt = byteArrayOf(1, 2, 3, 4), iterations = 120_000)
        val otherSalt = BackupPasswordKdfParameters(salt = byteArrayOf(1, 2, 3, 5), iterations = 120_000)
        val otherIterations = BackupPasswordKdfParameters(salt = byteArrayOf(1, 2, 3, 4), iterations = 240_000)

        assertTrue(sameKdfParameters(base, sameContent))
        assertFalse(sameKdfParameters(base, otherSalt))
        assertFalse(sameKdfParameters(base, otherIterations))
    }

    @Test
    fun `root cause message prefers the deepest non blank cause`() {
        val nested = IllegalStateException("outer", IllegalArgumentException("deep cause"))
        assertEquals("deep cause", rootCauseMessage(nested))

        val blankCause = IllegalStateException("outer", RuntimeException("   "))
        assertEquals("outer", rootCauseMessage(blankCause))

        assertEquals("IllegalArgumentException", rootCauseMessage(IllegalArgumentException()))
    }

    @Test
    fun `backup options report any module and map bills to core modules`() {
        assertFalse(backupOptions().hasAnyModuleSelected())
        assertTrue(backupOptions(rules = true).hasAnyModuleSelected())

        val billsOnly = backupOptions(bills = true).toContentPolicy()
        assertTrue(BackupModuleId.BILLS in billsOnly.dataModules)
        assertTrue(BackupModuleId.DELETED_BILLS in billsOnly.dataModules)
        assertTrue(BackupModuleId.INVESTMENT_LOTS in billsOnly.dataModules)
        assertFalse(BackupModuleId.ASSETS in billsOnly.dataModules)
        // Budgets and recurrence rules are always carried alongside financial data.
        assertTrue(BackupModuleId.BUDGETS in billsOnly.dataModules)
        assertTrue(BackupModuleId.RECURRING_PATTERNS in billsOnly.dataModules)
        assertFalse(billsOnly.includeBanners)
        assertFalse(billsOnly.includeChatMedia)
        assertTrue(billsOnly.settingsModules.isEmpty())
    }

    @Test
    fun `backup options carry banners and chat media flags`() {
        val policy = backupOptions(chatMessages = true, chatMedia = true, banners = true).toContentPolicy()
        assertTrue(BackupModuleId.CHAT_MESSAGES in policy.dataModules)
        assertTrue(policy.includeChatMedia)
        assertTrue(policy.includeBanners)
    }

    @Test
    fun `restore options detect selections and classify database modules`() {
        assertFalse(restoreOptions().hasAnySelection())
        assertTrue(restoreOptions(settingsAiCore = true).hasAnySelection())

        assertFalse(restoreOptions(settingsAiCore = true).restoresDatabaseModules())
        assertTrue(restoreOptions(bills = true).restoresDatabaseModules())

        val localOnly = restoreOptions(bills = true, budgets = true, chatMessages = true, chatMedia = true).localModulesOnly()
        assertFalse(localOnly.restoreBills)
        assertFalse(localOnly.restoreBudgets)
        assertFalse(localOnly.restoreChatMessages)
        assertFalse(localOnly.restoreChatMedia)
        assertFalse(localOnly.hasAnySelection())
    }

    @Test
    fun `isCsvTempAsset matches type or real marker constant and ignores stale literal`() {
        val byType = Asset(id = 1L, name = "卡A", type = CSV_TEMP_ASSET_TYPE, balance = 0.0)
        val byRemarkOnly = Asset(id = 2L, name = "卡B", type = "储蓄卡", balance = 0.0, remark = CSV_TEMP_ASSET_MARKER)
        val staleLiteral = Asset(id = 3L, name = "卡C", type = "储蓄卡", balance = 0.0, remark = "CSV_TEMP_ASSET_MARKER")
        val normal = Asset(id = 4L, name = "招行", type = "储蓄卡", balance = 100.0, remark = "日常")

        assertTrue(isCsvTempAsset(byType))
        assertTrue(isCsvTempAsset(byRemarkOnly))
        assertFalse(isCsvTempAsset(staleLiteral))
        assertFalse(isCsvTempAsset(normal))
    }
}
