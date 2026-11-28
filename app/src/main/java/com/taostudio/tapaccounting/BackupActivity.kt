package com.taostudio.tapaccounting

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.ScrollView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.taostudio.tapaccounting.data.backup.BackupDefaultDirHelper
import com.taostudio.tapaccounting.data.backup.BackupPasswordKeyMaterial
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.widget.SecondaryPageHeaderView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 备份与恢复 UI 入口。导出/导入的是 [BackupManager] 的 `.bak` 文件。
 *
 * 降级场景：若需提示用户恢复 [com.taostudio.tapaccounting.data.local.DatabaseDowngradeHelper]
 * 的自动 `.db` 备份，可在此或 [BackupActivity] 检测 `listBackups()` / `getLastBackupInfo()`，
 * 与 `.bak` 流程分开处理。
 *
 * 本类只保留 Activity 生命周期、section 路由、View 接线；归档加解密、WebDAV、CSV 迁移与
 * 各类对话框分别位于 [BackupCryptoExportService]、[BackupWebDavSyncService]、
 * [BackupCsvMigrationService] 与 [BackupUiDialogs]。
 */
class BackupActivity : AppCompatActivity() {
    internal enum class PendingStorageAction { BACKUP, RESTORE }

    companion object {
        const val EXTRA_OPEN_SECTION = "backup_open_section"
        const val EXTRA_QUICK_ONESHOT = "backup_quick_oneshot"
        const val SECTION_DO_BACKUP = "do_backup"
        const val SECTION_RESTORE = "restore"
        const val SECTION_SAVE_AS = "save_as"
        const val SECTION_CSV = "csv"
        const val SECTION_CLOUD = "cloud"

        private const val BACKUP_PREFS = "tap_backup_prefs"
    }

    private var pendingSaveAsKey: BackupPasswordKeyMaterial? = null
    private var pendingStorageAction: PendingStorageAction? = null

    internal val binder by lazy { BackupSectionBinder(this) }
    private val crypto by lazy { BackupCryptoExportService(this) }
    private val dialogs by lazy { BackupUiDialogs(this, crypto) }
    private val webDav by lazy { BackupWebDavSyncService(this, crypto) }
    private val csv by lazy { BackupCsvMigrationService(this) }

