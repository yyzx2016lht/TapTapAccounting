package com.taostudio.tapaccounting

import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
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
    private var currentPreset: BackupPreset = BackupPreset.LITE

    fun setupBackupPresetUi() {
        val segLite = activity.findViewById<TextView>(R.id.seg_backup_preset_lite)
        val segFull = activity.findViewById<TextView>(R.id.seg_backup_preset_full)
        val segCustom = activity.findViewById<TextView>(R.id.seg_backup_preset_custom)

        val segments = listOf(
            BackupPreset.LITE to segLite,
            BackupPreset.FULL to segFull,
            BackupPreset.CUSTOM to segCustom
        )
        segments.forEach { (preset, view) ->
            view.setOnClickListener {
                if (currentPreset != preset) {
                    applyBackupPreset(preset)
                }
            }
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
        currentPreset = preset
        updatePresetSegmentStyle(preset)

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
                hint.text = activity.getString(R.string.backup_preset_lite_one_line)
            }
            BackupPreset.FULL -> {
                setAll(true)
                hint.text = activity.getString(R.string.backup_preset_full_one_line)
            }
            BackupPreset.CUSTOM -> {
                hint.text = activity.getString(R.string.backup_preset_custom_one_line)
            }
        }
    }

    private fun updatePresetSegmentStyle(selectedPreset: BackupPreset) {
        val segments = listOf(
            BackupPreset.LITE to activity.findViewById<TextView>(R.id.seg_backup_preset_lite),
            BackupPreset.FULL to activity.findViewById<TextView>(R.id.seg_backup_preset_full),
            BackupPreset.CUSTOM to activity.findViewById<TextView>(R.id.seg_backup_preset_custom)
        )
        segments.forEach { (preset, view) ->
            val selected = preset == selectedPreset
            applySegmentedPillStyle(view, selected)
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
                activity.getString(R.string.backup_dir_permission_short)
            else -> defaultDir.absolutePath
        }
    }

    fun updateBackupProtectionHint() {
        val badge = activity.findViewById<TextView>(R.id.tv_backup_encryption_badge)
        val configured = hasUsableBackupPasswordKey(appContext)
        badge.setText(if (configured) R.string.backup_encrypted_badge else R.string.backup_unencrypted_badge)
        badge.setBackgroundResource(if (configured) R.drawable.bg_ai_pill_ok else R.drawable.bg_ai_pill_warn)
        badge.setTextColor(
            ContextCompat.getColor(
                activity,
                if (configured) R.color.success_color else R.color.warning_color
            )
        )
        activity.findViewById<MaterialButton?>(R.id.btn_manage_backup_password)?.setText(
            if (configured) R.string.backup_password_manage_reset else R.string.backup_password_manage_setup
        )
    }

    fun currentBackupModeTag(): String =
        when (currentPreset) {
            BackupPreset.FULL -> "full"
            BackupPreset.CUSTOM -> "custom"
            BackupPreset.LITE -> "lite"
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

internal fun applySegmentedPillStyle(view: TextView, selected: Boolean) {
    val context = view.context
    if (selected) {
        view.setBackgroundResource(R.drawable.bg_segmented_pill_active)
        view.setTextColor(ContextCompat.getColor(context, R.color.text_primary))
        view.setTypeface(null, Typeface.BOLD)
    } else {
        view.setBackgroundColor(Color.TRANSPARENT)
        view.setTextColor(ContextCompat.getColor(context, R.color.text_secondary))
        view.setTypeface(null, Typeface.NORMAL)
    }
}
