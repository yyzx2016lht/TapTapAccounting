package com.taostudio.tapaccounting

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.lifecycle.lifecycleScope
import com.taostudio.tapaccounting.data.backup.BackupContentPolicy
import com.taostudio.tapaccounting.data.backup.BackupFileFormat
import com.taostudio.tapaccounting.data.backup.BackupFileFormatDetector
import com.taostudio.tapaccounting.data.backup.BackupManager
import com.taostudio.tapaccounting.data.backup.BackupModuleId
import com.taostudio.tapaccounting.data.backup.BackupPasswordKeyMaterial
import com.taostudio.tapaccounting.data.backup.BackupPasswordKeyStore
import com.taostudio.tapaccounting.data.backup.BackupPinCrypto
import com.taostudio.tapaccounting.data.backup.DataExportManager
import com.taostudio.tapaccounting.data.backup.InvestmentDraftBackupSupport
import com.taostudio.tapaccounting.data.backup.InvestmentDraftRecordBackup
import com.taostudio.tapaccounting.data.backup.LocalBackupHistory
import com.taostudio.tapaccounting.data.backup.RecoverySnapshotService
import com.taostudio.tapaccounting.data.backup.RestoreMediaSelection
import com.taostudio.tapaccounting.data.backup.RestoreMediaTransaction
import com.taostudio.tapaccounting.data.backup.RestorePreferencesTransaction
import com.taostudio.tapaccounting.data.backup.SharedLedgerBackup
import com.taostudio.tapaccounting.data.backup.SharedRecoveryReadiness
import com.taostudio.tapaccounting.data.backup.SharedRecoverySecret
import com.taostudio.tapaccounting.data.backup.SharedRecoverySecrets
import com.taostudio.tapaccounting.data.backup.SharedReconnectPreflight
import com.taostudio.tapaccounting.data.backup.SharedRestoreData
import com.taostudio.tapaccounting.data.backup.SharedRestoreMode
import com.taostudio.tapaccounting.data.backup.assessSharedRecoveryReadiness
import com.taostudio.tapaccounting.data.backup.sharedRecoveryReadiness
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.repository.BackupRepository
import com.taostudio.tapaccounting.data.sync.SharedSyncScheduler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.Locale
import java.util.UUID

/**
 * 备份归档的读写与恢复执行。
 *
 * 只负责加密归档、本地发布、Room/prefs/媒体的事务化恢复；对话框与提示留在 UI 层。
 * 所有数据库与文件 IO 使用 application context，避免持有 Activity。
 */
internal class BackupCryptoExportService(private val host: BackupActivity) {
    private val appContext: Context = host.applicationContext
    private val recoverySnapshotService = RecoverySnapshotService(appContext)
    private val backupRepository = BackupRepository(AppDatabase.getDatabase(appContext))

    val snapshotService: RecoverySnapshotService get() = recoverySnapshotService

