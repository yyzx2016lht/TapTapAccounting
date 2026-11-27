package com.taostudio.tapaccounting

import android.graphics.PorterDuff
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.room.withTransaction
import com.bumptech.glide.Glide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Category
import com.taostudio.tapaccounting.data.repository.CategoryRepository
import com.taostudio.tapaccounting.logic.CategoryIconAutoMatcher
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.widget.SecondaryPageHeaderView

class AddCategoryActivity : AppCompatActivity() {

    private var selectedIconUrl: String = ""
    private var userPickedIcon = false
    private var parentName: String? = null
    private var parentIconUrl: String? = null
    private var type: Int = Prefs.TYPE_EXPENSE

    private var isEdit = false
    private var oldName: String = ""
    private var editId: Long = 0L
    private var isMultiSelect = false
    private var isSaving = false
    private var lastAutoFilledName: String? = null
    private var selectedCategories: List<BuiltInCategory> = emptyList()

    private var allIcons: List<BuiltInCategory> = emptyList()
    private lateinit var adapter: BuiltInCategoryAdapter
    private lateinit var groupAdapter: CategoryGroupAdapter
    private var groupList: List<String> = listOf("全部")
    private var selectedGroup: String = "全部"
    private var searchJob: Job? = null

    private val database by lazy {
        AppDatabase.getDatabase(this)
    }

    private val categoryRepository by lazy {
        CategoryRepository(database.categoryDao(), database.billDao(), database.recurringPatternDao())
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_add_category)

        parentName = intent.getStringExtra("parentName")
        type = intent.getIntExtra("type", Prefs.TYPE_EXPENSE)

        isEdit = intent.getBooleanExtra("isEdit", false)
        oldName = intent.getStringExtra("oldName") ?: ""
        val oldIcon = intent.getStringExtra("oldIcon") ?: ""
        editId = intent.getLongExtra("editId", 0L)

        val secondaryHeader = findViewById<SecondaryPageHeaderView>(R.id.secondary_header)
        secondaryHeader.applyEdgeToEdge(window)
        secondaryHeader.setTitle(if (isEdit) "编辑分类" else "新增分类")
        EdgeToEdgeInsets.applyBottomNavPadding(findViewById(R.id.layout_bottom_save_bar))

        val etName = findViewById<EditText>(R.id.et_category_name)
        val etSearch = findViewById<EditText>(R.id.et_search)
        val tvTitle = secondaryHeader.findViewById<TextView>(R.id.tv_header_subtitle)
        val ivPreview = findViewById<ImageView>(R.id.iv_preview_icon)
        val rv = findViewById<RecyclerView>(R.id.rv_icon_library)
        val rvGroup = findViewById<RecyclerView>(R.id.rv_group)
        val btn = findViewById<Button>(R.id.btn_create_category)
        val btnMultiSelect = secondaryHeader.findViewById<TextView>(R.id.btn_header_action_text)
        val categoryEditor = findViewById<View>(R.id.layout_category_editor)
        val iconSectionTitle = findViewById<TextView>(R.id.tv_icon_section_title)

        findViewById<android.view.View>(R.id.btn_back).setOnClickListener { finish() }

        val typeStr = if (type == Prefs.TYPE_EXPENSE) getString(R.string.expense) else getString(R.string.income)

        ivPreview.setColorFilter(ContextCompat.getColor(this, R.color.text_primary), PorterDuff.Mode.SRC_IN)

        adapter = BuiltInCategoryAdapter(
            items = emptyList(),
            onSelect = { selected ->
                val currentText = etName.text.toString()
                if (CategoryIcons.isPlaceholder(selected.icon)) {
                    // 三个点不是可选的真实图标，继续用当前名称的自动匹配/首字
                    userPickedIcon = false
                    if (!isEdit && (currentText.isEmpty() || currentText == lastAutoFilledName)) {
                        etName.setText(selected.name)
                        etName.setSelection(selected.name.length)
                        lastAutoFilledName = selected.name
                    }
                    syncAutoIcon(
                        etName.text?.toString().orEmpty(),
                        ivPreview,
                        etSearch.text?.toString()?.trim().orEmpty()
                    )
                } else {
                    selectedIconUrl = selected.icon
                    userPickedIcon = true
                    if (!isEdit &&
                        !selected.name.endsWith("（沿用）") &&
                        (currentText.isEmpty() || currentText == lastAutoFilledName)
                    ) {
                        etName.setText(selected.name)
                        etName.setSelection(selected.name.length)
                        lastAutoFilledName = selected.name
                    }
                    Glide.with(this).load(selected.icon).into(ivPreview)
                }
            },
            onMultiSelectionChanged = { selected ->
                selectedCategories = selected
                btn.isEnabled = !isMultiSelect || selected.isNotEmpty()
                btn.text = if (selected.isEmpty()) {
                    getString(R.string.add_selected_categories_empty)
                } else {
                    getString(R.string.add_selected_categories, selected.size)
                }
            }
        )
        rv.layoutManager = GridLayoutManager(this, 4)
        rv.adapter = adapter

