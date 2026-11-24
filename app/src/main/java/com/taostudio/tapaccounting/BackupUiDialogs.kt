package com.taostudio.tapaccounting

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.net.Uri
import android.text.InputFilter
import android.text.InputType
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.taostudio.tapaccounting.data.backup.BackupArtifactNames
import com.taostudio.tapaccounting.data.backup.BackupAuthenticationException
import com.taostudio.tapaccounting.data.backup.BackupDefaultDirHelper
import com.taostudio.tapaccounting.data.backup.BackupFileFormat
import com.taostudio.tapaccounting.data.backup.BackupFileFormatDetector
import com.taostudio.tapaccounting.data.backup.BackupManager
import com.taostudio.tapaccounting.data.backup.BackupModuleId
import com.taostudio.tapaccounting.data.backup.BackupPasswordCrypto
import com.taostudio.tapaccounting.data.backup.BackupPasswordEnvelope
import com.taostudio.tapaccounting.data.backup.BackupPasswordKdfParameters
import com.taostudio.tapaccounting.data.backup.BackupPasswordKeyMaterial
import com.taostudio.tapaccounting.data.backup.BackupPasswordKeyStore
import com.taostudio.tapaccounting.data.backup.BackupPinCrypto
import com.taostudio.tapaccounting.data.backup.BackupRecoveryCode
import com.taostudio.tapaccounting.data.backup.SharedRecoveryReadiness
import com.taostudio.tapaccounting.data.backup.SharedRestoreDecision
import com.taostudio.tapaccounting.data.backup.SharedRestoreMode
import com.taostudio.tapaccounting.data.backup.decideSharedRestore
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.DatabaseDowngradeHelper
import com.taostudio.tapaccounting.data.sync.SharedMutationHooks
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.dialog.ElegantDatePickerSheet
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.time.format.DateTimeFormatter
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

internal const val MAX_BACKUP_AUTH_ATTEMPTS = 10

/**
 * 备份页的对话框与会话编排：密码/恢复码/PIN 输入、恢复模块清单、私密备份浏览、
 * 清理确认、CSV 快捷入口。
 *
 * 数据写库与加解密委托给 [BackupCryptoExportService]；此处只负责界面与用户确认。
 */