    private val saveBackupAsLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val passwordKey = pendingSaveAsKey.also { pendingSaveAsKey = null }
        val targetUri = result.data?.data
        if (result.resultCode == RESULT_OK && targetUri != null && passwordKey != null) {
            performBackup(targetUri, passwordKey)
        } else {
            passwordKey?.keyBytes?.fill(0)
        }
        if (result.resultCode != RESULT_OK && isQuickOneShot()) {
            finish()
        }
    }

    private val openDocumentLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.data?.let(dialogs::showRestoreDialog)
        } else if (intent?.getStringExtra(EXTRA_OPEN_SECTION) == SECTION_RESTORE) {
            finish()
        }
    }

    private val saveCsvLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.data?.let(csv::performCsvExport)
        } else if (intent?.getStringExtra(EXTRA_OPEN_SECTION) == SECTION_CSV && isQuickOneShot()) {
            finish()
        }
    }

    private val openCsvLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            result.data?.data?.let(csv::performCsvImport)
        } else if (intent?.getStringExtra(EXTRA_OPEN_SECTION) == SECTION_CSV && isQuickOneShot()) {
            finish()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_backup_new)

        findViewById<SecondaryPageHeaderView>(R.id.secondary_header).applyEdgeToEdge(window)
        EdgeToEdgeInsets.applyBottomNavPadding(findViewById(R.id.backup_scroll))
        findViewById<ImageView>(R.id.btn_back).setOnClickListener { finish() }
        binder.setupBackupPresetUi()
        webDav.setupAutoBackupUi()
        webDav.setupCloudSettingsUi()
        // Do not retain the insecure convenience PIN used by very old backup builds.
        getSharedPreferences(BACKUP_PREFS, MODE_PRIVATE).edit().remove("backup_last_pin_v1").apply()

        findViewById<MaterialButton>(R.id.btn_do_backup).setOnClickListener {
            ensureBackupPasswordReady {
                // 主操作：直接向默认目录发布一个独立加密版本。
                performBackupToDefaultDir()
            }
        }
        findViewById<MaterialButton>(R.id.btn_backup_save_as).setOnClickListener {
            dialogs.promptBackupPasswordSetup(persistForDirectBackup = false) { passwordKey ->
                pendingSaveAsKey?.keyBytes?.fill(0)
                pendingSaveAsKey = passwordKey
                // 另存为：带时间戳的新文件名，用户选择保存位置
                val fileName = BackupDefaultDirHelper.generateManualBackupFileName()
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_TITLE, fileName)
                }
                saveBackupAsLauncher.launch(intent)
            }
        }
        findViewById<View>(R.id.btn_do_restore).setOnClickListener {
            dialogs.showPrivateBackupBrowser()
        }

        findViewById<MaterialButton>(R.id.btn_export_csv).setOnClickListener {
            val fileName = "TapAccount_Bills_${SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())}.csv"
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "text/csv"
                putExtra(Intent.EXTRA_TITLE, fileName)
            }
            saveCsvLauncher.launch(intent)
        }

        findViewById<MaterialButton>(R.id.btn_import_csv).setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            openCsvLauncher.launch(intent)
        }
        findViewById<View>(R.id.btn_repair_csv_assets).setOnClickListener {
            csv.repairMissingCsvAssetBindings()
        }
        binder.setupCleanupButtons()
        binder.updateBackupProtectionHint()
        binder.updateBackupModeHint()
        findViewById<MaterialButton>(R.id.btn_manage_backup_password).setOnClickListener {
            dialogs.promptBackupPasswordSetup(
                persistForDirectBackup = true,
                isReset = hasUsableBackupPasswordKey(applicationContext),
                onPasswordPersisted = {
                    binder.updateBackupProtectionHint()
                    webDav.updateAutoBackupStatus()
                }
            ) { material -> material.keyBytes.fill(0) }
        }
        handleOpenSectionIntent()
    }

    override fun onResume() {
        super.onResume()
        EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(window, this)
        dialogs.checkAndShowDowngradeBackupPrompt()
    }

    override fun onDestroy() {
        pendingSaveAsKey?.keyBytes?.fill(0)
        pendingSaveAsKey = null
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == BackupDefaultDirHelper.REQUEST_CODE_STORAGE_PERMISSION) {
            resumePendingStorageAction()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == BackupDefaultDirHelper.REQUEST_CODE_STORAGE_PERMISSION) {
            resumePendingStorageAction()
        }
    }

    private fun resumePendingStorageAction() {
        val action = pendingStorageAction.also { pendingStorageAction = null }
        if (!BackupDefaultDirHelper.hasStoragePermission(this)) {
            Utils.toast(this, getString(R.string.backup_permission_denied))
            return
        }
        when (action) {
            PendingStorageAction.BACKUP -> performBackupToDefaultDir()
            PendingStorageAction.RESTORE -> dialogs.showPrivateBackupBrowser()
            null -> binder.updateBackupModeHint()
        }
    }

    internal fun ensureBackupPasswordReady(onReady: () -> Unit) {
        if (hasUsableBackupPasswordKey(applicationContext)) {
            onReady()
            return
        }
        dialogs.promptBackupPasswordSetup(
            persistForDirectBackup = true,
            onPasswordPersisted = {
                binder.updateBackupProtectionHint()
                webDav.updateAutoBackupStatus()
            }
        ) { material ->
            material.keyBytes.fill(0)
            onReady()
        }
    }

    private fun performBackup(
        uri: Uri,
        passwordKey: BackupPasswordKeyMaterial? = null
    ) {
        val options = binder.collectBackupOptions()
        if (!options.hasAnyModuleSelected()) {
            passwordKey?.keyBytes?.fill(0)
            Utils.toast(this, getString(R.string.select_module))
            return
        }
        crypto.backupToUri(uri, options, passwordKey)
    }

    /** 向唯一、用户可见的根目录位置发布一份不可变加密备份。 */
    private fun performBackupToDefaultDir() {
        if (!BackupDefaultDirHelper.hasStoragePermission(this)) {
            pendingStorageAction = PendingStorageAction.BACKUP
            BackupDefaultDirHelper.requestStoragePermissionIfNeeded(this)
            return
        }
        val dir = try {
            BackupDefaultDirHelper.getDefaultBackupDir(this)
        } catch (error: Exception) {
            Utils.toast(this, rootCauseMessage(error))
            return
        }
        if (!dir.exists() && !dir.mkdirs()) {
            Utils.toast(this, getString(R.string.create_file_failed))
            return
        }

        val options = binder.collectBackupOptions()
        if (!options.hasAnyModuleSelected()) {
            Utils.toast(this, getString(R.string.select_module))
            return
        }

        crypto.backupToDirectory(dir, options, binder.currentBackupModeTag())
    }

    internal fun requestStoragePermissionFor(action: PendingStorageAction) {
        pendingStorageAction = action
        BackupDefaultDirHelper.requestStoragePermissionIfNeeded(this)
    }

    internal fun openExternalBackupPicker(intent: Intent) {
        openDocumentLauncher.launch(intent)
    }

    internal suspend fun showRestoreDialogFromFile(sourceFile: File) {
        dialogs.showRestoreDialogFromFile(sourceFile)
    }

    internal fun showDateRangeCleanupDialog() {
        dialogs.showDateRangeCleanupDialog()
    }

    internal fun showBookCleanupDialog() {
        dialogs.showBookCleanupDialog()
    }

    internal fun showCleanupAllDialog() {
        dialogs.showCleanupAllDialog()
    }

    internal fun repairMissingCsvAssetBindings() {
        csv.repairMissingCsvAssetBindings()
    }

    internal fun finishIfQuickOneShot() {
        if (isQuickOneShot()) finish()
    }

    internal fun finishIfCsvQuickOneShot() {
        if (intent?.getStringExtra(EXTRA_OPEN_SECTION) == SECTION_CSV && isQuickOneShot()) finish()
    }

    private fun handleOpenSectionIntent() {
        when (intent?.getStringExtra(EXTRA_OPEN_SECTION)) {
            SECTION_DO_BACKUP -> {
                findViewById<MaterialButton>(R.id.btn_do_backup).performClick()
            }
            SECTION_RESTORE -> {
                findViewById<View>(R.id.btn_do_restore).performClick()
            }
            SECTION_SAVE_AS -> {
                findViewById<MaterialButton>(R.id.btn_backup_save_as).performClick()
            }
            SECTION_CSV -> {
                if (isQuickOneShot()) {
                    findViewById<MaterialButton>(R.id.btn_import_csv).performClick()
                } else {
                    dialogs.showCsvQuickActionDialog()
                }
            }
            SECTION_CLOUD -> scrollToSection(R.id.card_cloud_backup)
        }
    }

    private fun isQuickOneShot(): Boolean =
        intent?.getBooleanExtra(EXTRA_QUICK_ONESHOT, false) == true

    private fun scrollToSection(sectionId: Int) {
        val scroll = findViewById<ScrollView>(R.id.backup_scroll)
        val target = findViewById<View>(sectionId)
        scroll.post { scroll.smoothScrollTo(0, target.top) }
    }
}