        groupAdapter = CategoryGroupAdapter(
            items = groupList,
            selected = selectedGroup,
            onSelect = { group ->
                if (selectedGroup != group) {
                    selectedGroup = group
                    groupAdapter.setSelected(group)
                    val keyword = etSearch.text?.toString()?.trim().orEmpty()
                    if (keyword.isBlank()) {
                        val name = if (!userPickedIcon && !isMultiSelect) etName.text?.toString().orEmpty() else ""
                        val recs = if (name.isNotBlank()) {
                            CategoryIconAutoMatcher.match(
                                rawName = name,
                                builtInIcons = allIcons,
                                parentIconUrl = parentIconUrl,
                                parentName = parentName
                            ).recommendations
                        } else emptyList()
                        applyIconListForCurrentState("", recs)
                    }
                }
            }
        )
        rvGroup.layoutManager = LinearLayoutManager(this)
        rvGroup.adapter = groupAdapter

        if (isEdit) {
            tvTitle.text = getString(R.string.edit_category_title, typeStr)
            btn.text = getString(R.string.save_changes)
            etName.setText(oldName)
            etName.setSelection(oldName.length)
            selectedIconUrl = oldIcon
            // 首字、三个点、四格都是系统自动给的，改名后要跟着新名称变化
            userPickedIcon = !CategoryIcons.isAutoAssigned(oldIcon)
            if (userPickedIcon) {
                Glide.with(this).load(oldIcon).into(ivPreview)
                adapter.setSelectedIcon(selectedIconUrl)
            } else {
                syncAutoIcon(oldName, ivPreview)
            }
            btnMultiSelect.visibility = View.GONE
        } else {
            tvTitle.text = if (parentName != null) getString(R.string.add_subcategory_title, typeStr) else getString(R.string.add_category_title, typeStr)
        }

        // IO 协程加载图标库（进程级缓存二次进入为同步命中）
        lifecycleScope.launch(Dispatchers.IO) {
            val loaded = JsonUtils.getBuiltInCategories(this@AddCategoryActivity)
            withContext(Dispatchers.Main) {
                if (isFinishing || isDestroyed) return@withContext
                allIcons = loaded
                groupList = buildOrderedGroups(loaded)
                if (type == Prefs.TYPE_INCOME && selectedGroup == "全部" && "收入所得" in groupList) {
                    selectedGroup = "收入所得"
                }
                groupAdapter.updateGroups(groupList, selectedGroup)
                if (isEdit && !userPickedIcon) {
                    syncAutoIcon(oldName, ivPreview)
                } else {
                    applyIconListForCurrentState(etSearch.text?.toString()?.trim().orEmpty(), emptyList())
                    if (!isEdit && userPickedIcon) adapter.setSelectedIcon(selectedIconUrl)
                }
            }
        }

        parentName?.let { pName ->
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val parentCategory = categoryRepository.getCategoryByName(pName)
                    val resolvedIcon = parentCategory?.iconId?.takeIf {
                        it.isNotBlank() &&
                            it != CategoryIcons.OTHER_ICON &&
                            !CategoryIcons.isPlaceholder(it) &&
                            !TextIconRenderer.isTextIcon(it)
                    }
                    if (resolvedIcon != null) {
                        withContext(Dispatchers.Main) {
                            if (!isFinishing && !isDestroyed) {
                                parentIconUrl = resolvedIcon
                                if (!userPickedIcon && !isMultiSelect) {
                                    val currentName = etName.text?.toString().orEmpty()
                                    if (currentName.isNotBlank()) {
                                        syncAutoIcon(
                                            currentName,
                                            ivPreview,
                                            etSearch.text?.toString()?.trim().orEmpty()
                                        )
                                    }
                                }
                            }
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    Log.w("AddCategoryActivity", "Failed to load parent category icon", e)
                }
            }
        }

