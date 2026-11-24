package com.taostudio.tapaccounting

import android.view.View
import android.widget.ImageView
import android.widget.RadioGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.checkbox.MaterialCheckBox
import com.taostudio.tapaccounting.data.backup.BackupDefaultDirHelper

internal enum class BackupPreset { LITE, FULL, CUSTOM }

/**
 * 备份配置区的 View 绑定：预设、模块勾选、目标目录提示。
 * 只读写布局，不执行备份/恢复逻辑。
 */
internal class BackupSectionBinder(private val activity: BackupActivity) {
    private val appContext = activity.applicationContext

    fun setupBackupPresetUi() {
        val rgPreset = activity.findViewById<RadioGroup>(R.id.rg_backup_preset)
        rgPreset.setOnCheckedChangeListener { _, checkedId ->
            val preset = when (checkedId) {
                R.id.rb_backup_preset_full -> BackupPreset.FULL
                R.id.rb_backup_preset_custom -> BackupPreset.CUSTOM
                else -> BackupPreset.LITE
            }
            applyBackupPreset(preset)
        }
        applyBackupPreset(BackupPreset.LITE)
        val assets = activity.findViewById<MaterialCheckBox>(R.id.cb_assets)
        val bills = activity.findViewById<MaterialCheckBox>(R.id.cb_bills)
        bills.setOnCheckedChangeListener { _, checked ->
            if (checked) assets.isChecked = true
        }
        assets.setOnCheckedChangeListener { _, checked ->
            if (!checked && bills.isChecked) bills.isChecked = false
        }
    }

    fun applyBackupPreset(preset: BackupPreset) {
        val showCustom = preset == BackupPreset.CUSTOM
        val visibility = if (showCustom) View.VISIBLE else View.GONE
        activity.findViewById<View>(R.id.group_backup_core).visibility = visibility
        activity.findViewById<View>(R.id.group_backup_chat).visibility = visibility
        activity.findViewById<View>(R.id.group_backup_settings).visibility = visibility

        fun setAll(value: Boolean) {
            activity.findViewById<MaterialCheckBox>(R.id.cb_assets).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_categories).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_bills).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_rules).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_chat_messages).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_chat_media).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_general_basic).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_general_assets).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_general_cloud).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_display_entries).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_display_bills).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_display_multibill).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_ai_core).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_ai_chat).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_books).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_settings_advanced_runtime).isChecked = value
            activity.findViewById<MaterialCheckBox>(R.id.cb_banners).isChecked = value
        }

        val hint = activity.findViewById<TextView>(R.id.tv_backup_preset_hint)
        when (preset) {
            BackupPreset.LITE -> {
                setAll(true)
                activity.findViewById<MaterialCheckBox>(R.id.cb_chat_media).isChecked = false
                hint.text = activity.getString(R.string.backup_lite_hint)
            }
            BackupPreset.FULL -> {
                setAll(true)
                hint.text = activity.getString(R.string.backup_full_hint)
            }
            BackupPreset.CUSTOM -> {
                hint.text = activity.getString(R.string.backup_custom_hint)
            }
        }
    }

    fun collectBackupOptions(): BackupOptions {
        return BackupOptions(
            backupAssets = activity.findViewById<MaterialCheckBox>(R.id.cb_assets).isChecked,
            backupCategories = activity.findViewById<MaterialCheckBox>(R.id.cb_categories).isChecked,
            backupBills = activity.findViewById<MaterialCheckBox>(R.id.cb_bills).isChecked,
            backupRules = activity.findViewById<MaterialCheckBox>(R.id.cb_rules).isChecked,
            backupChatMessages = activity.findViewById<MaterialCheckBox>(R.id.cb_chat_messages).isChecked,
            backupChatMedia = activity.findViewById<MaterialCheckBox>(R.id.cb_chat_media).isChecked,
            backupSettingsGeneralBasic = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_general_basic).isChecked,
            backupSettingsGeneralAssets = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_general_assets).isChecked,
            backupSettingsGeneralCloud = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_general_cloud).isChecked,
            backupSettingsDisplayEntries = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_display_entries).isChecked,
            backupSettingsDisplayBills = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_display_bills).isChecked,
            backupSettingsDisplayMultiBill = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_display_multibill).isChecked,
            backupSettingsAiCore = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_ai_core).isChecked,
            backupSettingsAiChat = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_ai_chat).isChecked,
            backupSettingsBooks = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_books).isChecked,
            backupSettingsAdvancedRuntime = activity.findViewById<MaterialCheckBox>(R.id.cb_settings_advanced_runtime).isChecked,
            backupBanners = activity.findViewById<MaterialCheckBox>(R.id.cb_banners).isChecked
        )
    }

    fun updateBackupModeHint() {
        val tv = activity.findViewById<TextView>(R.id.tv_backup_mode_hint)
        val defaultDir = runCatching { BackupDefaultDirHelper.getDefaultBackupDir(appContext) }.getOrNull()
        tv.text = when {
            defaultDir == null -> activity.getString(R.string.backup_private_dir_unavailable)
            !BackupDefaultDirHelper.hasStoragePermission(appContext) ->
                activity.getString(R.string.backup_public_dir_permission_needed, defaultDir.absolutePath)
            defaultDir.exists() -> activity.getString(R.string.backup_private_dir_hint, defaultDir.absolutePath)
            else -> activity.getString(R.string.backup_private_dir_not_exists, defaultDir.absolutePath)
        }
    }

    fun updateBackupProtectionHint() {
        activity.findViewById<TextView>(R.id.tv_backup_portable_hint).text = activity.getString(
            if (hasUsableBackupPasswordKey(appContext)) {
                R.string.backup_password_configured_desc
            } else {
                R.string.backup_password_unconfigured_desc
            }
        )
    }

    fun currentBackupModeTag(): String =
        when (activity.findViewById<RadioGroup>(R.id.rg_backup_preset).checkedRadioButtonId) {
            R.id.rb_backup_preset_full -> "full"
            R.id.rb_backup_preset_custom -> "custom"
            else -> "lite"
        }

    fun setupCleanupButtons() {
        val dangerToggle = activity.findViewById<View>(R.id.layout_danger_toggle)
        val dangerContent = activity.findViewById<View>(R.id.layout_danger_content)
        val dangerChevron = activity.findViewById<ImageView>(R.id.iv_danger_chevron)
        dangerToggle?.setOnClickListener {
            val expand = dangerContent.visibility != View.VISIBLE
            dangerContent.visibility = if (expand) View.VISIBLE else View.GONE
            dangerChevron?.animate()?.rotation(if (expand) 90f else 0f)?.setDuration(150)?.start()
        }
        activity.findViewById<MaterialButton>(R.id.btn_cleanup_by_date).setOnClickListener {
            activity.showDateRangeCleanupDialog()
        }
        activity.findViewById<MaterialButton>(R.id.btn_cleanup_by_book).setOnClickListener {
            activity.showBookCleanupDialog()
        }
        activity.findViewById<MaterialButton>(R.id.btn_cleanup_all).setOnClickListener {
            activity.showCleanupAllDialog()
        }
    }
}