data class BackupOptions(
    val backupAssets: Boolean,
    val backupCategories: Boolean,
    val backupBills: Boolean,
    val backupRules: Boolean,
    val backupChatMessages: Boolean,
    val backupChatMedia: Boolean,
    val backupSettingsGeneralBasic: Boolean,
    val backupSettingsGeneralAssets: Boolean,
    val backupSettingsGeneralCloud: Boolean,
    val backupSettingsDisplayEntries: Boolean,
    val backupSettingsDisplayBills: Boolean,
    val backupSettingsDisplayMultiBill: Boolean,
    val backupSettingsAiCore: Boolean,
    val backupSettingsAiChat: Boolean,
    val backupSettingsBooks: Boolean,
    val backupSettingsAdvancedRuntime: Boolean,
    val backupBanners: Boolean
)

data class RestoreOptions(
    val restoreAssets: Boolean,
    val restoreCategories: Boolean,
    val restoreBills: Boolean,
    val restoreRules: Boolean,
    val restoreBudgets: Boolean,
    val restoreRecurringPatterns: Boolean,
    val restoreChatMessages: Boolean,
    val restoreChatMedia: Boolean,
    val restoreSettingsGeneralBasic: Boolean,
    val restoreSettingsGeneralAssets: Boolean,
    val restoreSettingsGeneralCloud: Boolean,
    val restoreSettingsDisplayEntries: Boolean,
    val restoreSettingsDisplayBills: Boolean,
    val restoreSettingsDisplayMultiBill: Boolean,
    val restoreSettingsAiCore: Boolean,
    val restoreSettingsAiChat: Boolean,
    val restoreSettingsBooks: Boolean,
    val restoreSettingsAdvancedRuntime: Boolean,
    val restoreSettingsGeneralLegacy: Boolean,
    val restoreSettingsDisplayLegacy: Boolean,
    val restoreSettingsAdvancedLegacy: Boolean,
    val restoreBanners: Boolean
)
