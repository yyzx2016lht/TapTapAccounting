package com.taostudio.tapaccounting

import android.content.Context
import android.util.Log
import android.view.View
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.taostudio.tapaccounting.data.backup.AutoBackupWorker
import com.taostudio.tapaccounting.data.backup.BackupArtifactNames
import com.taostudio.tapaccounting.data.backup.CloudBackupConfig
import com.taostudio.tapaccounting.data.backup.CloudBackupCredentials
import com.taostudio.tapaccounting.data.backup.CloudBackupEntry
import com.taostudio.tapaccounting.data.backup.CloudWebDavPresets
import com.taostudio.tapaccounting.data.backup.WebDavClient
import com.taostudio.tapaccounting.data.backup.WebDavCooldownStore
import com.taostudio.tapaccounting.data.backup.WebDavTransportException
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * WebDAV 云端备份与自动备份设置。
 *
 * 网络与文件 IO 全部在 IO 线程并使用 application context；结果回到仍存活的 Activity 再提示。
 */
internal class BackupWebDavSyncService(
    private val activity: BackupActivity,
    private val crypto: BackupCryptoExportService
) {
    private val appContext: Context = activity.applicationContext

    private var selectedIntervalHours: Int = 12
    private var selectedAutoMode: String = "lite"

    fun setupAutoBackupUi() {
        val rowToggle = activity.findViewById<View>(R.id.row_auto_backup_toggle)
        val rowAutoCloud = activity.findViewById<View>(R.id.row_auto_cloud_sync)
        val rowWifiOnly = activity.findViewById<View>(R.id.row_auto_cloud_wifi_only)
        val dividerWifiOnly = activity.findViewById<View>(R.id.divider_auto_cloud_wifi)
        val switchEnabled = activity.findViewById<SwitchMaterial>(R.id.switch_auto_backup)
        val switchCloud = activity.findViewById<SwitchMaterial>(R.id.switch_auto_cloud)
        val switchWifiOnly = activity.findViewById<SwitchMaterial>(R.id.switch_auto_cloud_wifi_only)
        val groupOptions = activity.findViewById<View>(R.id.group_auto_backup_options)
        val segInterval6h = activity.findViewById<TextView>(R.id.seg_interval_6h)
        val segInterval12h = activity.findViewById<TextView>(R.id.seg_interval_12h)
        val segInterval24h = activity.findViewById<TextView>(R.id.seg_interval_24h)
        val segModeLite = activity.findViewById<TextView>(R.id.seg_auto_mode_lite)
        val segModeFull = activity.findViewById<TextView>(R.id.seg_auto_mode_full)

        // Load saved settings
        val enabled = AutoBackupWorker.isEnabled(appContext)
        val intervalHours = AutoBackupWorker.getIntervalHours(appContext)
        val cloudEnabled = AutoBackupWorker.isCloudEnabled(appContext)
        val cloudWifiOnly = AutoBackupWorker.isCloudWifiOnly(appContext)
        val mode = AutoBackupWorker.getBackupMode(appContext)

        selectedIntervalHours = when (intervalHours) {
            6 -> 6
            24 -> 24
            else -> 12
        }
        selectedAutoMode = if (mode == "full") "full" else "lite"

        switchEnabled.isChecked = enabled
        switchCloud.isChecked = cloudEnabled
        switchWifiOnly.isChecked = cloudWifiOnly
        groupOptions.visibility = if (enabled) View.VISIBLE else View.GONE
        val wifiRowVisible = enabled && cloudEnabled
        rowWifiOnly.visibility = if (wifiRowVisible) View.VISIBLE else View.GONE
        dividerWifiOnly.visibility = if (wifiRowVisible) View.VISIBLE else View.GONE

        fun renderIntervalSegments() {
            applySegmentedPillStyle(segInterval6h, selectedIntervalHours == 6)
            applySegmentedPillStyle(segInterval12h, selectedIntervalHours == 12)
            applySegmentedPillStyle(segInterval24h, selectedIntervalHours == 24)
        }

        fun renderModeSegments() {
            applySegmentedPillStyle(segModeLite, selectedAutoMode != "full")
            applySegmentedPillStyle(segModeFull, selectedAutoMode == "full")
        }

        renderIntervalSegments()
        renderModeSegments()

        listOf(6 to segInterval6h, 12 to segInterval12h, 24 to segInterval24h).forEach { (hours, view) ->
            view.setOnClickListener {
                if (selectedIntervalHours != hours) {
                    selectedIntervalHours = hours
                    renderIntervalSegments()
                    saveAutoBackupSettings()
                }
            }
        }
        listOf("lite" to segModeLite, "full" to segModeFull).forEach { (targetMode, view) ->
            view.setOnClickListener {
                if (selectedAutoMode != targetMode) {
                    selectedAutoMode = targetMode
                    renderModeSegments()
                    saveAutoBackupSettings()
                }
            }
        }

        rowToggle.setOnClickListener { switchEnabled.performClick() }
        rowAutoCloud.setOnClickListener { switchCloud.performClick() }
        rowWifiOnly.setOnClickListener { switchWifiOnly.performClick() }

        switchEnabled.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked && !hasUsableBackupPasswordKey(appContext)) {
                switchEnabled.isChecked = false
                activity.ensureBackupPasswordReady { switchEnabled.isChecked = true }
                return@setOnCheckedChangeListener
            }
            groupOptions.visibility = if (isChecked) View.VISIBLE else View.GONE
            val showWifi = isChecked && switchCloud.isChecked
            rowWifiOnly.visibility = if (showWifi) View.VISIBLE else View.GONE
            dividerWifiOnly.visibility = if (showWifi) View.VISIBLE else View.GONE
            saveAutoBackupSettings()
        }
        switchCloud.setOnCheckedChangeListener { _, isChecked ->
            val showWifi = switchEnabled.isChecked && isChecked
            rowWifiOnly.visibility = if (showWifi) View.VISIBLE else View.GONE
            dividerWifiOnly.visibility = if (showWifi) View.VISIBLE else View.GONE
            saveAutoBackupSettings()
        }
        switchWifiOnly.setOnCheckedChangeListener { _, _ -> saveAutoBackupSettings() }

        updateAutoBackupStatus()
    }

    fun saveAutoBackupSettings() {
        val enabled = activity.findViewById<SwitchMaterial>(R.id.switch_auto_backup).isChecked
        val cloudEnabled = activity.findViewById<SwitchMaterial>(R.id.switch_auto_cloud).isChecked
        val cloudWifiOnly = activity.findViewById<SwitchMaterial>(R.id.switch_auto_cloud_wifi_only).isChecked
        AutoBackupWorker.saveSettings(
            appContext,
            enabled,
            selectedIntervalHours,
            cloudEnabled,
            selectedAutoMode,
            cloudWifiOnly
        )
        updateAutoBackupStatus()
    }

    fun updateAutoBackupStatus() {
        val tv = activity.findViewById<TextView>(R.id.tv_auto_backup_status)
        if (!AutoBackupWorker.isEnabled(appContext)) {
            tv.text = activity.getString(R.string.auto_backup_disabled)
            return
        }
        if (!hasUsableBackupPasswordKey(appContext)) {
            tv.text = activity.getString(R.string.auto_backup_waiting_for_password)
            return
        }
        val lastTime = AutoBackupWorker.getLastBackupTime(appContext)
        val lastResult = AutoBackupWorker.getLastBackupResult(appContext)
        val interval = AutoBackupWorker.getIntervalHours(appContext)
        val mode = if (AutoBackupWorker.getBackupMode(appContext) == "full") activity.getString(R.string.backup_full) else activity.getString(R.string.backup_lite)
        val cloud = if (AutoBackupWorker.isCloudEnabled(appContext)) activity.getString(R.string.auto_backup_cloud_suffix) else ""

        tv.text = if (lastTime > 0) {
            val sdf = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
            activity.getString(R.string.backup_status_with_history_fmt, sdf.format(Date(lastTime)), lastResult, interval, mode, cloud)
        } else {
            activity.getString(R.string.backup_status_no_history_fmt, interval, mode, cloud)
        }
    }

    fun setupCloudSettingsUi() {
        loadCloudSettings()
        activity.findViewById<MaterialButton>(R.id.btn_choose_cloud_preset)?.setOnClickListener {
            val presets = CloudWebDavPresets.all
            val names = presets.map { it.displayName }.toTypedArray()
            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.cloud_preset_title)
                .setItems(names) { _, which ->
                    val preset = presets[which]
                    val urlView = activity.findViewById<EditText>(R.id.et_webdav_url)
                    if (preset.defaultUrl.isNotBlank()) {
                        urlView.setText(preset.defaultUrl)
                    } else if (urlView.text.toString().trim() in presets.map { it.defaultUrl }) {
                        urlView.setText("")
                    }
                    urlView.hint = preset.urlHint
                    activity.findViewById<TextView>(R.id.tv_cloud_preset_guide)?.apply {
                        text = preset.guide
                        visibility = View.VISIBLE
                    }
                    saveCloudSettings()
                }
                .setNegativeButton(R.string.cancel, null)
                .create()
            OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, cancelOnTouchOutside = true, useSolidPanelBackground = true)
        }
        activity.findViewById<MaterialButton>(R.id.btn_save_cloud_settings).setOnClickListener {
            saveCloudSettings()
            Utils.toast(activity, activity.getString(R.string.cloud_saved))
        }
        activity.findViewById<MaterialButton>(R.id.btn_test_cloud_connection).setOnClickListener {
            saveCloudSettings()
            val config = readCloudConfigOrToast() ?: return@setOnClickListener
            activity.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    withCooldown(config.baseUrl, config.username) {
                        WebDavClient.testConnection(config)
                    }
                    withContext(Dispatchers.Main) {
                        activity.runOnUiIfAlive {
                            Utils.toast(activity, activity.getString(R.string.connection_success))
                        }
                    }
                } catch (e: Exception) {
                    Log.e("BackupActivity", "测试云端连接失败", e)
                    withContext(Dispatchers.Main) {
                        activity.runOnUiIfAlive {
                            Utils.toast(activity, activity.getString(R.string.cloud_test_failed_fmt, rootCauseMessage(e)))
                        }
                    }
                }
            }
        }
        activity.findViewById<MaterialButton>(R.id.btn_manual_upload).setOnClickListener {
            saveCloudSettings()
            val config = readCloudConfigOrToast() ?: return@setOnClickListener
            val options = activity.binder.collectBackupOptions()
            val modeTag = activity.binder.currentBackupModeTag()
            if (!options.hasAnyModuleSelected()) {
                Utils.toast(activity, activity.getString(R.string.select_module))
                return@setOnClickListener
            }
            activity.ensureBackupPasswordReady { performCloudUpload(config, options, modeTag) }
        }
        activity.findViewById<MaterialButton>(R.id.btn_manual_download).setOnClickListener {
            saveCloudSettings()
            val config = readCloudConfigOrToast() ?: return@setOnClickListener
            performCloudDownload(config)
        }
        activity.findViewById<View>(R.id.btn_show_cleanup_policy).setOnClickListener {
            val dialog = AlertDialog.Builder(activity)
                .setTitle(R.string.cloud_retention_title)
                .setMessage(activity.getString(R.string.backup_retain_policy_desc))
                .setPositiveButton(R.string.i_know, null)
                .create()
            OverlayDialogs.showPageCenterDialog(dialog = dialog, ctx = activity, cancelOnTouchOutside = true, useSolidPanelBackground = true)
        }
    }

    fun saveCloudSettings() {
        val password = activity.findViewById<EditText>(R.id.et_webdav_pass).text?.toString().orEmpty()
        val device = activity.findViewById<EditText>(R.id.et_device_name).text?.toString().orEmpty().trim()
        appContext.getSharedPreferences(CloudBackupCredentials.PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(CloudBackupCredentials.KEY_WEBDAV_URL, activity.findViewById<EditText>(R.id.et_webdav_url).text?.toString().orEmpty().trim())
            .putString(CloudBackupCredentials.KEY_WEBDAV_USER, activity.findViewById<EditText>(R.id.et_webdav_user).text?.toString().orEmpty().trim())
            .putString(CloudBackupCredentials.KEY_WEBDAV_DIR, activity.findViewById<EditText>(R.id.et_webdav_dir).text?.toString().orEmpty().trim())
            .putString(CloudBackupCredentials.KEY_DEVICE_NAME, device)
            .putString(CloudBackupCredentials.LEGACY_KEY_DEVICE_NAME, device)
            .apply()
        CloudBackupCredentials.savePassword(appContext, password)
    }

    fun loadCloudSettings() {
        val config = CloudBackupCredentials.loadConfig(appContext)
        activity.findViewById<EditText>(R.id.et_webdav_url).setText(config.url)
        activity.findViewById<EditText>(R.id.et_webdav_user).setText(config.user)
        val passField = activity.findViewById<EditText>(R.id.et_webdav_pass)
        passField.setText(config.password ?: "")
        passField.setHint(
            if (CloudBackupCredentials.hasUnreadableEncryptedPassword(appContext)) {
                R.string.hint_webdav_password_unreadable
            } else {
                R.string.hint_webdav_password
            }
        )
        activity.findViewById<EditText>(R.id.et_webdav_dir).setText(config.dir)
        activity.findViewById<EditText>(R.id.et_device_name).setText(config.deviceName)
    }

    fun readCloudConfigOrToast(): CloudBackupConfig? {
        val url = activity.findViewById<EditText>(R.id.et_webdav_url).text?.toString().orEmpty().trim()
        val user = activity.findViewById<EditText>(R.id.et_webdav_user).text?.toString().orEmpty().trim()
        val pass = activity.findViewById<EditText>(R.id.et_webdav_pass).text?.toString().orEmpty()
        val dir = normalizeWebDavRemoteDir(activity.findViewById<EditText>(R.id.et_webdav_dir).text?.toString().orEmpty())
        val device = normalizeWebDavDeviceName(activity.findViewById<EditText>(R.id.et_device_name).text?.toString().orEmpty())

        return when {
            url.isBlank() -> {
                Utils.toast(activity, activity.getString(R.string.input_webdav_url))
                null
            }
            user.isBlank() -> {
                Utils.toast(activity, activity.getString(R.string.input_webdav_account))
                null
            }
            pass.isBlank() -> {
                Utils.toast(
                    activity,
                    activity.getString(
                        if (CloudBackupCredentials.hasUnreadableEncryptedPassword(appContext)) {
                            R.string.webdav_password_unreadable
                        } else {
                            R.string.input_webdav_password
                        }
                    )
                )
                null
            }
            else -> CloudBackupConfig(
                baseUrl = url,
                username = user,
                password = pass,
                remoteDir = dir,
                deviceName = device
            )
        }
    }

    fun performCloudUpload(
        config: CloudBackupConfig,
        options: BackupOptions,
        modeTag: String
    ) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val tempFile = File(appContext.cacheDir, "temp_cloud_upload_$ts.bak")
            try {
                val fileName = withCooldown(config.baseUrl, config.username) {
                    val created = crypto.buildArchive(tempFile, options)
                    val name = BackupArtifactNames.create(
                        deviceName = config.deviceName,
                        mode = modeTag,
                        createdAt = Instant.ofEpochMilli(created.manifest.createdAt),
                        backupId = created.manifest.backupId
                    )
                    WebDavClient.uploadBackup(config, name, tempFile)
                    runCatching { WebDavClient.cleanupBackupHistory(config) }
                    name
                }
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.uploaded_fmt, fileName))
                    }
                }
            } catch (e: Exception) {
                Log.e("BackupActivity", "云端上传失败", e)
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.cloud_upload_failed_fmt, rootCauseMessage(e)))
                    }
                }
            } finally {
                runCatching { tempFile.delete() }
            }
        }
    }

    fun performCloudDownload(config: CloudBackupConfig) {
        activity.lifecycleScope.launch {
            try {
                val entries = withContext(Dispatchers.IO) {
                    withCooldown(config.baseUrl, config.username) {
                        WebDavClient.listAllBackups(config)
                    }
                }
                if (entries.isEmpty()) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.cloud_no_backup))
                    }
                    return@launch
                }
                showCloudBackupOptions(config, entries)
            } catch (e: Exception) {
                Log.e("BackupActivity", "读取云端备份历史失败", e)
                activity.runOnUiIfAlive {
                    Utils.toast(activity, activity.getString(R.string.cloud_list_failed_fmt, rootCauseMessage(e)))
                }
            }
        }
    }

    private fun showCloudBackupOptions(config: CloudBackupConfig, entries: List<CloudBackupEntry>) {
        val labels = entries.map(::cloudBackupLabel).toTypedArray()
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.choose_cloud_backup)
            .setItems(labels) { _, which -> showCloudEntryActions(config, entries[which]) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = activity,
            widthRatio = 0.95f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
    }

    private fun showCloudEntryActions(config: CloudBackupConfig, entry: CloudBackupEntry) {
        val actions = arrayOf(
            activity.getString(R.string.cloud_action_download_restore),
            activity.getString(R.string.cloud_action_delete)
        )
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.cloud_entry_options_title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> downloadCloudBackup(config, entry)
                    else -> confirmDeleteCloudBackup(config, entry)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = activity,
            widthRatio = 0.92f,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true
        )
    }

    private fun confirmDeleteCloudBackup(config: CloudBackupConfig, entry: CloudBackupEntry) {
        val dialog = AlertDialog.Builder(activity)
            .setTitle(R.string.cloud_delete_confirm_title)
            .setMessage(activity.getString(R.string.cloud_delete_confirm_message_fmt, entry.name))
            .setPositiveButton(R.string.delete, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = activity,
            widthRatio = 0.92f,
            cancelOnTouchOutside = false,
            useSolidPanelBackground = true
        )
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            dialog.dismiss()
            activity.lifecycleScope.launch(Dispatchers.IO) {
                try {
                    withCooldown(config.baseUrl, config.username) {
                        WebDavClient.deleteBackup(config, entry)
                    }
                    val remainingResult = runCatching {
                        withCooldown(config.baseUrl, config.username) {
                            WebDavClient.listAllBackups(config)
                        }
                    }
                    withContext(Dispatchers.Main) {
                        activity.runOnUiIfAlive {
                            Utils.toast(activity, activity.getString(R.string.cloud_deleted))
                            remainingResult.onSuccess { remaining ->
                                if (remaining.isNotEmpty()) {
                                    showCloudBackupOptions(config, remaining)
                                }
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e("BackupActivity", "删除云端备份失败", e)
                    withContext(Dispatchers.Main) {
                        activity.runOnUiIfAlive {
                            Utils.toast(activity, activity.getString(R.string.cloud_delete_failed_fmt, rootCauseMessage(e)))
                        }
                    }
                }
            }
        }
    }

    fun cloudBackupLabel(entry: CloudBackupEntry): String {
        val device = entry.deviceName?.takeIf(String::isNotBlank)
            ?: activity.getString(R.string.cloud_legacy_root)
        val size = entry.contentLength?.takeIf { it > 0L }?.let {
            String.format(Locale.getDefault(), " · %.1f MB", it / (1024.0 * 1024.0))
        }.orEmpty()
        return "$device · ${entry.timestamp}\n${entry.mode.uppercase(Locale.getDefault())}$size"
    }

    private fun downloadCloudBackup(config: CloudBackupConfig, entry: CloudBackupEntry) {
        activity.lifecycleScope.launch(Dispatchers.IO) {
            val tempFile = File(appContext.cacheDir, "temp_cloud_restore_${UUID.randomUUID()}.bak")
            try {
                withCooldown(config.baseUrl, config.username) {
                    WebDavClient.downloadBackup(config, entry, tempFile)
                }
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.downloaded_fmt, entry.name))
                    }
                }
                activity.showRestoreDialogFromFile(tempFile)
            } catch (e: Exception) {
                tempFile.delete()
                Log.e("BackupActivity", "下载云端备份失败", e)
                withContext(Dispatchers.Main) {
                    activity.runOnUiIfAlive {
                        Utils.toast(activity, activity.getString(R.string.cloud_download_failed_fmt, rootCauseMessage(e)))
                    }
                }
            }
        }
    }

    private inline fun <T> withCooldown(url: String, user: String, block: () -> T): T {
        WebDavCooldownStore.throwIfCoolingDown(appContext, url, user)
        return try {
            block()
        } catch (e: WebDavTransportException) {
            runCatching {
                WebDavCooldownStore.record(appContext, url, user, e.statusCode, e.retryAfterMillis)
            }
            throw e
        }
    }
}

internal fun normalizeWebDavRemoteDir(raw: String): String = raw.trim().ifBlank { "TapAccount" }

internal fun normalizeWebDavDeviceName(raw: String): String = raw.trim().ifBlank { "device" }
