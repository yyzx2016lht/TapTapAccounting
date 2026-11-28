package com.taostudio.tapaccounting.data.backup

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import androidx.work.*
import com.taostudio.tapaccounting.*
import com.taostudio.tapaccounting.data.local.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.Instant
import java.util.concurrent.TimeUnit

class AutoBackupWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "AutoBackupWorker"
        private const val UNIQUE_NAME = "auto_backup_periodic"

        private const val BACKUP_PREFS = "tap_backup_prefs"
        private const val KEY_AUTO_BACKUP_ENABLED = "auto_backup_enabled"
        private const val KEY_AUTO_BACKUP_INTERVAL_HOURS = "auto_backup_interval_hours"
        private const val KEY_AUTO_BACKUP_CLOUD_ENABLED = "auto_backup_cloud_enabled"
        private const val KEY_AUTO_BACKUP_MODE = "auto_backup_mode"
        private const val KEY_LAST_AUTO_BACKUP_TIME = "last_auto_backup_time"
        private const val KEY_LAST_AUTO_BACKUP_RESULT = "last_auto_backup_result"
        private const val KEY_LAST_LOCAL_BACKUP_SUCCESS = "last_local_backup_success_v2"
        private const val KEY_LAST_CLOUD_BACKUP_SUCCESS = "last_cloud_backup_success_v2"
        private const val KEY_AUTO_BACKUP_CLOUD_WIFI_ONLY = "auto_backup_cloud_wifi_only"
        private const val KEY_LAST_LOCAL_CONTENT_HASH = "last_local_content_hash_v1"
        private const val KEY_LAST_CLOUD_CONTENT_HASH = "last_cloud_content_hash_v1"
        private const val KEY_CLOUD_BACKUP_PENDING = "cloud_backup_pending_v1"
        private const val KEY_IS_CLOUD_CATCHUP = "is_cloud_catchup"
        internal const val UNIQUE_CLOUD_CATCHUP_NAME = "auto_backup_cloud_catchup"

        fun schedule(ctx: Context) {
            val sp = ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
            if (!sp.getBoolean(KEY_AUTO_BACKUP_ENABLED, false)) {
                cancel(ctx)
                return
            }

            val hours = sp.getInt(KEY_AUTO_BACKUP_INTERVAL_HOURS, 12).toLong()
            val interval = hours.coerceIn(1, 72)

            val constraints = Constraints.Builder()
                .setRequiresBatteryNotLow(true)
                .build()

            val request = PeriodicWorkRequestBuilder<AutoBackupWorker>(interval, TimeUnit.HOURS)
                .setConstraints(constraints)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build()

            WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
                UNIQUE_NAME,
                ExistingPeriodicWorkPolicy.UPDATE,
                request
            )
            Log.d(TAG, "Auto backup scheduled, interval=${interval}h")
        }

        fun cancel(ctx: Context) {
            WorkManager.getInstance(ctx).cancelUniqueWork(UNIQUE_NAME)
            Log.d(TAG, "Auto backup cancelled")
        }

        fun isEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_BACKUP_ENABLED, false)

        fun getIntervalHours(ctx: Context): Int =
            ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .getInt(KEY_AUTO_BACKUP_INTERVAL_HOURS, 12)

        fun isCloudEnabled(ctx: Context): Boolean =
            ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_BACKUP_CLOUD_ENABLED, false)

        fun getBackupMode(ctx: Context): String =
            ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_AUTO_BACKUP_MODE, "lite") ?: "lite"

        fun getLastBackupTime(ctx: Context): Long =
            ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .getLong(KEY_LAST_AUTO_BACKUP_TIME, 0)

        fun getLastBackupResult(ctx: Context): String =
            ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .getString(KEY_LAST_AUTO_BACKUP_RESULT, "") ?: ""

        fun isCloudWifiOnly(ctx: Context): Boolean =
            ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_BACKUP_CLOUD_WIFI_ONLY, true)

        fun saveSettings(
            ctx: Context,
            enabled: Boolean,
            intervalHours: Int,
            cloudEnabled: Boolean,
            mode: String,
            cloudWifiOnly: Boolean = isCloudWifiOnly(ctx)
        ) {
            ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_AUTO_BACKUP_ENABLED, enabled)
                .putInt(KEY_AUTO_BACKUP_INTERVAL_HOURS, intervalHours.coerceIn(1, 72))
                .putBoolean(KEY_AUTO_BACKUP_CLOUD_ENABLED, cloudEnabled)
                .putString(KEY_AUTO_BACKUP_MODE, mode)
                .putBoolean(KEY_AUTO_BACKUP_CLOUD_WIFI_ONLY, cloudWifiOnly)
                .apply()
            if (!enabled || !cloudEnabled) {
                WorkManager.getInstance(ctx).cancelUniqueWork(UNIQUE_CLOUD_CATCHUP_NAME)
                ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE).edit()
                    .putBoolean(KEY_CLOUD_BACKUP_PENDING, false)
                    .apply()
            }
            schedule(ctx)
        }

        fun scheduleCloudCatchUp(ctx: Context, wifiOnly: Boolean) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                .setRequiresBatteryNotLow(true)
                .build()
            val request = OneTimeWorkRequestBuilder<AutoBackupWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_IS_CLOUD_CATCHUP to true))
                .setInitialDelay(5, TimeUnit.MINUTES)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(
                UNIQUE_CLOUD_CATCHUP_NAME,
                ExistingWorkPolicy.KEEP,
                request
            )
            Log.d(TAG, "Cloud catch-up scheduled, wifiOnly=$wifiOnly")
        }

        internal fun isUnmeteredWifiConnected(ctx: Context): Boolean {
            return try {
                val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                    ?: return false
                val network = cm.activeNetwork ?: return false
                val caps = cm.getNetworkCapabilities(network) ?: return false
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            } catch (_: Exception) {
                false
            }
        }

        internal fun hasExistingLocalBackup(ctx: Context): Boolean {
            return try {
                if (!BackupDefaultDirHelper.hasStoragePermission(ctx)) return false
                val dir = BackupDefaultDirHelper.getDefaultBackupDir(ctx)
                dir.listFiles()?.any { it.isFile && it.name.endsWith(".bak", ignoreCase = true) } == true
            } catch (_: Exception) {
                false
            }
        }

        private fun buildLiteOptions(): BackupOptions = BackupOptions(
            backupAssets = true, backupCategories = true, backupBills = true,
            backupRules = true, backupChatMessages = true, backupChatMedia = false,
            backupSettingsGeneralBasic = true, backupSettingsGeneralAssets = true,
            backupSettingsGeneralCloud = true, backupSettingsDisplayEntries = true,
            backupSettingsDisplayBills = true, backupSettingsDisplayMultiBill = true,
            backupSettingsAiCore = true, backupSettingsAiChat = true,
            backupSettingsBooks = true, backupSettingsAdvancedRuntime = true,
            backupBanners = true
        )

        fun buildFullOptions(): BackupOptions = BackupOptions(
            backupAssets = true, backupCategories = true, backupBills = true,
            backupRules = true, backupChatMessages = true, backupChatMedia = true,
            backupSettingsGeneralBasic = true, backupSettingsGeneralAssets = true,
            backupSettingsGeneralCloud = true, backupSettingsDisplayEntries = true,
            backupSettingsDisplayBills = true, backupSettingsDisplayMultiBill = true,
            backupSettingsAiCore = true, backupSettingsAiChat = true,
            backupSettingsBooks = true, backupSettingsAdvancedRuntime = true,
            backupBanners = true
        )

        private fun readCloudConfig(ctx: Context): CloudBackupConfig? {
            val cloud = CloudBackupCredentials.loadConfig(ctx)
            val password = cloud.password
            if (cloud.url.isBlank() || cloud.user.isBlank() || password.isNullOrBlank()) return null
            return CloudBackupConfig(
                baseUrl = cloud.url,
                username = cloud.user,
                password = password,
                remoteDir = cloud.dir,
                deviceName = cloud.deviceName
            )
        }
    }

    override suspend fun doWork(): Result {
        log("Starting auto backup")
        val ctx = applicationContext

        val sp = ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
        val mode = sp.getString(KEY_AUTO_BACKUP_MODE, "lite") ?: "lite"
        val cloudEnabled = sp.getBoolean(KEY_AUTO_BACKUP_CLOUD_ENABLED, false)
        val cloudWifiOnly = sp.getBoolean(KEY_AUTO_BACKUP_CLOUD_WIFI_ONLY, true)

        val options = if (mode == "full") buildFullOptions() else buildLiteOptions()

        return try {
            withContext(Dispatchers.IO) {
                val snapshotFile = File(ctx.cacheDir, "auto_snapshot_${System.currentTimeMillis()}.bak")
                try {
                    val created = RecoverySnapshotService(ctx, AppDatabase.getDatabase(ctx)).create(
                        outputFile = snapshotFile,
                        policy = options.toContentPolicy()
                    )
                    val contentHash =
                        AutoBackupFingerprint.computeContentHash(created.manifest.modules, mode)
                    val lastLocalHash = sp.getString(KEY_LAST_LOCAL_CONTENT_HASH, null)
                    val lastCloudHash = sp.getString(KEY_LAST_CLOUD_CONTENT_HASH, null)
                    val cloudPending = sp.getBoolean(KEY_CLOUD_BACKUP_PENDING, false)
                    val hasLocal = hasExistingLocalBackup(ctx)
                    val wifiConnected = isUnmeteredWifiConnected(ctx)
                    val plan = AutoBackupFingerprint.plan(
                        contentHash = contentHash,
                        lastLocalHash = lastLocalHash,
                        lastCloudHash = lastCloudHash,
                        hasExistingLocalBackup = hasLocal,
                        cloudEnabled = cloudEnabled,
                        isWifiConnected = wifiConnected,
                        cloudWifiOnly = cloudWifiOnly,
                        cloudPending = cloudPending
                    )
                    val now = System.currentTimeMillis()

                    if (plan.skippedUnchanged) {
                        val result = "数据无变化，无需重复备份"
                        sp.edit()
                            .putLong(KEY_LAST_AUTO_BACKUP_TIME, now)
                            .putString(KEY_LAST_AUTO_BACKUP_RESULT, result)
                            .apply()
                        log("Auto backup skipped: unchanged")
                        return@withContext Result.success()
                    }

                    // Both destinations publish the exact same authenticated encrypted bytes.
                    var localOk = false
                    var localMsg: String
                    if (plan.shouldPublishLocal) {
                        localOk = backupToLocal(ctx, snapshotFile, created.manifest, mode)
                        localMsg = if (localOk) "本地备份成功" else "本地备份失败"
                    } else {
                        localOk = true
                        localMsg = "本地已是最新"
                    }

                    var cloudMsg = ""
                    var cloudAttemptedOk = false
                    var cloudFailedNeedsRetry = false
                    val isCloudCatchUp = inputData.getBoolean(KEY_IS_CLOUD_CATCHUP, false)
                    if (!cloudEnabled) {
                        cloudMsg = ""
                    } else if (plan.shouldMarkCloudPending) {
                        sp.edit().putBoolean(KEY_CLOUD_BACKUP_PENDING, true).apply()
                        if (!isCloudCatchUp) scheduleCloudCatchUp(ctx, cloudWifiOnly)
                        cloudMsg = "等待 Wi-Fi 自动上传云端"
                        if (isCloudCatchUp) cloudFailedNeedsRetry = true
                    } else if (plan.shouldUploadCloud) {
                        val config = readCloudConfig(ctx)
                        if (config != null) {
                            try {
                                backupToCloud(config, snapshotFile, created.manifest, mode)
                                cloudAttemptedOk = true
                                cloudMsg = "云端同步成功"
                                sp.edit()
                                    .putString(KEY_LAST_CLOUD_CONTENT_HASH, contentHash)
                                    .putBoolean(KEY_CLOUD_BACKUP_PENDING, false)
                                    .putLong(KEY_LAST_CLOUD_BACKUP_SUCCESS, now)
                                    .apply()
                            } catch (e: Exception) {
                                cloudMsg = "云端同步失败: ${e.message?.take(50)}"
                                Log.w(TAG, "Cloud backup failed", e)
                                sp.edit().putBoolean(KEY_CLOUD_BACKUP_PENDING, true).apply()
                                if (isCloudCatchUp) {
                                    cloudFailedNeedsRetry = true
                                } else {
                                    scheduleCloudCatchUp(ctx, cloudWifiOnly)
                                }
                            }
                        } else {
                            cloudMsg = "云端未配置，跳过"
                            sp.edit().putBoolean(KEY_CLOUD_BACKUP_PENDING, true).apply()
                        }
                    } else {
                        cloudMsg = "云端已是最新"
                    }

                    val result = buildString {
                        append(localMsg)
                        if (cloudEnabled) append("；$cloudMsg")
                    }
                    val resultEditor = sp.edit()
                        .putLong(KEY_LAST_AUTO_BACKUP_TIME, now)
                        .putString(KEY_LAST_AUTO_BACKUP_RESULT, result)
                    if (plan.shouldPublishLocal && localOk) {
                        resultEditor.putString(KEY_LAST_LOCAL_CONTENT_HASH, contentHash)
                        resultEditor.putLong(KEY_LAST_LOCAL_BACKUP_SUCCESS, now)
                    }
                    resultEditor.apply()

                    log("Auto backup completed: $result")
                    if (isCloudCatchUp && cloudFailedNeedsRetry) {
                        Result.retry()
                    } else {
                        val localSucceeded = localOk
                        val cloudSucceeded = cloudEnabled && plan.shouldUploadCloud && cloudAttemptedOk
                        val localNotNeeded = !plan.shouldPublishLocal
                        if (localSucceeded || localNotNeeded || cloudSucceeded) {
                            Result.success()
                        } else {
                            Result.retry()
                        }
                    }
                } finally {
                    snapshotFile.delete()
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Auto backup failed", e)
            val sp2 = ctx.getSharedPreferences(BACKUP_PREFS, Context.MODE_PRIVATE)
            val message = if (e is BackupPasswordKeyUnavailableException) {
                "等待用户设置备份密码"
            } else {
                "备份异常: ${e.message?.take(50)}"
            }
            sp2.edit()
                .putLong(KEY_LAST_AUTO_BACKUP_TIME, System.currentTimeMillis())
                .putString(KEY_LAST_AUTO_BACKUP_RESULT, message)
                .apply()
            Result.retry()
        }
    }

    private suspend fun backupToLocal(
        ctx: Context,
        snapshotFile: File,
        manifest: BackupV2Manifest,
        mode: String
    ): Boolean {
        // Automatic backups always use the same canonical root directory as the manual Backup
        // action. Historical SAF preferences are deliberately ignored.
        return backupToDefaultDir(ctx, snapshotFile, manifest, mode)
    }

    /** 备份到唯一的 app-specific `files/backups/` 目录。 */
    private suspend fun backupToDefaultDir(
        ctx: Context,
        snapshotFile: File,
        manifest: BackupV2Manifest,
        mode: String
    ): Boolean {
        if (!BackupDefaultDirHelper.hasStoragePermission(ctx)) {
            log("Root backup directory permission is not granted")
            return false
        }
        val dir = try {
            BackupDefaultDirHelper.getDefaultBackupDir(ctx)
        } catch (error: Exception) {
            Log.e(TAG, "Private backup directory unavailable", error)
            return false
        }
        if (!dir.exists() && !dir.mkdirs()) {
            log("Cannot create default backup directory: ${dir.absolutePath}")
            return false
        }

        return try {
            val published = LocalBackupPublisher.publish(
                sourceFile = snapshotFile,
                targetDirectory = dir,
                deviceName = android.os.Build.MODEL ?: "android",
                mode = mode,
                createdAt = Instant.ofEpochMilli(manifest.createdAt),
                backupId = manifest.backupId,
                validate = { file ->
                    check(BackupFileFormatDetector.detect(file) == BackupFileFormat.V3_PASSWORD)
                }
            )
            runCatching { LocalBackupHistory.cleanup(dir) }
                .onFailure { Log.w(TAG, "Local backup retention cleanup failed", it) }
            log("Local backup saved to default dir: ${published.file.absolutePath}")
            true
        } catch (e: Exception) {
            Log.e(TAG, "Default dir local backup failed", e)
            false
        }
    }

    private suspend fun backupToCloud(
        config: CloudBackupConfig,
        snapshotFile: File,
        manifest: BackupV2Manifest,
        mode: String
    ) {
        WebDavCooldownStore.throwIfCoolingDown(applicationContext, config.baseUrl, config.username)
        try {
            val fileName = BackupArtifactNames.create(
                deviceName = config.deviceName,
                mode = mode,
                createdAt = Instant.ofEpochMilli(manifest.createdAt),
                backupId = manifest.backupId
            )
            WebDavClient.uploadBackup(config, fileName, snapshotFile)
            runCatching { WebDavClient.cleanupBackupHistory(config) }
            log("Cloud backup uploaded: $fileName")
        } catch (e: WebDavTransportException) {
            runCatching {
                WebDavCooldownStore.record(
                    applicationContext, config.baseUrl, config.username,
                    e.statusCode, e.retryAfterMillis
                )
            }
            throw e
        }
    }

    private fun BackupOptions.toContentPolicy(): BackupContentPolicy {
        val dataModules = linkedSetOf<String>()
        if (backupAssets) dataModules += BackupModuleId.ASSETS
        if (backupCategories) dataModules += BackupModuleId.CATEGORIES
        if (backupBills) dataModules += setOf(
            BackupModuleId.BILLS,
            BackupModuleId.DELETED_BILLS,
            BackupModuleId.INVESTMENT_LOTS
        )
        if (backupRules) dataModules += BackupModuleId.RULES
        if (backupChatMessages) dataModules += BackupModuleId.CHAT_MESSAGES
        dataModules += setOf(BackupModuleId.BUDGETS, BackupModuleId.RECURRING_PATTERNS)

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

    private fun log(message: String) {
        Log.d(TAG, message)
        Logger.d(applicationContext, TAG, message)
    }
}