internal class BackupUiDialogs(
    private val activity: BackupActivity,
    private val crypto: BackupCryptoExportService
) {
    private val appContext: Context = activity.applicationContext

    fun checkAndShowDowngradeBackupPrompt() {
        if (!DatabaseDowngradeHelper.hasPendingDowngradeBackup(activity)) return
        val info = DatabaseDowngradeHelper.getLastBackupInfo(activity) ?: return
        val (_, backupVersion) = info
        val canRestore = backupVersion <= AppDatabase.CODE_VERSION
        AlertDialog.Builder(activity)
            .setTitle(R.string.downgrade_backup_detected_title)
            .setMessage(activity.getString(R.string.downgrade_backup_detected_message, backupVersion))
            .apply {
                if (canRestore) {
                    setPositiveButton(R.string.downgrade_restore) { _, _ ->
                        val result = DatabaseDowngradeHelper.restoreFromDowngradeBackup(
                            activity, "TapAccount_database", AppDatabase.CODE_VERSION
                        )
                        if (result.success) {
                            Utils.toast(activity, activity.getString(R.string.downgrade_restore_success))
                        } else {
                            Utils.toast(activity, result.message)
                        }
                    }
                } else {
                    setPositiveButton(R.string.downgrade_restore) { _, _ ->
                        Utils.toast(
                            activity,
                            activity.getString(R.string.downgrade_restore_need_upgrade, backupVersion)
                        )
                    }
                }
            }
            .setNeutralButton(R.string.downgrade_dismiss, null)
            .setNegativeButton(R.string.downgrade_dismiss_forever) { _, _ ->
                DatabaseDowngradeHelper.dismissPendingBackup(activity)
            }
            .setCancelable(false)
            .show()
    }

    fun promptRecoveryCode(
        message: String = activity.getString(R.string.recovery_code_restore_message),
        onCancelled: () -> Unit = {},
        onConfirmed: (BackupRecoveryCode) -> Unit
    ) {
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.input_recovery_code)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            setSingleLine(false)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.recovery_code_title)
            .setMessage(message)
            .setView(input)
            .setPositiveButton(R.string.continue_restore, null)
            .setNegativeButton(R.string.cancel) { _, _ -> onCancelled() }
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = activity,
            widthRatio = 0.95f,
            cancelOnTouchOutside = false,
            useSolidPanelBackground = true
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val canonical = input.text?.toString().orEmpty().trim().uppercase(Locale.US)
            val code = runCatching { BackupRecoveryCode.parse(canonical) }.getOrNull()
            if (code == null) {
                input.error = activity.getString(R.string.recovery_code_invalid)
            } else {
                dialog.dismiss()
                onConfirmed(code)
            }
        }
    }

    /** Direct backups remember a derived key; Save As keeps its independently derived key in memory. */
    fun promptBackupPasswordSetup(
        persistForDirectBackup: Boolean,
        onPasswordPersisted: () -> Unit = {},
        onReady: (BackupPasswordKeyMaterial) -> Unit
    ) {
        val density = activity.resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val first = EditText(activity).apply {
            hint = activity.getString(R.string.backup_password_input_hint)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(BackupPasswordCrypto.MAX_PIN_DIGITS))
        }
        val confirmation = EditText(activity).apply {
            hint = activity.getString(R.string.backup_password_confirm_hint)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(BackupPasswordCrypto.MAX_PIN_DIGITS))
        }
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), 0)
            addView(first, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            addView(confirmation, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(
                if (persistForDirectBackup) {
                    R.string.backup_password_setup_title
                } else {
                    R.string.backup_save_as_password_title
                }
            )
            .setMessage(
                if (persistForDirectBackup) {
                    R.string.backup_password_setup_message
                } else {
                    R.string.backup_save_as_password_message
                }
            )
            .setView(content)
            .setPositiveButton(R.string.confirm, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = activity,
            widthRatio = 0.92f,
            cancelOnTouchOutside = false,
            useSolidPanelBackground = true
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { button ->
            val pin = first.text?.toString().orEmpty().trim()
            val repeated = confirmation.text?.toString().orEmpty().trim()
            if (runCatching { BackupPasswordCrypto.requireValidPin(pin) }.isFailure) {
                first.error = activity.getString(R.string.backup_password_invalid)
                return@setOnClickListener
            }
            if (pin != repeated) {
                confirmation.error = activity.getString(R.string.backup_password_mismatch)
                return@setOnClickListener
            }
            button.isEnabled = false
            activity.lifecycleScope.launch(Dispatchers.Default) {
                val result = runCatching {
                    if (persistForDirectBackup) {
                        BackupPasswordKeyStore.configure(appContext, pin)
                    } else {
                        BackupPasswordCrypto.create(pin)
                    }
                }
                withContext(Dispatchers.Main) {
                    button.isEnabled = true
                    result.fold(
                        onSuccess = { material ->
                            dialog.dismiss()
                            if (persistForDirectBackup) {
                                onPasswordPersisted()
                                Utils.toast(activity, activity.getString(R.string.backup_password_saved))
                            }
                            onReady(material)
                        },
                        onFailure = { error ->
                            Log.e("BackupActivity", "保存备份密码失败", error)
                            Utils.toast(activity, rootCauseMessage(error))
                        }
                    )
                }
            }
        }
    }

    fun promptBackupPasswordForRestore(
        onCancelled: () -> Unit,
        onConfirmed: (String) -> Unit
    ) {
        val input = EditText(activity).apply {
            hint = activity.getString(R.string.backup_password_input_hint)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(BackupPasswordCrypto.MAX_PIN_DIGITS))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.backup_password_restore_title)
            .setMessage(R.string.backup_password_restore_message)
            .setView(input)
            .setPositiveButton(R.string.continue_restore, null)
            .setNegativeButton(R.string.cancel) { _, _ -> onCancelled() }
            .create()
        dialog.setOnCancelListener { onCancelled() }
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = activity,
            widthRatio = 0.9f,
            cancelOnTouchOutside = false,
            useSolidPanelBackground = true
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val pin = input.text?.toString().orEmpty().trim()
            if (runCatching { BackupPasswordCrypto.requireValidPin(pin) }.isFailure) {
                input.error = activity.getString(R.string.backup_password_invalid)
            } else {
                dialog.setOnCancelListener(null)
                dialog.dismiss()
                onConfirmed(pin)
            }
        }
    }

    /** Lists the canonical backup directory; external Save As files remain available separately. */
    fun showPrivateBackupBrowser() {
        if (!BackupDefaultDirHelper.hasStoragePermission(activity)) {
            activity.requestStoragePermissionFor(BackupActivity.PendingStorageAction.RESTORE)
            return
        }
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val directory = runCatching { BackupDefaultDirHelper.getDefaultBackupDir(appContext) }
                .getOrNull()
            val files = directory
                ?.also { if (!it.exists()) it.mkdirs() }
                ?.listFiles()
                .orEmpty()
                .asSequence()
                .filter(File::isFile)
                .filter { BackupFileFormatDetector.detect(it) != BackupFileFormat.UNKNOWN }
                .sortedByDescending(File::lastModified)
                .toList()
            withContext(Dispatchers.Main) {
                if (files.isEmpty()) {
                    val dialog = AlertDialog.Builder(activity)
                        .setTitle(R.string.private_backup_browser_title)
                        .setMessage(R.string.private_backup_browser_empty)
                        .setPositiveButton(R.string.choose_other_backup) { _, _ ->
                            launchExternalBackupPicker()
                        }
                        .setNegativeButton(R.string.cancel) { _, _ ->
                            activity.finishIfQuickOneShot()
                        }
                        .create()
                    OverlayDialogs.showPageCenterDialog(
                        dialog = dialog,
                        ctx = activity,
                        widthRatio = 0.92f,
                        cancelOnTouchOutside = false,
                        useSolidPanelBackground = true
                    )
                } else {
                    showPrivateBackupList(files)
                }
            }
        }
    }

    private fun showPrivateBackupList(files: List<File>) {
        val content = LayoutInflater.from(activity).inflate(R.layout.dialog_private_backup_browser, null)
        val container = content.findViewById<LinearLayout>(R.id.backup_entry_container)
        val scroll = content.findViewById<ScrollView>(R.id.backup_entry_scroll)
        content.findViewById<TextView>(R.id.tv_private_backup_count).text =
            activity.getString(R.string.private_backup_count_fmt, files.size)

        val dialog = AlertDialog.Builder(activity)
            .setView(content)
            .setPositiveButton(R.string.choose_other_backup) { _, _ -> launchExternalBackupPicker() }
            .setNegativeButton(R.string.cancel) { _, _ ->
                activity.finishIfQuickOneShot()
            }
            .create()

        val timeFormat = DateTimeFormatter.ofPattern("yyyy年M月d日 HH:mm", Locale.getDefault())
        val legacyTimeFormat = SimpleDateFormat("yyyy年M月d日 HH:mm", Locale.getDefault())
        files.forEachIndexed { index, file ->
            val parsed = BackupArtifactNames.parse(file.name)
            val row = LayoutInflater.from(activity).inflate(
                R.layout.item_private_backup_entry,
                container,
                false
            )
            val mode = parsed?.mode.orEmpty()
            val modeLabel = when (mode) {
                "full" -> activity.getString(R.string.backup_full)
                "custom" -> activity.getString(R.string.backup_custom)
                "lite" -> activity.getString(R.string.backup_lite)
                else -> activity.getString(R.string.private_backup_legacy)
            }
            val (iconBackground, iconTint) = when (mode) {
                "full" -> activity.getColor(R.color.income_soft) to activity.getColor(R.color.income_color)
                "custom" -> activity.getColor(R.color.ai_accent_soft) to activity.getColor(R.color.ai_accent)
                "lite" -> activity.getColor(R.color.surface_slot) to activity.getColor(R.color.text_primary)
                else -> activity.getColor(R.color.surface_slot) to activity.getColor(R.color.text_secondary)
            }
            row.findViewById<MaterialCardView>(R.id.card_backup_type_icon)
                .setCardBackgroundColor(iconBackground)
            row.findViewById<ImageView>(R.id.iv_backup_type).imageTintList =
                ColorStateList.valueOf(iconTint)
            row.findViewById<TextView>(R.id.tv_backup_entry_mode).text =
                activity.getString(R.string.private_backup_mode_fmt, modeLabel)
            row.findViewById<TextView>(R.id.tv_backup_entry_latest).visibility =
                if (index == 0) View.VISIBLE else View.GONE
            row.findViewById<TextView>(R.id.tv_backup_entry_time).text =
                parsed?.createdAt?.format(timeFormat)
                    ?: legacyTimeFormat.format(Date(file.lastModified()))

            val deviceName = parsed?.deviceName
                ?.replace('_', ' ')
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: activity.getString(R.string.private_backup_unknown_device)
            row.findViewById<TextView>(R.id.tv_backup_entry_meta).text = activity.getString(
                R.string.private_backup_device_size_fmt,
                deviceName,
                formatBackupFileSize(file.length())
            )
            row.findViewById<TextView>(R.id.tv_backup_entry_filename).text = file.name
            row.setOnClickListener {
                dialog.dismiss()
                stagePrivateBackupForRestore(file)
            }
            container.addView(row)
        }

        if (files.size > 3) {
            scroll.layoutParams = scroll.layoutParams.apply {
                height = (360 * activity.resources.displayMetrics.density).toInt()
                    .coerceAtMost((activity.resources.displayMetrics.heightPixels * 0.48f).toInt())
            }
        }
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = activity,
            widthRatio = 0.94f,
            cancelOnTouchOutside = false,
            useSolidPanelBackground = true
        )
    }

    fun launchExternalBackupPicker() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        activity.openExternalBackupPicker(intent)
    }

    /** Restore preparation deletes its staged source, so never pass the durable private copy. */
    private fun stagePrivateBackupForRestore(backupFile: File) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val stagedSource = File(appContext.cacheDir, "restore_source_${UUID.randomUUID()}.bak")
            try {
                backupFile.inputStream().buffered().use { input ->
                    FileOutputStream(stagedSource).buffered().use(input::copyTo)
                }
                showRestoreDialogFromFile(stagedSource)
            } catch (error: Exception) {
                stagedSource.delete()
                Log.e("BackupActivity", "读取本地备份失败", error)
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.file_corrupted))
                    }
                }
            }
        }
    }

    fun showRestoreDialog(uri: Uri) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            var sourceFile: File? = null
            try {
                val stagedSource = File(appContext.cacheDir, "restore_source_${UUID.randomUUID()}.bak")
                sourceFile = stagedSource
                val input = appContext.contentResolver.openInputStream(uri)
                    ?: throw java.io.IOException("无法读取备份文件")
                input.use { source -> FileOutputStream(stagedSource).use { source.copyTo(it) } }
                showRestoreDialogFromFile(stagedSource)
            } catch (e: Exception) {
                sourceFile?.delete()
                Log.e("BackupActivity", "解析备份文件失败", e)
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.file_corrupted))
                    }
                }
            }
        }
    }

    suspend fun showRestoreDialogFromFile(sourceFile: File) {
        when (BackupFileFormatDetector.detect(sourceFile)) {
            BackupFileFormat.ZIP -> {
                val payload = File(appContext.cacheDir, "restore_payload_${System.currentTimeMillis()}.zip")
                val prepared = crypto.snapshotService.prepareForRestore(sourceFile, payload)
                if (prepared.payloadFile != sourceFile) sourceFile.delete()
                showRestoreModules(prepared.payloadFile, allowSharedReconnect = false)
            }

            BackupFileFormat.V2_ENCRYPTED -> {
                withContext(Dispatchers.Main) {
                    promptRecoveryCodeWithAttempts(sourceFile)
                }
            }

            BackupFileFormat.V3_PASSWORD -> {
                val parameters = BackupPasswordEnvelope.readKdfParameters(sourceFile)
                val storedKey = runCatching { BackupPasswordKeyStore.load(appContext) }
                    .getOrNull()
                    ?.takeIf { sameKdfParameters(it.parameters, parameters) }
                if (storedKey != null) {
                    val opened = try {
                        tryPreparePasswordRestore(sourceFile, storedKey, rememberKey = false)
                    } finally {
                        storedKey.keyBytes.fill(0)
                    }
                    if (opened) return
                }
                requestPasswordRestore(
                    sourceFile = sourceFile,
                    parameters = parameters,
                    rememberKey = !hasUsableBackupPasswordKey(appContext)
                )
            }

            BackupFileFormat.UNKNOWN -> throw com.taostudio.tapaccounting.data.backup.BackupFormatException(
                "文件不是受支持的备份格式"
            )
        }
    }

    private suspend fun tryPrepareEncryptedRestore(
        sourceFile: File,
        recoveryCode: BackupRecoveryCode
    ): Boolean {
        val payload = File(appContext.cacheDir, "restore_payload_${System.currentTimeMillis()}_${UUID.randomUUID()}.zip")
        return try {
            val prepared = crypto.snapshotService.prepareForRestore(sourceFile, payload, recoveryCode)
            sourceFile.delete()
            showRestoreModules(
                prepared.payloadFile,
                allowSharedReconnect = true
            )
            true
        } catch (_: BackupAuthenticationException) {
            payload.delete()
            false
        } catch (e: Exception) {
            payload.delete()
            sourceFile.delete()
            Log.e("BackupActivity", "校验备份归档失败", e)
            withContext(Dispatchers.Main) {
                activity.runOnUiIfAlive {
                    Utils.toast(activity, activity.getString(R.string.file_corrupted))
                }
            }
            true
        }
    }

    private fun requestPasswordRestore(
        sourceFile: File,
        parameters: BackupPasswordKdfParameters,
        rememberKey: Boolean,
        attemptsRemaining: Int = MAX_BACKUP_AUTH_ATTEMPTS
    ) {
        activity.lifecycleScope.launch(Dispatchers.Main) {
            promptBackupPasswordForRestore(
                onCancelled = { sourceFile.delete() },
                onConfirmed = { pin ->
                    activity.lifecycleScope.launch(Dispatchers.IO) {
                        val keyBytes = try {
                            BackupPasswordCrypto.derive(pin, parameters)
                        } catch (error: Exception) {
                            Log.e("BackupActivity", "派生备份密钥失败", error)
                            withContext(Dispatchers.Main) {
                                activity.runOnUiIfAlive {
                                    Utils.toast(activity, rootCauseMessage(error))
                                }
                            }
                            sourceFile.delete()
                            return@launch
                        }
                        val material = BackupPasswordKeyMaterial(keyBytes, parameters)
                        val opened = try {
                            tryPreparePasswordRestore(sourceFile, material, rememberKey)
                        } finally {
                            keyBytes.fill(0)
                        }
                        if (!opened) {
                            withContext(Dispatchers.Main) {
                                activity.runOnUiIfAlive {
                                    if (attemptsRemaining <= 1) {
                                        Utils.toast(activity, activity.getString(R.string.auth_too_many_attempts))
                                        sourceFile.delete()
                                    } else {
                                        Utils.toast(activity, activity.getString(R.string.backup_password_wrong))
                                        requestPasswordRestore(sourceFile, parameters, rememberKey, attemptsRemaining - 1)
                                    }
                                }
                            }
                        }
                    }
                }
            )
        }
    }

    private fun promptRecoveryCodeWithAttempts(
        sourceFile: File,
        attemptsRemaining: Int = MAX_BACKUP_AUTH_ATTEMPTS
    ) {
        promptRecoveryCode(onCancelled = { sourceFile.delete() }) { enteredCode ->
            activity.lifecycleScope.launch(Dispatchers.IO) {
                if (!tryPrepareEncryptedRestore(sourceFile, enteredCode)) {
                    withContext(Dispatchers.Main) {
                        activity.runOnUiIfAlive {
                            if (attemptsRemaining <= 1) {
                                Utils.toast(activity, activity.getString(R.string.auth_too_many_attempts))
                                sourceFile.delete()
                            } else {
                                Utils.toast(activity, activity.getString(R.string.recovery_code_wrong))
                                promptRecoveryCodeWithAttempts(sourceFile, attemptsRemaining - 1)
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun tryPreparePasswordRestore(
        sourceFile: File,
        material: BackupPasswordKeyMaterial,
        rememberKey: Boolean
    ): Boolean {
        val payload = File(appContext.cacheDir, "restore_payload_${System.currentTimeMillis()}_${UUID.randomUUID()}.zip")
        return try {
            val prepared = crypto.snapshotService.prepareForRestore(
                sourceFile = sourceFile,
                clearPayloadFile = payload,
                passwordKey = material.keyBytes
            )
            if (rememberKey) {
                runCatching { BackupPasswordKeyStore.store(appContext, material) }
                    .onFailure { Log.w("BackupActivity", "备份已解密，但无法在本机记住密钥", it) }
            }
            sourceFile.delete()
            showRestoreModules(prepared.payloadFile, allowSharedReconnect = true)
            true
        } catch (_: BackupAuthenticationException) {
            payload.delete()
            false
        } catch (error: Exception) {
            payload.delete()
            sourceFile.delete()
            Log.e("BackupActivity", "校验密码加密备份失败", error)
            withContext(Dispatchers.Main) {
                activity.runOnUiIfAlive {
                    Utils.toast(activity, activity.getString(R.string.file_corrupted))
                }
            }
            true
        }
    }

    private suspend fun showRestoreModules(
        tempFile: File,
        allowSharedReconnect: Boolean
    ) {
        val dataMap = BackupManager.restore(tempFile)
        val hasBanners = BackupManager.hasBanners(tempFile)
        val hasChatMedia = BackupManager.hasChatMedia(tempFile)
        val settingsNeedsPin = dataMap["settings_ai_core"]
            ?.let { runCatching { BackupPinCrypto.hasEncryptedApi(parseSettingsRoot(it)) }.getOrDefault(false) }
            ?: false
        // Read once on IO: the dialog itself only runs on the main thread.
        val deviceSharedLedgerUuids = AppDatabase.getDatabase(appContext).sharedLedgerDao().getAll()
            .mapTo(hashSetOf()) { it.uuid }

        withContext(Dispatchers.Main) {
            val view = LayoutInflater.from(activity).inflate(R.layout.dialog_restore_modules, null)
            val moduleViews = mapOf(
                "assets" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_assets),
                "categories" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_categories),
                "bills" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_bills),
                "rules" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_rules),
                "budgets" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_budgets),
                "recurring_patterns" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_recurring_patterns),
                "chat_messages" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_chat_messages),
                "chat_media" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_chat_media),
                "settings_general_basic" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_general_basic),
                "settings_general_assets" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_general_assets),
                "settings_general_cloud" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_general_cloud),
                "settings_display_entries" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_display_entries),
                "settings_display_bills" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_display_bills),
                "settings_display_multibill" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_display_multibill),
                "settings_ai_core" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_ai_core),
                "settings_ai_chat" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_ai_chat),
                "settings_books" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_books),
                "settings_advanced_runtime" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_advanced_runtime),
                "settings_general" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_general_legacy),
                "settings_display" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_display_legacy),
                "settings_advanced" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_settings_advanced_legacy),
                "banners" to view.findViewById<MaterialCheckBox>(R.id.cb_restore_banners)
            )
            val aiCoreHint = view.findViewById<TextView>(R.id.tv_restore_settings_ai_core_hint)
            val rgRestoreMode = view.findViewById<RadioGroup>(R.id.rg_restore_mode)
            val sharedGroup = view.findViewById<LinearLayout>(R.id.group_restore_shared)
            val sharedMessage = view.findViewById<TextView>(R.id.tv_restore_shared_message)
            val sharedRadios = view.findViewById<RadioGroup>(R.id.rg_restore_shared)
            val rbSharedReconnect = view.findViewById<RadioButton>(R.id.rb_shared_reconnect)
            val rbSharedLocal = view.findViewById<RadioButton>(R.id.rb_shared_local)
            val details = view.findViewById<LinearLayout>(R.id.group_restore_details)
            val adjust = view.findViewById<TextView>(R.id.btn_restore_adjust)
            adjust.setOnClickListener {
                val open = details.visibility != View.VISIBLE
                details.visibility = if (open) View.VISIBLE else View.GONE
                adjust.setText(if (open) R.string.restore_adjust_content_hide else R.string.restore_adjust_content)
            }

            var hasModules = false
            moduleViews.forEach { (key, checkBox) ->
                val present = when (key) {
                    "chat_media" -> hasChatMedia
                    "banners" -> hasBanners
                    else -> dataMap.containsKey(key)
                }
                checkBox.visibility = if (present) View.VISIBLE else View.GONE
                checkBox.isChecked = false
                hasModules = hasModules || present
            }
            val selectAll = view.findViewById<MaterialCheckBox>(R.id.cb_restore_select_all)
            var syncingSelectAll = false
            fun visibleModules() = moduleViews.values.filter { it.visibility == View.VISIBLE }
            fun syncSelectAllCheck() {
                if (syncingSelectAll) return
                val visible = visibleModules()
                val allOn = visible.isNotEmpty() && visible.all { it.isChecked }
                if (selectAll.isChecked == allOn) return
                syncingSelectAll = true
                selectAll.isChecked = allOn
                syncingSelectAll = false
            }
            class RestorePlan(
                val isMerge: Boolean,
                val options: RestoreOptions,
                val requested: RestoreOptions,
                val decision: SharedRestoreDecision,
                val reconnectsOnThisDevice: Boolean
            )

            fun currentPlan(): RestorePlan {
                val isMerge = rgRestoreMode.checkedRadioButtonId == R.id.rb_restore_merge
                var options = RestoreOptions(
                    restoreAssets = moduleViews.getValue("assets").isChecked,
                    restoreCategories = moduleViews.getValue("categories").isChecked,
                    restoreBills = moduleViews.getValue("bills").isChecked,
                    restoreRules = moduleViews.getValue("rules").isChecked,
                    restoreBudgets = moduleViews.getValue("budgets").isChecked,
                    restoreRecurringPatterns = moduleViews.getValue("recurring_patterns").isChecked,
                    restoreChatMessages = moduleViews.getValue("chat_messages").isChecked,
                    restoreChatMedia = moduleViews.getValue("chat_media").isChecked,
                    restoreSettingsGeneralBasic = moduleViews.getValue("settings_general_basic").isChecked,
                    restoreSettingsGeneralAssets = moduleViews.getValue("settings_general_assets").isChecked,
                    restoreSettingsGeneralCloud = moduleViews.getValue("settings_general_cloud").isChecked,
                    restoreSettingsDisplayEntries = moduleViews.getValue("settings_display_entries").isChecked,
                    restoreSettingsDisplayBills = moduleViews.getValue("settings_display_bills").isChecked,
                    restoreSettingsDisplayMultiBill = moduleViews.getValue("settings_display_multibill").isChecked,
                    restoreSettingsAiCore = moduleViews.getValue("settings_ai_core").isChecked,
                    restoreSettingsAiChat = moduleViews.getValue("settings_ai_chat").isChecked,
                    restoreSettingsBooks = moduleViews.getValue("settings_books").isChecked,
                    restoreSettingsAdvancedRuntime = moduleViews.getValue("settings_advanced_runtime").isChecked,
                    restoreSettingsGeneralLegacy = moduleViews.getValue("settings_general").isChecked,
                    restoreSettingsDisplayLegacy = moduleViews.getValue("settings_display").isChecked,
                    restoreSettingsAdvancedLegacy = moduleViews.getValue("settings_advanced").isChecked,
                    restoreBanners = moduleViews.getValue("banners").isChecked
                )
                val requested = options
                if (!isMerge && (options.restoreBills || options.restoreChatMessages)) {
                    options = options.copy(restoreBills = true, restoreChatMessages = true)
                }
                val writesSharedEntities = options.restoreBills || options.restoreBudgets
                val backupReadiness = if (writesSharedEntities && allowSharedReconnect) {
                    inspectSharedRecoveryReadiness(dataMap)
                } else {
                    SharedRecoveryReadiness.NOT_PRESENT
                }
                val backupUuids = backupLedgerUuids(dataMap)
                val reconnectsOnThisDevice = backupReadiness == SharedRecoveryReadiness.READY &&
                    deviceSharedLedgerUuids.isNotEmpty() &&
                    backupUuids.isNotEmpty() &&
                    backupUuids.all { it in deviceSharedLedgerUuids }
                return RestorePlan(
                    isMerge = isMerge,
                    options = options,
                    requested = requested,
                    decision = decideSharedRestore(
                        writesSharedEntities = writesSharedEntities,
                        backupReadiness = backupReadiness,
                        deviceHasActiveLedger = deviceSharedLedgerUuids.isNotEmpty(),
                        backupLedgersAlreadyOnDevice = reconnectsOnThisDevice
                    ),
                    reconnectsOnThisDevice = reconnectsOnThisDevice
                )
            }

            var sharedChoiceReady = false
            fun refreshSharedSection() {
                val plan = currentPlan()
                when (plan.decision) {
                    SharedRestoreDecision.LOCAL_COPY -> sharedGroup.visibility = View.GONE
                    SharedRestoreDecision.ASK_SHARED_MODE -> {
                        sharedGroup.visibility = View.VISIBLE
                        sharedRadios.visibility = View.VISIBLE
                        if (plan.reconnectsOnThisDevice) {
                            sharedMessage.setText(R.string.shared_restore_message_same_device)
                            rbSharedReconnect.setText(R.string.shared_restore_reconnect_same_device)
                            rbSharedLocal.visibility = View.GONE
                            sharedRadios.check(R.id.rb_shared_reconnect)
                        } else {
                            sharedMessage.setText(R.string.shared_restore_message)
                            rbSharedReconnect.setText(R.string.shared_restore_reconnect)
                            rbSharedLocal.visibility = View.VISIBLE
                            if (!sharedChoiceReady) {
                                sharedRadios.check(R.id.rb_shared_reconnect)
                                sharedChoiceReady = true
                            }
                        }
                    }
                    SharedRestoreDecision.ASK_INCOMPLETE_IDENTITY -> {
                        sharedGroup.visibility = View.VISIBLE
                        sharedRadios.visibility = View.GONE
                        sharedMessage.setText(R.string.shared_restore_incomplete_message)
                    }
                    SharedRestoreDecision.BLOCKED_BY_ACTIVE_LEDGER -> {
                        sharedGroup.visibility = View.VISIBLE
                        sharedRadios.visibility = View.GONE
                        sharedMessage.setText(R.string.shared_restore_blocked_message)
                    }
                }
            }
            fun onModuleChanged() {
                syncSelectAllCheck()
                refreshSharedSection()
            }

            if (dataMap.containsKey(BackupModuleId.INVESTMENT_LOTS) &&
                moduleViews.getValue("assets").visibility == View.VISIBLE
            ) {
                val assets = moduleViews.getValue("assets")
                val bills = moduleViews.getValue("bills")
                bills.setOnCheckedChangeListener { _, checked ->
                    if (checked) assets.isChecked = true
                    onModuleChanged()
                }
                assets.setOnCheckedChangeListener { _, checked ->
                    if (!checked && bills.isChecked) bills.isChecked = false
                    onModuleChanged()
                }
            } else {
                moduleViews.getValue("bills").setOnCheckedChangeListener { _, _ -> onModuleChanged() }
            }
            moduleViews.getValue("budgets").setOnCheckedChangeListener { _, _ -> onModuleChanged() }
            moduleViews.getValue("chat_messages").setOnCheckedChangeListener { _, _ -> onModuleChanged() }
            val watched = mutableSetOf(
                moduleViews.getValue("bills"),
                moduleViews.getValue("budgets"),
                moduleViews.getValue("chat_messages")
            )
            if (dataMap.containsKey(BackupModuleId.INVESTMENT_LOTS) &&
                moduleViews.getValue("assets").visibility == View.VISIBLE
            ) {
                watched += moduleViews.getValue("assets")
            }
            moduleViews.values.forEach { box ->
                if (box.visibility == View.VISIBLE && box !in watched) {
                    box.setOnCheckedChangeListener { _, _ -> onModuleChanged() }
                }
            }
            selectAll.setOnCheckedChangeListener { _, checked ->
                if (syncingSelectAll) return@setOnCheckedChangeListener
                syncingSelectAll = true
                visibleModules().forEach { box ->
                    if (box.isChecked != checked) box.isChecked = checked
                }
                syncingSelectAll = false
                refreshSharedSection()
            }
            rgRestoreMode.setOnCheckedChangeListener { _, _ -> refreshSharedSection() }
            refreshSharedSection()
            aiCoreHint.visibility = moduleViews.getValue("settings_ai_core").visibility

            val groupCore = view.findViewById<LinearLayout>(R.id.group_restore_core)
            val groupChat = view.findViewById<LinearLayout>(R.id.group_restore_chat)
            val groupSettings = view.findViewById<LinearLayout>(R.id.group_restore_settings)
            groupCore.visibility = visibleIfAny(
                moduleViews.getValue("assets"),
                moduleViews.getValue("categories"),
                moduleViews.getValue("bills"),
                moduleViews.getValue("rules"),
                moduleViews.getValue("budgets"),
                moduleViews.getValue("recurring_patterns"),
                moduleViews.getValue("banners")
            )
            groupChat.visibility = visibleIfAny(
                moduleViews.getValue("chat_messages"),
                moduleViews.getValue("chat_media")
            )
            groupSettings.visibility = visibleIfAny(
                moduleViews.getValue("settings_general_basic"),
                moduleViews.getValue("settings_general_assets"),
                moduleViews.getValue("settings_general_cloud"),
                moduleViews.getValue("settings_display_entries"),
                moduleViews.getValue("settings_display_bills"),
                moduleViews.getValue("settings_display_multibill"),
                moduleViews.getValue("settings_general"),
                moduleViews.getValue("settings_display"),
                moduleViews.getValue("settings_ai_core"),
                moduleViews.getValue("settings_ai_chat"),
                moduleViews.getValue("settings_books"),
                moduleViews.getValue("settings_advanced_runtime"),
                moduleViews.getValue("settings_advanced")
            )

            if (!hasModules) {
                tempFile.delete()
                Utils.toast(activity, activity.getString(R.string.no_restorable_module))
                return@withContext
            }

            val dialog = AlertDialog.Builder(activity)
                .setView(view)
                .setPositiveButton(R.string.start_restore, null)
                .setNegativeButton(R.string.cancel) { _, _ -> tempFile.delete() }
                .create()
            dialog.setOnShowListener {
                // 限制内容滚动区最大高度并应用底部导航栏留白，避免按钮贴底或最后一项被裁切
                val scrollModules = view.findViewById<View>(R.id.scroll_restore_modules)
                val maxScrollHeight = (activity.resources.displayMetrics.heightPixels * 0.58f).toInt()
                scrollModules?.post {
                    if (scrollModules.height > maxScrollHeight) {
                        scrollModules.layoutParams = scrollModules.layoutParams.apply {
                            height = maxScrollHeight
                        }
                    }
                }
                dialog.window?.decorView?.let { decor ->
                    EdgeToEdgeInsets.applyBottomNavPadding(decor)
                }
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                    val plan = currentPlan()
                    if (!plan.requested.hasAnySelection()) {
                        Utils.toast(activity, activity.getString(R.string.restore_pick_one))
                        return@setOnClickListener
                    }
                    fun execute(
                        restoreOptions: RestoreOptions,
                        sharedMode: SharedRestoreMode,
                        reconnectsOnThisDevice: Boolean
                    ) {
                        val action: (String?) -> Unit = { legacyPin ->
                            if (plan.isMerge) {
                                crypto.mergeRestoreData(
                                    dataMap, restoreOptions, tempFile, legacyPin, sharedMode,
                                    reconnectsOnThisDevice
                                )
                            } else {
                                crypto.restoreData(
                                    dataMap, restoreOptions, tempFile, legacyPin, sharedMode,
                                    reconnectsOnThisDevice
                                )
                            }
                        }
                        if (restoreOptions.restoreSettingsAiCore && settingsNeedsPin) {
                            promptPinForRestore(onCancelled = { tempFile.delete() }, onPinConfirmed = action)
                        } else {
                            action(null)
                        }
                    }
                    when (plan.decision) {
                        SharedRestoreDecision.LOCAL_COPY,
                        SharedRestoreDecision.ASK_INCOMPLETE_IDENTITY -> {
                            dialog.dismiss()
                            execute(plan.options, SharedRestoreMode.LOCAL_COPY, reconnectsOnThisDevice = false)
                        }
                        SharedRestoreDecision.ASK_SHARED_MODE -> {
                            val reconnect = plan.reconnectsOnThisDevice ||
                                sharedRadios.checkedRadioButtonId != R.id.rb_shared_local
                            dialog.dismiss()
                            execute(
                                plan.options,
                                if (reconnect) SharedRestoreMode.RECONNECT else SharedRestoreMode.LOCAL_COPY,
                                reconnectsOnThisDevice = plan.reconnectsOnThisDevice && reconnect
                            )
                        }
                        SharedRestoreDecision.BLOCKED_BY_ACTIVE_LEDGER -> {
                            val localOnly = plan.requested.localModulesOnly()
                            if (!localOnly.hasAnySelection()) {
                                Utils.toast(
                                    activity,
                                    activity.getString(R.string.shared_restore_blocked_nothing_local)
                                )
                                return@setOnClickListener
                            }
                            dialog.dismiss()
                            execute(localOnly, SharedRestoreMode.LOCAL_COPY, reconnectsOnThisDevice = false)
                        }
                    }
                }
            }
            dialog.setOnCancelListener { tempFile.delete() }
            OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, widthRatio = 0.92f, cancelOnTouchOutside = true, useSolidPanelBackground = true)
        }
    }

    fun promptPinForRestore(
        onCancelled: () -> Unit = {},
        attemptsRemaining: Int = MAX_BACKUP_AUTH_ATTEMPTS,
        onPinConfirmed: (String) -> Unit
    ) {
        val etPin = EditText(activity).apply {
            hint = activity.getString(R.string.input_backup_pin)
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(BackupPinCrypto.MAX_PIN_DIGITS))
        }
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.input_backup_pin)
            .setMessage(activity.getString(R.string.backup_pin_verify_prompt))
            .setView(etPin)
            .setPositiveButton(R.string.continue_restore) { _, _ ->
                val pin = etPin.text?.toString().orEmpty().trim()
                if (!pin.matches(Regex("^\\d{${BackupPinCrypto.LEGACY_MIN_PIN_DIGITS},${BackupPinCrypto.MAX_PIN_DIGITS}}$"))) {
                    Utils.toast(activity, activity.getString(R.string.pin_must_be_digits))
                } else {
                    onPinConfirmed(pin)
                }
            }
            .setNegativeButton(R.string.cancel) { _, _ -> onCancelled() }
            .create()
        dialog.setOnCancelListener { onCancelled() }
        OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, widthRatio = 0.9f, cancelOnTouchOutside = true, useSolidPanelBackground = true)
    }

    // ── Cleanup bills ──────────────────────────────────────────────

    fun showDateRangeCleanupDialog() {
        val cal = Calendar.getInstance()
        val endDate = cal.timeInMillis
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val startDate = cal.timeInMillis

        showDatePicker(startDate, true) { startMs ->
            showDatePicker(endDate, false) { endMs ->
                if (endMs < startMs) {
                    Utils.toast(activity, activity.getString(R.string.invalid_date_range))
                    return@showDatePicker
                }
                val endOfDay = endMs + 86400000L - 1
                activity.lifecycleScope.launch(Dispatchers.IO) {
                    val db = AppDatabase.getDatabase(appContext)
                    val count = db.billDao().countBillsBetweenTimes(startMs, endOfDay)
                    val sum = db.billDao().sumAmountBetweenTimes(startMs, endOfDay)
                    withContext(Dispatchers.Main) {
                        activity.runOnUiIfAlive {
                            if (count == 0) {
                                Utils.toast(activity, activity.getString(R.string.no_bills_in_range))
                                return@runOnUiIfAlive
                            }
                            val sdf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
                            confirmCleanup(
                                title = activity.getString(R.string.cleanup_date_range_title),
                                message = activity.getString(R.string.cleanup_date_range_message_fmt, sdf.format(Date(startMs)), sdf.format(Date(endMs)), count, String.format("%.2f", sum)),
                                onConfirm = {
                                    activity.lifecycleScope.launch(Dispatchers.IO) {
                                        val bills = db.billDao().getBillsBetweenTimesList(startMs, endOfDay)
                                        SharedMutationHooks.deleteBillsPermanently(db, bills)
                                        withContext(Dispatchers.Main) {
                                            activity.runOnUiIfAlive {
                                                Utils.toast(activity, activity.getString(R.string.cleaned_count_fmt, count))
                                            }
                                        }
                                    }
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    fun showBookCleanupDialog() {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appContext)
            val books = db.billDao().getAllBookNames()
            withContext(Dispatchers.Main) {
                activity.runOnUiIfAlive {
                    if (books.isEmpty()) {
                        Utils.toast(activity, activity.getString(R.string.no_book_data))
                        return@runOnUiIfAlive
                    }
                    var selectedIndex = 0
                    val dialog = AlertDialog.Builder(activity)
                        .setTitle(R.string.select_book_to_clear)
                        .setSingleChoiceItems(books.toTypedArray(), 0) { _, which -> selectedIndex = which }
                        .setPositiveButton(R.string.next_step) { _, _ ->
                            val book = books[selectedIndex]
                            activity.lifecycleScope.launch(Dispatchers.IO) {
                                val count = db.billDao().countBillsByBookName(book)
                                withContext(Dispatchers.Main) {
                                    activity.runOnUiIfAlive {
                                        if (count == 0) {
                                            Utils.toast(activity, activity.getString(R.string.book_no_bills_fmt, book))
                                            return@runOnUiIfAlive
                                        }
                                        confirmCleanup(
                                            title = activity.getString(R.string.clear_book_title_fmt, book),
                                            message = activity.getString(R.string.clear_book_message_fmt, count),
                                            onConfirm = {
                                                activity.lifecycleScope.launch(Dispatchers.IO) {
                                                    val bills = db.billDao().getAllByBookName(book)
                                                    SharedMutationHooks.deleteBillsPermanently(db, bills)
                                                    withContext(Dispatchers.Main) {
                                                        activity.runOnUiIfAlive {
                                                            Utils.toast(activity, activity.getString(R.string.book_cleared_fmt, book, count))
                                                        }
                                                    }
                                                }
                                            }
                                        )
                                    }
                                }
                            }
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .create()
                    OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, cancelOnTouchOutside = true, useSolidPanelBackground = true)
                }
            }
        }
    }

    fun showCleanupAllDialog() {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(appContext)
            val count = db.billDao().getAllBillsList().size
            withContext(Dispatchers.Main) {
                activity.runOnUiIfAlive {
                    if (count == 0) {
                        Utils.toast(activity, activity.getString(R.string.no_bill_data))
                        return@runOnUiIfAlive
                    }
                    confirmCleanup(
                        title = activity.getString(R.string.clear_all_bills_title),
                        message = activity.getString(R.string.clear_all_bills_message_fmt, count),
                        onConfirm = {
                            activity.lifecycleScope.launch(Dispatchers.IO) {
                                val bills = db.billDao().getAllBillsList()
                                SharedMutationHooks.deleteBillsPermanently(db, bills)
                                withContext(Dispatchers.Main) {
                                    activity.runOnUiIfAlive {
                                        Utils.toast(activity, activity.getString(R.string.all_cleared_fmt, count))
                                    }
                                }
                            }
                        }
                    )
                }
            }
        }
    }

    private fun showDatePicker(initialMs: Long, isStart: Boolean, onPicked: (Long) -> Unit) {
        ElegantDatePickerSheet.show(
            context = activity,
            initialTimeMillis = initialMs,
            onDateSelected = onPicked
        )
    }

    private fun confirmCleanup(title: String, message: String, onConfirm: () -> Unit) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(R.string.confirm_cleanup) { _, _ -> onConfirm() }
            .setNegativeButton(R.string.cancel, null)
            .create()
        OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, cancelOnTouchOutside = true, useSolidPanelBackground = true)
    }

    fun showCsvQuickActionDialog() {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.csv_tools_title)
            .setItems(arrayOf(activity.getString(R.string.export_csv), activity.getString(R.string.import_bills), activity.getString(R.string.fix_asset_binding))) { _, which ->
                when (which) {
                    0 -> activity.findViewById<MaterialButton>(R.id.btn_export_csv).performClick()
                    1 -> activity.findViewById<MaterialButton>(R.id.btn_import_csv).performClick()
                    2 -> activity.repairMissingCsvAssetBindings()
                }
            }
            .create()
        OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, cancelOnTouchOutside = true, useSolidPanelBackground = true)
    }

    private fun visibleIfAny(vararg views: View): Int =
        if (views.any { it.visibility == View.VISIBLE }) View.VISIBLE else View.GONE
}

internal fun formatBackupFileSize(bytes: Long): String {
    val kilobytes = bytes / 1024.0
    return if (kilobytes < 1024.0) {
        String.format(Locale.getDefault(), "%.1f KB", kilobytes)
    } else {
        String.format(Locale.getDefault(), "%.1f MB", kilobytes / 1024.0)
    }
}