        btnMultiSelect.setOnClickListener {
            if (isSaving) return@setOnClickListener
            isMultiSelect = !isMultiSelect
            adapter.setMultiSelect(isMultiSelect)
            categoryEditor.visibility = if (isMultiSelect) View.GONE else View.VISIBLE
            btnMultiSelect.text = getString(if (isMultiSelect) R.string.cancel else R.string.multi_select)
            iconSectionTitle.text = getString(
                if (isMultiSelect) R.string.select_multiple_categories else R.string.select_icon
            )
            btn.text = getString(
                if (isMultiSelect) R.string.add_selected_categories_empty else R.string.save_category
            )
            val keyword = etSearch.text?.toString()?.trim().orEmpty()
            if (isMultiSelect) {
                applyIconListForCurrentState(keyword, emptyList())
            } else if (!userPickedIcon) {
                syncAutoIcon(etName.text?.toString().orEmpty(), ivPreview, keyword)
            }
        }

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchJob?.cancel()
                val keyword = s.toString().trim()
                searchJob = lifecycleScope.launch {
                    delay(150)
                    if (!isActive) return@launch
                    val recommendations = if (keyword.isEmpty() && !userPickedIcon && !isMultiSelect) {
                        val currentName = etName.text?.toString().orEmpty()
                        if (currentName.isNotBlank()) {
                            withContext(Dispatchers.Default) {
                                CategoryIconAutoMatcher.match(
                                    rawName = currentName,
                                    builtInIcons = allIcons,
                                    parentIconUrl = parentIconUrl,
                                    parentName = parentName
                                ).recommendations
                            }
                        } else {
                            emptyList()
                        }
                    } else {
                        emptyList()
                    }
                    applyIconListForCurrentState(keyword, recommendations)
                }
            }

            override fun afterTextChanged(s: Editable?) = Unit
        })

        // 名称即图标：没有挑选图标时，跟随输入实时自动匹配内置图标或回退「首字图标」预览
        etName.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit

            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit

            override fun afterTextChanged(s: Editable?) {
                if (userPickedIcon) return
                if (isMultiSelect) return
                syncAutoIcon(
                    s?.toString().orEmpty(),
                    ivPreview,
                    etSearch.text?.toString()?.trim().orEmpty()
                )
            }
        })

        btn.setOnClickListener {
            if (isMultiSelect) {
                saveMultipleCategories(btn, btnMultiSelect)
                return@setOnClickListener
            }

            val newName = etName.text.toString().trim()
            if (newName.isEmpty()) {
                Utils.toast(this, getString(R.string.input_name_icon))
                return@setOnClickListener
            }
            // 未手动选图标时： 「其他」用四格，其余用名称首字
            if (selectedIconUrl.isEmpty()) {
                selectedIconUrl = CategoryIcons.fallback("", newName).ifEmpty {
                    Utils.toast(this, getString(R.string.input_name_icon))
                    return@setOnClickListener
                }
            }

            lifecycleScope.launch(Dispatchers.IO) {
                val dbType = if (type == Prefs.TYPE_INCOME) 1 else 0
                if (isEdit) {
                    if (editId != 0L) {
                        val existing = categoryRepository.getCategoriesListByType(dbType)
                            .find { it.id == editId }
                        if (existing != null) {
                            categoryRepository.updateCategory(
                                existing.copy(name = newName, iconId = selectedIconUrl)
                            )
                        }
                    }
                } else {
                    val parentId: Long? = if (parentName != null) {
                        categoryRepository.getCategoryByName(parentName!!)?.id
                    } else {
                        null
                    }
                    categoryRepository.addCategory(
                        Category(
                            name = newName,
                            type = dbType,
                            parentId = parentId,
                            iconId = selectedIconUrl
                        )
                    )
                }
                withContext(Dispatchers.Main) {
                    Utils.toast(this@AddCategoryActivity, if (isEdit) getString(R.string.edit_success) else getString(R.string.save_success))
                    finish()
                }
            }
        }
    }

    private fun buildOrderedGroups(icons: List<BuiltInCategory>): List<String> {
        val seen = linkedSetOf<String>()
        icons.forEach { if (it.group.isNotBlank()) seen.add(it.group) }
        if (seen.isEmpty()) return listOf("全部")
        val expenseFirst = listOf(
            "蔬菜生鲜", "餐饮美食", "饮品甜点", "交通出行", "居家日用", "服饰美妆",
            "数码办公", "休闲娱乐", "运动健康", "医疗保健", "学习教育", "人情社交",
            "宠物母婴", "金融理财", "其他通用", "收入所得"
        )
        val ordered = expenseFirst.filter { it in seen } + (seen - expenseFirst.toSet()).sorted()
        val withoutIncome = ordered.filterNot { it == "收入所得" }
        val finalGroups = if (type == Prefs.TYPE_INCOME) {
            listOf("收入所得").filter { it in seen } + withoutIncome
        } else {
            withoutIncome + listOf("收入所得").filter { it in seen }
        }
        return listOf("全部") + finalGroups
    }

    /**
     * 用户没有手动挑选图标时，按当前输入的名称自动匹配内置图标（或回落至「首字图标」）并预览。
     * 名称清空则退回默认占位图，并恢复图标库默认排序。
     */
    private fun syncAutoIcon(name: String, preview: ImageView, searchKeyword: String = "") {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) {
            selectedIconUrl = ""
            preview.setImageResource(R.drawable.ic_profile_category)
            adapter.setSelectedIcon(null)
            applyIconListForCurrentState(searchKeyword, emptyList())
            return
        }

        val matchResult = CategoryIconAutoMatcher.match(
            rawName = cleanName,
            builtInIcons = allIcons,
            parentIconUrl = parentIconUrl,
            parentName = parentName
        )
        val matchedUrl = matchResult.bestIconUrl
        if (matchedUrl != null) {
            selectedIconUrl = matchedUrl
            Glide.with(this)
                .load(matchedUrl)
                .into(preview)
            adapter.setSelectedIcon(matchedUrl)
        } else {
            val fallbackIcon = CategoryIcons.fallback("", cleanName)
            if (fallbackIcon.isEmpty()) {
                selectedIconUrl = ""
                preview.setImageResource(R.drawable.ic_profile_category)
            } else {
                selectedIconUrl = fallbackIcon
                // 首字 text:// / 四格图标同样允许内存缓存（见 CategoryIconGlide），
                // 之前这里误用 NONE 导致每次回填推荐都重解码。
                CategoryIconGlide.loadCategoryIcon(Glide.with(this), fallbackIcon, preview)
            }
            adapter.setSelectedIcon(null)
        }
        applyIconListForCurrentState(searchKeyword, matchResult.recommendations)
    }

    private fun baseListForGroup(): List<BuiltInCategory> {
        if (selectedGroup == "全部" || selectedGroup.isBlank()) return allIcons
        return allIcons.filter { it.group == selectedGroup }
    }

    private fun applyIconListForCurrentState(
        searchKeyword: String,
        recommendations: List<BuiltInCategory>
    ) {
        val rvGroup = findViewById<RecyclerView>(R.id.rv_group)
        if (searchKeyword.isNotBlank()) {
            rvGroup.alpha = 0.35f
            adapter.updateList(allIcons.filter { it.name.contains(searchKeyword, ignoreCase = true) })
            return
        }
        rvGroup.alpha = 1f
        val base = baseListForGroup()
        if (isMultiSelect || recommendations.isEmpty()) {
            adapter.updateList(base)
            return
        }
        // 推荐置顶（仅保留当前分组内的推荐，避免跳组），多选切换分组时已勾选项跨组保持
        val baseIcons = base.mapTo(HashSet()) { it.icon }
        val recInBase = recommendations.filter { it.icon in baseIcons }
        if (recInBase.isEmpty()) {
            adapter.updateList(base)
            return
        }
        val recommendedIcons = recInBase.mapTo(HashSet()) { it.icon }
        val remaining = base.filterNot { it.icon in recommendedIcons }
        adapter.updateList(recInBase + remaining)
    }

    private fun saveMultipleCategories(button: Button, multiSelectButton: TextView) {
        if (selectedCategories.isEmpty()) {
            Utils.toast(this, getString(R.string.select_at_least_one_category))
            return
        }

        if (isSaving) return
        isSaving = true
        button.isEnabled = false
        multiSelectButton.isEnabled = false
        adapter.setInteractionEnabled(false)
        val selection = selectedCategories
            .distinctBy { it.name.trim() }
            .filter { it.name.isNotBlank() }

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val dbType = if (type == Prefs.TYPE_INCOME) 1 else 0
                val existing = categoryRepository.getCategoriesListByType(dbType)
                val parentId = parentName?.let { name ->
                    existing.firstOrNull { it.parentId == null && it.name == name }?.id
                }

                if (parentName != null && parentId == null) {
                    withContext(Dispatchers.Main) {
                        Utils.toast(this@AddCategoryActivity, getString(R.string.parent_category_not_found))
                    }
                    return@launch
                }

                val existingNames = existing
                    .asSequence()
                    .filter { it.parentId == parentId }
                    .map { it.name.trim() }
                    .toSet()
                val categoriesToAdd = selection.filter { it.name.trim() !in existingNames }

                database.withTransaction {
                    categoriesToAdd.forEach { selected ->
                        categoryRepository.addCategory(
                            Category(
                                name = selected.name.trim(),
                                type = dbType,
                                parentId = parentId,
                                iconId = CategoryIcons.fallback(selected.icon, selected.name.trim())
                            )
                        )
                    }
                }

                val skippedCount = selection.size - categoriesToAdd.size
                withContext(Dispatchers.Main) {
                    when {
                        categoriesToAdd.isEmpty() ->
                            Utils.toast(this@AddCategoryActivity, getString(R.string.selected_categories_exist))
                        skippedCount > 0 ->
                            Utils.toast(
                                this@AddCategoryActivity,
                                getString(
                                    R.string.categories_added_with_skipped,
                                    categoriesToAdd.size,
                                    skippedCount
                                )
                            )
                        else ->
                            Utils.toast(
                                this@AddCategoryActivity,
                                getString(R.string.categories_added, categoriesToAdd.size)
                            )
                    }
                    if (categoriesToAdd.isNotEmpty()) finish()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.e("AddCategoryActivity", "Failed to add selected categories", error)
                withContext(Dispatchers.Main) {
                    Utils.toast(this@AddCategoryActivity, getString(R.string.categories_add_failed))
                }
            } finally {
                withContext(Dispatchers.Main) {
                    if (!isFinishing && !isDestroyed) {
                        isSaving = false
                        button.isEnabled = true
                        multiSelectButton.isEnabled = true
                        adapter.setInteractionEnabled(true)
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(window, this)
    }

    private class CategoryGroupAdapter(
        private var items: List<String>,
        private var selected: String,
        private val onSelect: (String) -> Unit
    ) : RecyclerView.Adapter<CategoryGroupAdapter.GVH>() {

        fun updateGroups(newItems: List<String>, newSelected: String) {
            items = newItems
            selected = newSelected
            notifyDataSetChanged()
        }

        fun setSelected(group: String) {
            if (selected == group) return
            val old = selected
            selected = group
            items.forEachIndexed { index, name ->
                if (name == old || name == group) notifyItemChanged(index)
            }
        }

        inner class GVH(v: View) : RecyclerView.ViewHolder(v) {
            val root: View = v.findViewById(R.id.layout_group_item)
            val indicator: View = v.findViewById(R.id.view_group_indicator)
            val tv: TextView = v.findViewById(R.id.tv_group_name)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GVH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_category_group, parent, false)
            return GVH(v)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: GVH, position: Int) {
            val name = items[position]
            val isSelected = name == selected
            holder.tv.text = name
            val ctx = holder.itemView.context
            if (isSelected) {
                holder.root.setBackgroundColor(ContextCompat.getColor(ctx, R.color.surface_card))
                holder.indicator.setBackgroundColor(ContextCompat.getColor(ctx, R.color.brand_primary))
                holder.tv.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                holder.tv.paint.isFakeBoldText = true
            } else {
                holder.root.setBackgroundColor(ContextCompat.getColor(ctx, R.color.page_background))
                holder.indicator.setBackgroundColor(android.graphics.Color.TRANSPARENT)
                holder.tv.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                holder.tv.paint.isFakeBoldText = false
            }
            holder.itemView.setOnClickListener { onSelect(name) }
        }
    }
}
