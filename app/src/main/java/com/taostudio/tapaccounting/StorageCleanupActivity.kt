package com.taostudio.tapaccounting

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.materialswitch.MaterialSwitch
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.ui.widget.SecondaryPageHeaderView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class StorageCleanupActivity : AppCompatActivity() {

    private lateinit var switchOlder30: MaterialSwitch
    private lateinit var tvTotalSize: TextView
    private lateinit var tvTotalCount: TextView
    private lateinit var layoutCategories: LinearLayout
    private lateinit var layoutCleanupBar: View
    private lateinit var tvBarTitle: TextView
    private lateinit var tvBarSubtitle: TextView
    private lateinit var btnCleanupDo: MaterialButton

    private var latestGroups: Map<StorageCleanupCategory, StorageCleanupGroup> = emptyMap()
    private val defaultCleanableCategories = setOf(
        StorageCleanupCategory.VOICE,
        StorageCleanupCategory.IMAGES,
        StorageCleanupCategory.SCREEN_CAPTURES,
        StorageCleanupCategory.TEMP_CACHE
    )
    private val selectedCategories = linkedSetOf<StorageCleanupCategory>()
    private val userDeselectedCategories = mutableSetOf<StorageCleanupCategory>()
    private val userSelectedCategories = mutableSetOf<StorageCleanupCategory>()
    private var isSyncingCheckboxes = false
    private val categoryRows = linkedMapOf<StorageCleanupCategory, CategoryRowViews>()

    private data class CategoryRowViews(
        val card: MaterialCardView,
        val checkbox: MaterialCheckBox,
        val icon: ImageView,
        val title: TextView,
        val size: TextView,
        val count: TextView,
        val progress: ProgressBar
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_storage_cleanup)

        findViewById<SecondaryPageHeaderView>(R.id.secondary_header).applyEdgeToEdge(window)
        findViewById<ImageView>(R.id.btn_back).setOnClickListener { finish() }
        switchOlder30 = findViewById(R.id.switch_older_30)
        tvTotalSize = findViewById(R.id.tv_cleanup_total_size)
        tvTotalCount = findViewById(R.id.tv_cleanup_total_count)
        layoutCategories = findViewById(R.id.layout_cleanup_categories)
        layoutCleanupBar = findViewById(R.id.layout_cleanup_bar)
        tvBarTitle = findViewById(R.id.tv_cleanup_bar_title)
        tvBarSubtitle = findViewById(R.id.tv_cleanup_bar_subtitle)
        btnCleanupDo = findViewById(R.id.btn_cleanup_do)
        EdgeToEdgeInsets.applyBottomNavPadding(layoutCleanupBar)

        inflateCategoryRows()

        findViewById<ImageView>(R.id.btn_cleanup_refresh).setOnClickListener { refreshStats() }
        btnCleanupDo.setOnClickListener { confirmAndCleanup() }
        switchOlder30.setOnCheckedChangeListener { _, _ -> refreshStats() }

        refreshStats()
    }

    override fun onResume() {
        super.onResume()
        EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(window, this)
        refreshStats()
    }

    private fun inflateCategoryRows() {
        layoutCategories.removeAllViews()
        categoryRows.clear()
        val inflater = LayoutInflater.from(this)
        StorageCleanupCategory.values().forEach { category ->
            val row = inflater.inflate(R.layout.item_storage_cleanup_category, layoutCategories, false) as MaterialCardView
            val checkbox = row.findViewById<MaterialCheckBox>(R.id.cb_category)
            val icon = row.findViewById<ImageView>(R.id.iv_category_icon)
            val title = row.findViewById<TextView>(R.id.tv_category_title)
            val size = row.findViewById<TextView>(R.id.tv_category_size)
            val count = row.findViewById<TextView>(R.id.tv_category_count)
            val progress = row.findViewById<ProgressBar>(R.id.progress_category)

            title.text = if (category == StorageCleanupCategory.BOOK_COVER_BG) {
                "账本封面与背景"
            } else {
                getString(category.titleRes)
            }
            icon.setImageResource(category.iconRes)
            checkbox.isChecked = false
            checkbox.isEnabled = false
            checkbox.setOnCheckedChangeListener { _, checked ->
                if (isSyncingCheckboxes) return@setOnCheckedChangeListener
                val hasFiles = (latestGroups[category]?.count ?: 0) > 0
                if (!hasFiles) {
                    isSyncingCheckboxes = true
                    checkbox.isChecked = false
                    isSyncingCheckboxes = false
                    return@setOnCheckedChangeListener
                }
                if (checked) {
                    selectedCategories += category
                    userSelectedCategories += category
                    userDeselectedCategories -= category
                } else {
                    selectedCategories -= category
                    userDeselectedCategories += category
                    userSelectedCategories -= category
                }
                updateCleanupBar()
            }
            // 点卡片主体浏览；勾选框自己处理选中
            row.setOnClickListener { openCategoryPreview(category) }
            checkbox.setOnClickListener { /* consume, avoid opening preview */ }

            layoutCategories.addView(row)
            categoryRows[category] = CategoryRowViews(row, checkbox, icon, title, size, count, progress)
        }
        updateCleanupBar()
    }

    private fun openCategoryPreview(category: StorageCleanupCategory) {
        val group = latestGroups[category]
        if (group == null || group.count == 0) {
            Utils.toast(this, getString(R.string.cleanup_category_empty))
            return
        }
        startActivity(
            Intent(this, StoragePreviewActivity::class.java).apply {
                putExtra(StoragePreviewActivity.EXTRA_CATEGORY_ID, category.id)
                putExtra(StoragePreviewActivity.EXTRA_OLDER_ONLY, switchOlder30.isChecked)
            }
        )
    }

    private fun refreshStats() {
        val olderOnly = switchOlder30.isChecked
        lifecycleScope.launch(Dispatchers.IO) {
            val groups = StorageCleanupCatalog.listAll(this@StorageCleanupActivity, olderOnly)
            withContext(Dispatchers.Main) {
                latestGroups = groups
                bindStats(groups)
                updateCleanupBar()
            }
        }
    }

    private fun bindStats(groups: Map<StorageCleanupCategory, StorageCleanupGroup>) {
        val maxBytes = groups.values.maxOfOrNull { it.bytes }?.coerceAtLeast(1L) ?: 1L

        isSyncingCheckboxes = true
        selectedCategories.clear()
        groups.forEach { (category, group) ->
            val row = categoryRows[category] ?: return@forEach
            row.size.text = StorageCleanupCatalog.formatBytes(group.bytes)
            row.count.text = getString(R.string.cleanup_file_count_fmt, group.count)
            row.progress.progress = ((group.bytes * 100L) / maxBytes).toInt().coerceIn(0, 100)

            val hasFiles = group.count > 0
            val shouldSelect = hasFiles && (
                category in userSelectedCategories ||
                    (category in defaultCleanableCategories && category !in userDeselectedCategories)
                )
            if (shouldSelect) {
                selectedCategories += category
            }
            row.checkbox.isEnabled = hasFiles
            row.checkbox.isChecked = shouldSelect
            row.checkbox.alpha = if (hasFiles) 1f else 0.35f
            row.card.alpha = if (hasFiles) 1f else 0.6f
        }
        isSyncingCheckboxes = false
    }

    private fun updateCleanupBar() {
        val totalFiles = latestGroups.values.sumOf { it.count }
        val totalBytes = latestGroups.values.sumOf { it.bytes }
        val selectedFiles = selectedCategories
            .mapNotNull { latestGroups[it] }
            .flatMap { it.files }
            .distinctBy { it.absolutePath }
        val selectedBytes = selectedFiles.sumOf { it.length() }

        tvTotalSize.text = StorageCleanupCatalog.formatBytes(selectedBytes)
        tvTotalCount.text = if (totalFiles == 0) {
            "共发现 0 个可清理文件"
        } else {
            "已选 ${selectedFiles.size} 个文件 · 共扫描 $totalFiles 个（${StorageCleanupCatalog.formatBytes(totalBytes)}）"
        }

        layoutCleanupBar.visibility = View.VISIBLE
        if (selectedFiles.isEmpty()) {
            tvBarTitle.text = "已选 0 项"
            tvBarSubtitle.text = if (totalFiles == 0) {
                "暂无可清理的缓存或文件"
            } else {
                "勾选上方非空分类后即可清理"
            }
            btnCleanupDo.text = "清理"
            btnCleanupDo.isEnabled = false
            btnCleanupDo.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(this, R.color.surface_secondary))
            btnCleanupDo.setTextColor(ContextCompat.getColor(this, R.color.text_disabled))
            return
        }

        tvBarTitle.text = getString(R.string.cleanup_bar_title_fmt, selectedCategories.size)
        tvBarSubtitle.text = getString(
            R.string.cleanup_bar_subtitle_fmt,
            selectedFiles.size,
            StorageCleanupCatalog.formatBytes(selectedBytes)
        )
        btnCleanupDo.text = "清理 (${selectedFiles.size})"
        btnCleanupDo.isEnabled = true
        btnCleanupDo.backgroundTintList =
            ColorStateList.valueOf(ContextCompat.getColor(this, R.color.danger_color))
        btnCleanupDo.setTextColor(Color.WHITE)
    }

    private fun confirmAndCleanup() {
        val selectedFiles = selectedCategories
            .mapNotNull { latestGroups[it] }
            .flatMap { it.files }
            .distinctBy { it.absolutePath }
        if (selectedFiles.isEmpty()) {
            Utils.toast(this, getString(R.string.select_cleanup_content))
            return
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.confirm_cleanup_title))
            .setMessage(
                getString(
                    R.string.confirm_cleanup_message_fmt,
                    selectedFiles.size,
                    StorageCleanupCatalog.formatBytes(selectedFiles.sumOf { it.length() })
                )
            )
            .setPositiveButton(getString(R.string.start_cleanup)) { _, _ -> runCleanup(selectedFiles) }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        OverlayDialogs.showPageCenterDialog(
            dialog = dialog,
            ctx = this,
            cancelOnTouchOutside = true,
            useSolidPanelBackground = true,
            isDanger = true
        )
    }

    private fun runCleanup(files: List<File>) {
        lifecycleScope.launch(Dispatchers.IO) {
            var deleted = 0
            files.forEach { file ->
                if (file.exists() && file.isFile && runCatching { file.delete() }.getOrDefault(false)) {
                    deleted++
                }
            }
            withContext(Dispatchers.Main) {
                Utils.toast(this@StorageCleanupActivity, getString(R.string.cleanup_done_fmt, deleted))
                refreshStats()
            }
        }
    }
}