    fun backupToUri(
        uri: Uri,
        options: BackupOptions,
        passwordKey: BackupPasswordKeyMaterial? = null
    ) {
        host.lifecycleScope.launch(Dispatchers.IO) {
            val tempFile = File(appContext.cacheDir, "temp_backup_${System.currentTimeMillis()}.bak")
            try {
                val created = buildArchive(tempFile, options, passwordKey)
                val output = appContext.contentResolver.openOutputStream(uri)
                    ?: throw java.io.IOException("无法打开备份目标")
                output.use { target -> tempFile.inputStream().buffered().use { it.copyTo(target) } }

                withContext(Dispatchers.Main) {
                    host.runOnUiIfAlive {
                        Utils.toast(host, backupSavedMessage(created.manifest.sharedRecoveryReadiness()))
                        host.finishIfQuickOneShot()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    host.runOnUiIfAlive {
                        Utils.toast(host, appContext.getString(R.string.backup_failed))
                    }
                }
            } finally {
                passwordKey?.keyBytes?.fill(0)
                runCatching { tempFile.delete() }
            }
        }
    }

    fun backupToDirectory(
        directory: File,
        options: BackupOptions,
        modeTag: String
    ) {
        host.lifecycleScope.launch(Dispatchers.IO) {
            val tempFile = File(appContext.cacheDir, "temp_local_publish_${System.currentTimeMillis()}.bak")
            try {
                val created = buildArchive(tempFile, options)
                com.taostudio.tapaccounting.data.backup.LocalBackupPublisher.publish(
                    sourceFile = tempFile,
                    targetDirectory = directory,
                    deviceName = android.os.Build.MODEL ?: "android",
                    mode = modeTag,
                    backupId = created.manifest.backupId,
                    validate = { file ->
                        check(BackupFileFormatDetector.detect(file) == BackupFileFormat.V3_PASSWORD) {
                            "备份发布校验失败"
                        }
                    }
                )
                runCatching { LocalBackupHistory.cleanup(directory) }
                    .onFailure { Log.w("BackupActivity", "清理旧本地备份失败", it) }
                withContext(Dispatchers.Main) {
                    host.runOnUiIfAlive {
                        Utils.toast(host, backupSavedMessage(created.manifest.sharedRecoveryReadiness()))
                        host.finishIfQuickOneShot()
                    }
                }
            } catch (e: Exception) {
                Log.e("BackupActivity", "本地备份失败", e)
                withContext(Dispatchers.Main) {
                    host.runOnUiIfAlive {
                        Utils.toast(host, rootCauseMessage(e))
                    }
                }
            } finally {
                tempFile.delete()
            }
        }
    }

    suspend fun buildArchive(
        outputFile: File,
        options: BackupOptions,
        passwordKey: BackupPasswordKeyMaterial? = null
    ) = recoverySnapshotService.create(
        outputFile = outputFile,
        policy = options.toContentPolicy(),
        suppliedPasswordKey = passwordKey
    )

    fun backupSavedMessage(readiness: SharedRecoveryReadiness): String = appContext.getString(
        when (readiness) {
            SharedRecoveryReadiness.NOT_PRESENT -> R.string.backup_saved_v2
            SharedRecoveryReadiness.READY -> R.string.backup_saved_shared_recovery_ready
            SharedRecoveryReadiness.INCOMPLETE -> R.string.backup_saved_shared_recovery_incomplete
        }
    )

    fun restoreData(
        dataMap: Map<String, String>,
        options: RestoreOptions,
        tempFile: File?,
        settingsPin: String?,
        sharedRestoreMode: SharedRestoreMode,
        reconnectsOnThisDevice: Boolean
    ) {
        host.lifecycleScope.launch(Dispatchers.IO) {
            var restoreLockAcquired = false
            var preferencesTransaction: RestorePreferencesTransaction? = null
            var mediaTransaction: RestoreMediaTransaction? = null
            var roomCommitted = false
            try {
                RESTORE_MUTEX.lock()
                restoreLockAcquired = true
                val restoreDatabase = options.restoresDatabaseModules()
                val investmentDrafts = if (options.restoreAssets) {
                    dataMap[BackupModuleId.INVESTMENT_DRAFTS]
                        ?.let(InvestmentDraftBackupSupport::decode)
                } else {
                    null
                }
                val effectiveSharedMode = if (restoreDatabase) sharedRestoreMode else SharedRestoreMode.LOCAL_COPY
                val parsedSharedData = if (restoreDatabase) parseSharedRestoreData(dataMap) else null
                val sharedSecrets = if (effectiveSharedMode == SharedRestoreMode.RECONNECT) {
                    val ledgers = requireNotNull(parsedSharedData) { "备份缺少共享账本数据" }.ledgers
                    val payload = requireNotNull(dataMap[BackupModuleId.SHARED_SECRETS]) {
                        "备份缺少共享账本恢复凭据，请改选恢复为本地副本"
                    }
                    SharedRecoverySecrets.decode(payload, ledgers.mapTo(hashSetOf(), SharedLedgerBackup::uuid))
                } else {
                    emptyList()
                }
                val sharedRestoreData = if (effectiveSharedMode == SharedRestoreMode.RECONNECT) {
                    SharedReconnectPreflight.validate(
                        appContext,
                        AppDatabase.getDatabase(appContext),
                        requireNotNull(parsedSharedData),
                        sharedSecrets
                    )
                } else {
                    parsedSharedData
                }
                val newDeviceId = if (effectiveSharedMode == SharedRestoreMode.RECONNECT) {
                    reconnectDeviceId(reconnectsOnThisDevice)
                } else {
                    null
                }
                val settingsRoots = parseSelectedSettings(dataMap, options, settingsPin)
                mediaTransaction = stageSelectedRestoreMedia(tempFile, options)
                val preferenceTx = RestorePreferencesTransaction(appContext)
                preferencesTransaction = preferenceTx
                var restoredSharedSecretCount = 0

                withContext(NonCancellable) {
                    backupRepository.restoreFullData(
                        assets = if (options.restoreAssets) dataMap["assets"]?.let { DataExportManager.deserializeAssets(it) } else null,
                        bills = if (options.restoreBills) dataMap["bills"]?.let { DataExportManager.deserializeBills(it) } else null,
                        deletedBills = if (options.restoreBills) dataMap["deleted_bills"]
                            ?.let { DataExportManager.deserializeDeletedBills(it) } ?: emptyList() else null,
                        investmentLots = if (options.restoreBills && options.restoreAssets) dataMap["investment_lots"]
                            ?.let { DataExportManager.deserializeInvestmentLots(it) } ?: emptyList() else null,
                        categories = if (options.restoreCategories) dataMap["categories"]?.let { DataExportManager.deserializeCategories(it) } else null,
                        rules = if (options.restoreRules) dataMap["rules"]?.let { DataExportManager.deserializeRules(it) } else null,
                        chatMessages = if (options.restoreChatMessages) dataMap["chat_messages"]
                            ?.let { DataExportManager.deserializeChatMessages(it) } ?: emptyList() else null,
                        budgets = if (options.restoreBudgets) dataMap["budgets"]
                            ?.let { DataExportManager.deserializeBudgets(it) } ?: emptyList() else null,
                        recurringPatterns = if (options.restoreRecurringPatterns) dataMap["recurring_patterns"]
                            ?.let { DataExportManager.deserializeRecurringPatterns(it) } ?: emptyList() else null,
                        books = if (restoreDatabase) dataMap[BackupModuleId.BOOKS]?.let(DataExportManager::deserializeBooks) else null,
                        sharedRestoreData = sharedRestoreData,
                        sharedRestoreMode = effectiveSharedMode,
                        newDeviceId = newDeviceId,
                        beforeCommit = {
                            restoredSharedSecretCount = applyRestoreSideEffectsBeforeCommit(
                                options = options,
                                investmentDrafts = investmentDrafts,
                                replaceInvestmentDrafts = true,
                                effectiveSharedMode = effectiveSharedMode,
                                sharedSecrets = sharedSecrets,
                                settingsRoots = settingsRoots,
                                newDeviceId = newDeviceId,
                                mediaTransaction = mediaTransaction
                            )
                        }
                    )
                    roomCommitted = true
                    // 偏好快照必须在 Room 真正提交之后才冻结；放进 beforeCommit 会导致
                    // END TRANSACTION 失败时 rollback() 变成空操作，DB 与偏好分裂。
                    runCatching { preferenceTx.commit() }.onFailure {
                        Log.w("BackupActivity", "恢复偏好事务快照清理失败", it)
                    }
                    mediaTransaction?.let { media ->
                        runCatching(media::commit).onFailure {
                            Log.w("BackupActivity", "恢复已提交，但媒体事务临时文件清理失败", it)
                        }
                    }
                }

                runCatching { syncRestoredRuntimeState(options) }.onFailure {
                    Log.w("BackupActivity", "恢复后运行状态刷新失败", it)
                }
                if (effectiveSharedMode == SharedRestoreMode.RECONNECT && restoredSharedSecretCount > 0) {
                    runCatching { SharedSyncScheduler.enqueueFullNow(appContext) }.onFailure {
                        Log.w("BackupActivity", "共享账本恢复成功，但立即同步调度失败", it)
                    }
                }
                withContext(Dispatchers.Main) {
                    host.runOnUiIfAlive {
                        Utils.toast(host, appContext.getString(R.string.restore_success))
                        host.finishIfQuickOneShot()
                    }
                }
            } catch (e: Exception) {
                if (!roomCommitted) {
                    rollbackRestoreSideEffects(preferencesTransaction, mediaTransaction, e)
                }
                Log.e("BackupActivity", "恢复数据失败", e)
                withContext(Dispatchers.Main) {
                    host.runOnUiIfAlive {
                        Utils.toast(host, rootCauseMessage(e))
                    }
                }
            } finally {
                runCatching { mediaTransaction?.close() }.onFailure {
                    Log.e("BackupActivity", "清理恢复媒体事务失败", it)
                }
                tempFile?.delete()
                if (restoreLockAcquired) RESTORE_MUTEX.unlock()
            }
        }
    }

    fun mergeRestoreData(
        dataMap: Map<String, String>,
        options: RestoreOptions,
        tempFile: File?,
        settingsPin: String?,
        sharedRestoreMode: SharedRestoreMode,
        reconnectsOnThisDevice: Boolean
    ) {
        host.lifecycleScope.launch(Dispatchers.IO) {
            var restoreLockAcquired = false
            var preferencesTransaction: RestorePreferencesTransaction? = null
            var mediaTransaction: RestoreMediaTransaction? = null
            var roomCommitted = false
            try {
                RESTORE_MUTEX.lock()
                restoreLockAcquired = true
                val restoreDatabase = options.restoresDatabaseModules()
                val investmentDrafts = if (options.restoreAssets) {
                    dataMap[BackupModuleId.INVESTMENT_DRAFTS]
                        ?.let(InvestmentDraftBackupSupport::decode)
                } else {
                    null
                }
                val effectiveSharedMode = if (restoreDatabase) sharedRestoreMode else SharedRestoreMode.LOCAL_COPY
                val parsedSharedData = if (restoreDatabase) parseSharedRestoreData(dataMap) else null
                val sharedSecrets = if (effectiveSharedMode == SharedRestoreMode.RECONNECT) {
                    val ledgers = requireNotNull(parsedSharedData) { "备份缺少共享账本数据" }.ledgers
                    val payload = requireNotNull(dataMap[BackupModuleId.SHARED_SECRETS]) {
                        "备份缺少共享账本恢复凭据，请改选恢复为本地副本"
                    }
                    SharedRecoverySecrets.decode(payload, ledgers.mapTo(hashSetOf(), SharedLedgerBackup::uuid))
                } else {
                    emptyList()
                }
                val sharedRestoreData = if (effectiveSharedMode == SharedRestoreMode.RECONNECT) {
                    SharedReconnectPreflight.validate(
                        appContext,
                        AppDatabase.getDatabase(appContext),
                        requireNotNull(parsedSharedData),
                        sharedSecrets
                    )
                } else {
                    parsedSharedData
                }
                val newDeviceId = if (effectiveSharedMode == SharedRestoreMode.RECONNECT) {
                    reconnectDeviceId(reconnectsOnThisDevice)
                } else {
                    null
                }
                val settingsRoots = parseSelectedSettings(dataMap, options, settingsPin)
                mediaTransaction = stageSelectedRestoreMedia(tempFile, options)
                val preferenceTx = RestorePreferencesTransaction(appContext)
                preferencesTransaction = preferenceTx
                var restoredSharedSecretCount = 0

                val result = withContext(NonCancellable) {
                    val merged = backupRepository.mergeRestoreFullData(
                        assets = if (options.restoreAssets) dataMap["assets"]?.let { DataExportManager.deserializeAssets(it) } else null,
                        bills = if (options.restoreBills) dataMap["bills"]?.let { DataExportManager.deserializeBills(it) } else null,
                        deletedBills = if (options.restoreBills) dataMap["deleted_bills"]?.let { DataExportManager.deserializeDeletedBills(it) } else null,
                        investmentLots = if (options.restoreBills && options.restoreAssets) dataMap["investment_lots"]?.let { DataExportManager.deserializeInvestmentLots(it) } else null,
                        categories = if (options.restoreCategories) dataMap["categories"]?.let { DataExportManager.deserializeCategories(it) } else null,
                        rules = if (options.restoreRules) dataMap["rules"]?.let { DataExportManager.deserializeRules(it) } else null,
                        chatMessages = if (options.restoreChatMessages) dataMap["chat_messages"]?.let { DataExportManager.deserializeChatMessages(it) } else null,
                        budgets = if (options.restoreBudgets) dataMap["budgets"]?.let { DataExportManager.deserializeBudgets(it) } else null,
                        recurringPatterns = if (options.restoreRecurringPatterns) dataMap["recurring_patterns"]?.let { DataExportManager.deserializeRecurringPatterns(it) } else null,
                        books = if (restoreDatabase) dataMap[BackupModuleId.BOOKS]?.let(DataExportManager::deserializeBooks) else null,
                        sharedRestoreData = sharedRestoreData,
                        sharedRestoreMode = effectiveSharedMode,
                        newDeviceId = newDeviceId,
                        beforeCommit = {
                            restoredSharedSecretCount = applyRestoreSideEffectsBeforeCommit(
                                options = options,
                                investmentDrafts = investmentDrafts,
                                replaceInvestmentDrafts = false,
                                effectiveSharedMode = effectiveSharedMode,
                                sharedSecrets = sharedSecrets,
                                settingsRoots = settingsRoots,
                                newDeviceId = newDeviceId,
                                mediaTransaction = mediaTransaction
                            )
                        }
                    )
                    roomCommitted = true
                    runCatching { preferenceTx.commit() }.onFailure {
                        Log.w("BackupActivity", "合并恢复偏好事务快照清理失败", it)
                    }
                    mediaTransaction?.let { media ->
                        runCatching(media::commit).onFailure {
                            Log.w("BackupActivity", "合并恢复已提交，但媒体事务临时文件清理失败", it)
                        }
                    }
                    merged
                }

                runCatching { syncRestoredRuntimeState(options) }.onFailure {
                    Log.w("BackupActivity", "合并恢复后运行状态刷新失败", it)
                }
                if (effectiveSharedMode == SharedRestoreMode.RECONNECT && restoredSharedSecretCount > 0) {
                    runCatching { SharedSyncScheduler.enqueueFullNow(appContext) }.onFailure {
                        Log.w("BackupActivity", "共享账本合并恢复成功，但立即同步调度失败", it)
                    }
                }
                withContext(Dispatchers.Main) {
                    host.runOnUiIfAlive {
                        val msg = buildString {
                            append(appContext.getString(R.string.merge_restore_complete))
                            if (result.insertedBills > 0 || result.skippedBills > 0) {
                                append("\n${appContext.getString(R.string.merge_restore_bill_fmt, result.insertedBills, result.skippedBills)}")
                            }
                            if (result.insertedAssets > 0 || result.skippedAssets > 0) {
                                append("\n${appContext.getString(R.string.merge_restore_asset_fmt, result.insertedAssets, result.skippedAssets)}")
                            }
                            if (result.insertedCategories > 0 || result.skippedCategories > 0) {
                                append("\n${appContext.getString(R.string.merge_restore_category_fmt, result.insertedCategories, result.skippedCategories)}")
                            }
                        }
                        Utils.toast(host, msg)
                        host.finishIfQuickOneShot()
                    }
                }
            } catch (e: Exception) {
                if (!roomCommitted) {
                    rollbackRestoreSideEffects(preferencesTransaction, mediaTransaction, e)
                }
                Log.e("BackupActivity", "合并恢复失败", e)
                withContext(Dispatchers.Main) {
                    host.runOnUiIfAlive {
                        Utils.toast(host, rootCauseMessage(e))
                    }
                }
            } finally {
                runCatching { mediaTransaction?.close() }.onFailure {
                    Log.e("BackupActivity", "清理合并恢复媒体事务失败", it)
                }
                tempFile?.delete()
                if (restoreLockAcquired) RESTORE_MUTEX.unlock()
            }
        }
    }

    private fun stageSelectedRestoreMedia(
        tempFile: File?,
        options: RestoreOptions
    ): RestoreMediaTransaction? {
        if (!options.restoreBanners && !options.restoreChatMedia) return null
        val source = requireNotNull(tempFile) { "恢复媒体暂存文件不存在，请重新选择备份" }
        require(source.isFile) { "恢复媒体暂存文件已失效，请重新选择备份" }
        return RestoreMediaTransaction.stageValidatedZip(
            validatedZip = source,
            filesDir = appContext.filesDir,
            selection = RestoreMediaSelection(
                banners = options.restoreBanners,
                chatMedia = options.restoreChatMedia
            )
        )
    }

    /** Runs inside the Room transaction so a failure can roll database rows back as one unit. */
    private suspend fun applyRestoreSideEffectsBeforeCommit(
        options: RestoreOptions,
        investmentDrafts: List<InvestmentDraftRecordBackup>?,
        replaceInvestmentDrafts: Boolean,
        effectiveSharedMode: SharedRestoreMode,
        sharedSecrets: List<SharedRecoverySecret>,
        settingsRoots: List<JSONObject>,
        newDeviceId: String?,
        mediaTransaction: RestoreMediaTransaction?
    ): Int {
        if (newDeviceId != null) DeviceIdManager.replaceDeviceId(appContext, newDeviceId)
        if (options.restoreAssets) {
            if (investmentDrafts == null && replaceInvestmentDrafts) {
                com.taostudio.tapaccounting.logic.InvestmentLotDraftStorage.clearAll(appContext)
            } else if (investmentDrafts != null) {
                InvestmentDraftBackupSupport.restore(
                    context = appContext,
                    records = investmentDrafts,
                    currentAssets = AppDatabase.getDatabase(appContext).assetDao().getAllAssetsList(),
                    replaceAll = replaceInvestmentDrafts
                )
            }
        }
        val restoredSharedSecretCount = if (effectiveSharedMode == SharedRestoreMode.RECONNECT) {
            SharedRecoverySecrets.restore(appContext, sharedSecrets)
        } else {
            0
        }
        settingsRoots.forEach { Prefs.importAll(appContext, it) }

        mediaTransaction?.publish()
        if (options.restoreBanners) fixRestoredBannerPaths(File(appContext.filesDir, "banners"))
        if (options.restoreChatMedia) {
            fixRestoredChatPreferencePaths()
            if (options.restoreChatMessages) fixRestoredVoiceMessagePaths()
        }
        return restoredSharedSecretCount
    }

    private fun rollbackRestoreSideEffects(
        preferences: RestorePreferencesTransaction?,
        media: RestoreMediaTransaction?,
        originalFailure: Throwable
    ) {
        runCatching { media?.rollback() }.onFailure { rollbackFailure ->
            originalFailure.addSuppressed(rollbackFailure)
            Log.e("BackupActivity", "恢复媒体回滚失败", rollbackFailure)
        }
        runCatching { preferences?.rollback() }.onFailure { rollbackFailure ->
            originalFailure.addSuppressed(rollbackFailure)
            Log.e("BackupActivity", "恢复设置回滚失败", rollbackFailure)
        }
    }

    private suspend fun fixRestoredVoiceMessagePaths() {
        val dao = AppDatabase.getDatabase(appContext).chatMessageDao()
        val voiceDir = File(appContext.filesDir, "chat_voice")
        val imageDirs = listOf(File(appContext.filesDir, "chat_images"), File(appContext.filesDir, "chat_pics"))
        val attachmentDir = File(appContext.filesDir, "chat_attachments")
        val messages = dao.getAll()
        messages.forEach { msg ->
            var updated = msg
            if (msg.msgType == ChatActivity.MSG_TYPE_USER_VOICE && msg.content.isNotBlank()) {
                runCatching {
                    val obj = JSONObject(msg.content)
                    val oldPath = obj.optString("audioPath")
                    val oldFile = fileFromStoredUri(oldPath)
                    if (oldPath.isNotBlank() && (oldFile == null || !oldFile.exists())) {
                        val restored = File(voiceDir, oldFile?.name ?: File(oldPath).name)
                        if (restored.exists()) {
                            obj.put("audioPath", restored.absolutePath)
                            updated = updated.copy(content = obj.toString())
                        }
                    }
                }
            }
            if (msg.imageUri.isNotBlank() &&
                msg.msgType in setOf(ChatActivity.MSG_TYPE_USER_IMAGE, ChatActivity.MSG_TYPE_USER_FILE)
            ) {
                val oldFile = fileFromStoredUri(msg.imageUri)
                if (oldFile == null || !oldFile.exists()) {
                    val fileName = oldFile?.name ?: File(msg.imageUri).name
                    val restored = if (msg.msgType == ChatActivity.MSG_TYPE_USER_FILE) {
                        File(attachmentDir, fileName).takeIf(File::exists)
                    } else {
                        imageDirs.asSequence().map { File(it, fileName) }.firstOrNull(File::exists)
                    }
                    if (restored != null) updated = updated.copy(imageUri = Uri.fromFile(restored).toString())
                }
            }
            if (updated != msg) dao.update(updated)
        }
    }

    private fun fileFromStoredUri(value: String): File? = runCatching {
        val parsed = Uri.parse(value)
        when (parsed.scheme?.lowercase(Locale.US)) {
            null, "" -> File(value)
            "file" -> parsed.path?.let(::File)
            else -> null
        }
    }.getOrNull()

    private fun fixRestoredChatPreferencePaths() {
        val aiAvatar = listOf(
            File(appContext.filesDir, File(Prefs.getAiChatAvatarPath(appContext)).name),
            File(appContext.filesDir, "chat_ai_avatar.jpg"),
            File(appContext.filesDir, "chat_ai_avatar.png")
        ).firstOrNull(File::isFile)
        aiAvatar?.let { Prefs.setAiChatAvatarPath(appContext, it.absolutePath) }
        val userAvatar = listOf(
            File(appContext.filesDir, File(Prefs.getUserChatAvatarPath(appContext)).name),
            File(appContext.filesDir, "chat_user_avatar.jpg"),
            File(appContext.filesDir, "chat_user_avatar.png")
        ).firstOrNull(File::isFile)
        userAvatar?.let { Prefs.setUserChatAvatarPath(appContext, it.absolutePath) }
        val bgPath = Prefs.getAiChatBgPath(appContext)
        if (bgPath.isNotBlank()) {
            val bgFile = File(bgPath)
            val restored = listOf(
                File(File(appContext.filesDir, "chat_bg"), bgFile.name),
                File(appContext.filesDir, bgFile.name)
            ).firstOrNull(File::isFile)
            if (!bgFile.exists() && restored != null) {
                Prefs.setAiChatBgPath(appContext, restored.absolutePath)
            }
        }
    }

    private fun fixRestoredBannerPaths(bannerDir: File) {
        val books = BookAccountManager.getBookAccounts(appContext)
        books.forEach { book ->
            val currentPath = BookAccountManager.getBookBannerPath(appContext, book)
            if (!currentPath.isNullOrEmpty()) {
                val currentFile = File(currentPath)
                val restoredFile = File(bannerDir, currentFile.name)
                if (!currentFile.exists() && restoredFile.exists()) {
                    BookAccountManager.setBookBannerPath(appContext, book, restoredFile.absolutePath)
                }
            }
        }
    }

    private fun syncRestoredRuntimeState(options: RestoreOptions) {
        val touchedGeneral = options.restoreSettingsGeneralBasic ||
            options.restoreSettingsGeneralAssets ||
            options.restoreSettingsGeneralCloud ||
            options.restoreSettingsGeneralLegacy
        val touchedAdvanced = options.restoreSettingsAdvancedRuntime ||
            options.restoreSettingsAdvancedLegacy
        if (!touchedGeneral && !touchedAdvanced) return

        val serviceIntent = android.content.Intent(appContext, OverlayService::class.java).apply {
            action = if (Prefs.isDoubleTapEnabled(appContext)) {
                OverlayService.ACTION_START_DOUBLE_TAP
            } else {
                OverlayService.ACTION_STOP_DOUBLE_TAP
            }
        }

        OverlayService.startCompat(appContext, serviceIntent)
    }

    /**
     * Identity a reconnect writes into the restored outbox.
     *
     * A same-device reconnect keeps the current id: the operations already queued here carry it, and
     * rotating would split one device across two ids in the operation log and sync state. Only a
     * real device change rotates, because an old device id must never be cloned onto another phone.
     */
    private fun reconnectDeviceId(reconnectsOnThisDevice: Boolean): String =
        if (reconnectsOnThisDevice) {
            DeviceIdManager.getDeviceId(appContext)
        } else {
            UUID.randomUUID().toString()
        }

    companion object {
        private val RESTORE_MUTEX = Mutex()
    }
}

internal fun BackupOptions.hasAnyModuleSelected(): Boolean {
    return backupAssets || backupCategories || backupBills || backupRules ||
        backupChatMessages || backupChatMedia || backupSettingsGeneralBasic || backupSettingsGeneralAssets ||
        backupSettingsGeneralCloud || backupSettingsDisplayEntries || backupSettingsDisplayBills ||
        backupSettingsDisplayMultiBill || backupSettingsAiCore ||
        backupSettingsAiChat || backupSettingsBooks || backupSettingsAdvancedRuntime ||
        backupBanners
}

internal fun BackupOptions.toContentPolicy(): BackupContentPolicy {
    val dataModules = linkedSetOf<String>()
    if (backupAssets) dataModules += BackupModuleId.ASSETS
    if (backupCategories) dataModules += BackupModuleId.CATEGORIES
    if (backupBills) {
        dataModules += BackupModuleId.BILLS
        dataModules += BackupModuleId.DELETED_BILLS
        dataModules += BackupModuleId.INVESTMENT_LOTS
    }
    if (backupRules) dataModules += BackupModuleId.RULES
    if (backupChatMessages) dataModules += BackupModuleId.CHAT_MESSAGES
    // Budgets and recurrence rules are core financial records and never silently omitted.
    dataModules += BackupModuleId.BUDGETS
    dataModules += BackupModuleId.RECURRING_PATTERNS

    val settingsModules = linkedSetOf<String>()
    if (backupSettingsGeneralBasic) settingsModules += "settings_general_basic"
    if (backupSettingsGeneralAssets) settingsModules += "settings_general_assets"
    if (backupSettingsGeneralCloud) settingsModules += "settings_general_cloud"
    if (backupSettingsDisplayEntries) settingsModules += "settings_display_entries"
    if (backupSettingsDisplayBills) settingsModules += "settings_display_bills"
    if (backupSettingsDisplayMultiBill) settingsModules += "settings_display_multibill"
    if (backupSettingsAiCore) settingsModules += "settings_ai_core"
    if (backupSettingsAiChat) settingsModules += "settings_ai_chat"
    if (backupSettingsBooks) settingsModules += "settings_books"
    if (backupSettingsAdvancedRuntime) settingsModules += "settings_advanced_runtime"
    return BackupContentPolicy(
        dataModules = dataModules,
        settingsModules = settingsModules,
        includeBanners = backupBanners,
        includeChatMedia = backupChatMedia
    )
}

internal fun hasUsableBackupPasswordKey(context: Context): Boolean {
    val material = runCatching { BackupPasswordKeyStore.load(context) }.getOrNull() ?: return false
    material.keyBytes.fill(0)
    return true
}

internal fun rootCauseMessage(e: Throwable): String {
    var cur: Throwable = e
    while (cur.cause != null) cur = cur.cause!!
    return cur.message?.takeIf { it.isNotBlank() } ?: e.message?.takeIf { it.isNotBlank() } ?: cur::class.java.simpleName
}

internal fun parseSettingsRoot(payload: String): JSONObject {
    val parsed = JSONTokener(payload).nextValue()
    return when (parsed) {
        is JSONObject -> parsed
        is String -> JSONObject(parsed)
        else -> throw org.json.JSONException("Unsupported settings payload type: ${parsed?.javaClass?.name}")
    }
}

internal fun parseSelectedSettings(
    dataMap: Map<String, String>,
    options: RestoreOptions,
    settingsPin: String?
): List<JSONObject> {
    val selectedModules = listOf(
        options.restoreSettingsGeneralBasic to "settings_general_basic",
        options.restoreSettingsGeneralAssets to "settings_general_assets",
        options.restoreSettingsGeneralCloud to "settings_general_cloud",
        options.restoreSettingsDisplayEntries to "settings_display_entries",
        options.restoreSettingsDisplayBills to "settings_display_bills",
        options.restoreSettingsDisplayMultiBill to "settings_display_multibill",
        options.restoreSettingsAiChat to "settings_ai_chat",
        options.restoreSettingsBooks to "settings_books",
        options.restoreSettingsAdvancedRuntime to "settings_advanced_runtime",
        options.restoreSettingsGeneralLegacy to "settings_general",
        options.restoreSettingsDisplayLegacy to "settings_display",
        options.restoreSettingsAdvancedLegacy to "settings_advanced"
    )
    val roots = selectedModules.mapNotNull { (enabled, key) ->
        if (enabled) dataMap[key]?.let(::parseSettingsRoot) else null
    }.toMutableList()
    if (options.restoreSettingsAiCore) {
        dataMap["settings_ai_core"]?.let { payload ->
            var root = parseSettingsRoot(payload)
            if (BackupPinCrypto.hasEncryptedApi(root)) {
                val pin = settingsPin
                    ?: throw IllegalArgumentException("该旧备份中的 API Key 受 PIN 保护，请输入备份 PIN")
                root = BackupPinCrypto.decryptApiKeyInSettings(root, pin)
            }
            roots += root
        }
    }
    return roots
}

internal fun parseSharedRestoreData(dataMap: Map<String, String>): SharedRestoreData? {
    val ledgersJson = dataMap[BackupModuleId.SHARED_LEDGERS] ?: return null
    return SharedRestoreData(
        ledgers = DataExportManager.deserializeSharedLedgers(ledgersJson),
        members = dataMap[BackupModuleId.SHARED_MEMBERS]
            ?.let(DataExportManager::deserializeSharedMembers)
            ?: emptyList(),
        pendingQueue = dataMap[BackupModuleId.SYNC_QUEUE]
            ?.let(DataExportManager::deserializePendingSyncQueue)
            ?: emptyList(),
        pendingOperations = dataMap[BackupModuleId.SYNC_OPERATIONS]
            ?.let(DataExportManager::deserializePendingSyncOperations)
            ?: emptyList(),
        syncedRemoteFiles = dataMap[BackupModuleId.SYNC_REMOTE_FILES]
            ?.let(DataExportManager::deserializeSyncedRemoteFiles)
            ?: emptyList()
    )
}

/**
 * Ledgers this backup would reconnect. Empty when the archive carries no shared descriptor,
 * which is exactly what makes a same-device reconnect impossible.
 */
internal fun backupLedgerUuids(dataMap: Map<String, String>): Set<String> = runCatching {
    parseSharedRestoreData(dataMap)?.ledgers.orEmpty().mapTo(hashSetOf()) { it.uuid }
}.getOrDefault(emptySet())

internal fun inspectSharedRecoveryReadiness(
    dataMap: Map<String, String>
): SharedRecoveryReadiness = runCatching {
    val data = parseSharedRestoreData(dataMap)
        ?: return@runCatching SharedRecoveryReadiness.NOT_PRESENT
    if (data.ledgers.isEmpty()) return@runCatching SharedRecoveryReadiness.NOT_PRESENT
    val credentialLedgerUuids = dataMap[BackupModuleId.SHARED_SECRETS]
        ?.let { payload ->
            SharedRecoverySecrets.decode(
                payload,
                data.ledgers.mapTo(hashSetOf(), SharedLedgerBackup::uuid)
            ).mapTo(hashSetOf(), SharedRecoverySecret::ledgerUuid)
        }
        ?: emptySet()
    assessSharedRecoveryReadiness(data, credentialLedgerUuids)
}.onFailure { error ->
    Log.w("BackupActivity", "共享身份恢复资料不完整", error)
}.getOrDefault(SharedRecoveryReadiness.INCOMPLETE)

internal fun RestoreOptions.restoresDatabaseModules(): Boolean =
    restoreAssets || restoreCategories || restoreBills || restoreRules || restoreBudgets ||
        restoreRecurringPatterns || restoreChatMessages

/**
 * Drops every module that carries or depends on shared identity.
 *
 * Used when an active shared ledger blocks the requested restore: the user keeps whatever
 * local modules they actually ticked instead of being sent away to leave their shared ledger.
 */
internal fun RestoreOptions.localModulesOnly(): RestoreOptions = copy(
    restoreBills = false,
    restoreBudgets = false,
    restoreChatMessages = false,
    restoreChatMedia = false
)

internal fun RestoreOptions.hasAnySelection(): Boolean = listOf(
    restoreAssets, restoreCategories, restoreBills, restoreRules, restoreBudgets,
    restoreRecurringPatterns, restoreChatMessages, restoreChatMedia,
    restoreSettingsGeneralBasic, restoreSettingsGeneralAssets, restoreSettingsGeneralCloud,
    restoreSettingsDisplayEntries, restoreSettingsDisplayBills, restoreSettingsDisplayMultiBill,
    restoreSettingsAiCore, restoreSettingsAiChat, restoreSettingsBooks,
    restoreSettingsAdvancedRuntime, restoreSettingsGeneralLegacy, restoreSettingsDisplayLegacy,
    restoreSettingsAdvancedLegacy, restoreBanners
).any { it }

internal fun sameKdfParameters(
    first: com.taostudio.tapaccounting.data.backup.BackupPasswordKdfParameters,
    second: com.taostudio.tapaccounting.data.backup.BackupPasswordKdfParameters
): Boolean = first.iterations == second.iterations && first.salt.contentEquals(second.salt)

/** Runs [block] on the UI thread only while the host activity is still alive. */
internal inline fun BackupActivity.runOnUiIfAlive(crossinline block: () -> Unit) {
    if (isFinishing || isDestroyed) return
    runOnUiThread {
        if (!isFinishing && !isDestroyed) block()
    }
}
