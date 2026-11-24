package com.taostudio.tapaccounting.ui.dialog

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.taostudio.tapaccounting.BillColors
import com.taostudio.tapaccounting.CategoryNode
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Category
import com.taostudio.tapaccounting.data.repository.CategoryRepository
import com.taostudio.tapaccounting.logic.CategoryNameNormalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 分类相关的 Overlay 对话框实现（单选宫格、多选、排序、迁移目标）。
 * 由 [OverlayDialogs] 对外暴露同名 facade，本对象只做实现。
 */
internal object OverlayCategoryPickerDialogs {

    fun showGridCategoryPicker(
        ctx: Context,
        currentSelectionText: String,
        type: Int,
        allowClear: Boolean = true,
        title: String? = null,
        onCancel: (() -> Unit)? = null,
        onConfirm: (String) -> Unit
    ) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val view = LayoutInflater.from(themeContext).inflate(R.layout.dialog_category_picker, null)
        if (!title.isNullOrBlank()) {
            view.findViewById<TextView>(R.id.dialog_title)?.text = title
        }

        val dialog = AlertDialog.Builder(themeContext).setView(view).create()
        dialog.setOnCancelListener { onCancel?.invoke() }
        val container = view.findViewById<LinearLayout>(R.id.container_categories)
        val scrollCategories = view.findViewById<android.widget.ScrollView>(R.id.scroll_categories)
        val rvSortCategories = view.findViewById<RecyclerView>(R.id.rv_sort_categories)
        view.findViewById<Button>(R.id.btn_confirm_category)?.visibility = View.GONE
        var currentSelection = currentSelectionText.replace(" - ", "/::/").replace(" > ", "/::/")

        val dbType = if (type == Prefs.TYPE_INCOME) 1 else 0
        val normalIconColor = if (dbType == 1) BillColors.income else BillColors.expense
        val normalBgColor = if (dbType == 1) ContextCompat.getColor(ctx, R.color.income_soft) else ContextCompat.getColor(ctx, R.color.expense_soft)
        val selectedIconColor = ContextCompat.getColor(ctx, R.color.brand_primary)
        val selectedBgColor = ContextCompat.getColor(ctx, R.color.brand_primary_soft)
        val categoryRepository = CategoryRepository(AppDatabase.getDatabase(ctx).categoryDao())
        fun applyIconStyle(itemView: View, isSelected: Boolean) {
            val ivIcon = itemView.findViewById<ImageView>(R.id.iv_category_icon)
            val iconContainer = itemView.findViewById<View>(R.id.layout_category_icon_container)
            ivIcon.setColorFilter(if (isSelected) selectedIconColor else normalIconColor)
            iconContainer.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (isSelected) selectedBgColor else normalBgColor)
            }
        }

        fun render(categories: List<CategoryNode>) {
            container.removeAllViews()
            val parts = currentSelection.split("/::/")
            val parent = categories.find { it.name == parts.getOrNull(0) }

            categories.chunked(5).forEach { row ->
                val rowLayout = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                row.forEach { cat ->
                    val itemView = LayoutInflater.from(ctx).inflate(R.layout.item_category_grid, rowLayout, false)
                    val isSelected = cat.name == parent?.name
                    itemView.findViewById<TextView>(R.id.tv_category_name).apply {
                        text = cat.name
                        setTextColor(if (isSelected) ContextCompat.getColor(ctx, R.color.brand_primary) else ContextCompat.getColor(ctx, R.color.text_primary))
                    }
                    applyIconStyle(itemView, isSelected)
                    OverlayDialogs.loadSafeCategoryIcon(ctx, cat.icon, itemView.findViewById(R.id.iv_category_icon))
                    itemView.setOnClickListener {
                        val selectedParent = currentSelection.split("/::/").getOrNull(0)
                        when {
                            cat.subs.isEmpty() -> {
                                onConfirm(cat.name)
                                dialog.dismiss()
                            }
                            selectedParent == cat.name -> {
                                onConfirm(cat.name)
                                dialog.dismiss()
                            }
                            else -> {
                                currentSelection = cat.name
                                render(categories)
                            }
                        }
                    }
                    rowLayout.addView(itemView, LinearLayout.LayoutParams(0, -2, 1f))
                }
                if (row.size < 5) {
                    for (i in 0 until (5 - row.size)) rowLayout.addView(View(ctx), LinearLayout.LayoutParams(0, -2, 1f))
                }
                container.addView(rowLayout)
                if (parent != null && row.any { it.name == parent.name } && parent.subs.isNotEmpty()) {
                    val anchorIndex = row.indexOfFirst { it.name == parent.name }.coerceAtLeast(0)
                    container.addView(createSubPanel(ctx, parent, anchorIndex, parts.getOrNull(1), dbType, {
                        // 统一输出存储格式（" - "），与 bills.categoryName 保持一致；
                        // 早前输出 " > " 需要每个调用方各自转换，漏转的会把 " > " 写进规则/周期账单。
                        onConfirm("${parent.name}${CategoryNameNormalizer.UNIFIED_CHILD_SEPARATOR}${it.name}")
                        dialog.dismiss()
                    }))
                }
            }

            // 常驻「不分类」清空项：始终排在分类列表最后
            if (allowClear) {
                val clearRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                val clearItem = LayoutInflater.from(ctx).inflate(R.layout.item_category_grid, clearRow, false)
                clearItem.findViewById<TextView>(R.id.tv_category_name).apply {
                    text = ctx.getString(R.string.clear_category)
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                }
                clearItem.findViewById<ImageView>(R.id.iv_category_icon).apply {
                    setColorFilter(ContextCompat.getColor(ctx, R.color.text_tertiary))
                    setImageResource(R.drawable.ic_close_small)
                }
                clearItem.findViewById<View>(R.id.layout_category_icon_container).background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(ContextCompat.getColor(ctx, R.color.surface_card))
                    }
                clearItem.setOnClickListener {
                    onConfirm("")
                    dialog.dismiss()
                }
                clearRow.addView(clearItem, LinearLayout.LayoutParams(0, -2, 1f))
                for (i in 0 until 4) clearRow.addView(View(ctx), LinearLayout.LayoutParams(0, -2, 1f))
                container.addView(clearRow)
            }
        }

        // 异步从数据库加载分类，然后渲染（「其他」置于最后）
        CoroutineScope(Dispatchers.Main).launch {
            val rawCategories = withContext(Dispatchers.IO) { categoryRepository.getCategoryTree(dbType) }
            val categories = rawCategories.map { node ->
                node.copy(
                    subs = node.subs.sortedWith(compareBy { if (it.name.trim() == "其他") 1 else 0 }).toMutableList()
                ).apply { id = node.id }
            }.sortedWith(compareBy { if (it.name.trim() == "其他") 1 else 0 })
            render(categories)
            OverlayDialogs.applyBottomPickerEnterAnimation(dialog, view, scrollCategories)
            OverlayDialogs.showStyledDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.9f,
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                y = (56 * ctx.resources.displayMetrics.density).toInt(),
                clearDecorPadding = true
            )
        }
    }

    /**
     * 分类多选版（搜索筛选专用）：视觉复用单选宫格（底部弹出、5 列图标宫格、
     * 点一级展开二级子面板），选择态同款品牌高亮。
     *
     * - 父级点按只展开/收起，不直接选中；子面板首格「全选」勾选整棵子树
     *   （含父级名，保证父级直挂账单也能命中）；
     * - 无二级的父级点按直接勾选自身；
     * - 结果是名字集合（一级名代表整棵子树），底部确认为准。
     * 单选老逻辑（[showGridCategoryPicker]）不受影响。
     */
    fun showCategoryMultiPicker(
        ctx: Context,
        initialSelected: Set<String>,
        onConfirm: (Set<String>) -> Unit
    ) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val view = LayoutInflater.from(themeContext).inflate(R.layout.dialog_category_picker, null)
        val dialog = AlertDialog.Builder(themeContext).setView(view).create()
        val container = view.findViewById<LinearLayout>(R.id.container_categories)
        val scrollCategories = view.findViewById<android.widget.ScrollView>(R.id.scroll_categories)
        val btnConfirm = view.findViewById<Button>(R.id.btn_confirm_category)
        val tvTip = view.findViewById<TextView>(R.id.tv_sort_category_tip)
        view.findViewById<TextView>(R.id.dialog_title).text = ctx.getString(R.string.search_pick_category)

        val selected = initialSelected.toMutableSet()
        val expanded = mutableSetOf<String>()

        fun styleCell(itemView: View, icon: String, isSelected: Boolean, dbType: Int) {
            val normalIconColor = if (dbType == 1) BillColors.income else BillColors.expense
            val normalBgColor = if (dbType == 1) ContextCompat.getColor(ctx, R.color.income_soft) else ContextCompat.getColor(ctx, R.color.expense_soft)
            val ivIcon = itemView.findViewById<ImageView>(R.id.iv_category_icon)
            itemView.findViewById<TextView>(R.id.tv_category_name).apply {
                setTextColor(if (isSelected) ContextCompat.getColor(ctx, R.color.brand_primary) else ContextCompat.getColor(ctx, R.color.text_primary))
            }
            ivIcon.setColorFilter(if (isSelected) ContextCompat.getColor(ctx, R.color.brand_primary) else normalIconColor)
            itemView.findViewById<View>(R.id.layout_category_icon_container).background =
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (isSelected) ContextCompat.getColor(ctx, R.color.brand_primary_soft) else normalBgColor)
                }
            OverlayDialogs.loadSafeCategoryIcon(ctx, icon, ivIcon)
        }

        fun refreshChrome() {
            tvTip.visibility = View.VISIBLE
            tvTip.text = if (selected.isEmpty()) {
                ctx.getString(R.string.search_multi_picker_hint)
            } else {
                ctx.getString(R.string.search_multi_picked_fmt, selected.size)
            }
            btnConfirm.visibility = View.VISIBLE
            btnConfirm.text = if (selected.isEmpty()) {
                ctx.getString(R.string.confirm_btn)
            } else {
                "${ctx.getString(R.string.confirm_btn)}（${selected.size}）"
            }
        }

        fun isParentSelected(node: CategoryNode): Boolean {
            if (node.name in selected) return true
            if (node.subs.isEmpty()) return false
            return node.subs.all { it.name in selected }
        }

        fun toggleSubtree(node: CategoryNode, check: Boolean) {
            if (check) {
                selected.add(node.name)
                node.subs.forEach { selected.add(it.name) }
            } else {
                selected.remove(node.name)
                node.subs.forEach { selected.remove(it.name) }
            }
        }

        fun buildSubPanel(
            node: CategoryNode,
            dbType: Int,
            rerender: () -> Unit
        ): View {
            val panel = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_rule_page_section)
                setPadding(10, 10, 10, 8)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { setMargins(0, 2, 0, 4) }
            }
            val grid = GridLayout(ctx).apply { columnCount = 5 }
            // 首格「全选」：勾选整棵子树（含父级名）。
            val allCell = LayoutInflater.from(ctx).inflate(R.layout.item_category_grid, grid, false)
            val allSelected = node.name in selected &&
                (node.subs.isEmpty() || node.subs.all { it.name in selected })
            allCell.findViewById<TextView>(R.id.tv_category_name).apply {
                text = ctx.getString(R.string.select_all)
                setTextColor(if (allSelected) ContextCompat.getColor(ctx, R.color.brand_primary) else ContextCompat.getColor(ctx, R.color.text_primary))
            }
            val allIcon = allCell.findViewById<ImageView>(R.id.iv_category_icon)
            allIcon.setColorFilter(
                if (allSelected) ContextCompat.getColor(ctx, R.color.brand_primary) else ContextCompat.getColor(ctx, R.color.text_tertiary)
            )
            allCell.findViewById<View>(R.id.layout_category_icon_container).background =
                GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (allSelected) ContextCompat.getColor(ctx, R.color.brand_primary_soft) else ContextCompat.getColor(ctx, R.color.surface_card))
                }
            allIcon.setImageResource(R.drawable.ic_select_all)
            allCell.setOnClickListener {
                toggleSubtree(node, !allSelected)
                refreshChrome()
                rerender()
            }
            grid.addView(
                allCell,
                GridLayout.LayoutParams(
                    GridLayout.spec(GridLayout.UNDEFINED, 1f),
                    GridLayout.spec(GridLayout.UNDEFINED, 1f)
                ).apply { width = 0 }
            )
            node.subs.forEach { sub ->
                val item = LayoutInflater.from(ctx).inflate(R.layout.item_category_grid, grid, false)
                item.findViewById<TextView>(R.id.tv_category_name).text = sub.name
                styleCell(item, sub.icon, sub.name in selected, dbType)
                item.setOnClickListener {
                    if (sub.name in selected) selected.remove(sub.name)
                    else selected.add(sub.name)
                    refreshChrome()
                    rerender()
                }
                grid.addView(
                    item,
                    GridLayout.LayoutParams(
                        GridLayout.spec(GridLayout.UNDEFINED, 1f),
                        GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    ).apply { width = 0 }
                )
            }
            val remainder = (node.subs.size + 1) % 5
            if (remainder != 0) {
                for (i in 0 until (5 - remainder)) {
                    grid.addView(
                        View(ctx),
                        GridLayout.LayoutParams(
                            GridLayout.spec(GridLayout.UNDEFINED, 1f),
                            GridLayout.spec(GridLayout.UNDEFINED, 1f)
                        ).apply { width = 0 }
                    )
                }
            }
            panel.addView(grid)
            return panel
        }

        fun renderSection(
            title: String,
            categories: List<CategoryNode>,
            dbType: Int,
            rerender: () -> Unit
        ) {
            val header = TextView(ctx).apply {
                text = title
                setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                textSize = 13f
                setPadding(4, 10, 4, 2)
            }
            container.addView(header)
            categories.chunked(5).forEach { row ->
                val rowLayout = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                row.forEach { cat ->
                    val itemView = LayoutInflater.from(ctx).inflate(R.layout.item_category_grid, rowLayout, false)
                    itemView.findViewById<TextView>(R.id.tv_category_name).text = cat.name
                    styleCell(itemView, cat.icon, isParentSelected(cat), dbType)
                    itemView.setOnClickListener {
                        if (cat.subs.isEmpty()) {
                            if (cat.name in selected) selected.remove(cat.name)
                            else selected.add(cat.name)
                            refreshChrome()
                            rerender()
                        } else {
                            val key = categorySectionKey(dbType, cat.name)
                            if (key in expanded) expanded.remove(key) else expanded.add(key)
                            rerender()
                        }
                    }
                    rowLayout.addView(itemView, LinearLayout.LayoutParams(0, -2, 1f))
                }
                if (row.size < 5) {
                    for (i in 0 until (5 - row.size)) rowLayout.addView(View(ctx), LinearLayout.LayoutParams(0, -2, 1f))
                }
                container.addView(rowLayout)
                row.forEach { cat ->
                    if (cat.subs.isNotEmpty() && categorySectionKey(dbType, cat.name) in expanded) {
                        container.addView(buildSubPanel(cat, dbType, rerender))
                    }
                }
            }
        }

        var expenseTree: List<CategoryNode> = emptyList()
        var incomeTree: List<CategoryNode> = emptyList()
        fun rerender() {
            container.removeAllViews()
            renderSection(ctx.getString(R.string.search_type_expense), expenseTree, 0, ::rerender)
            renderSection(ctx.getString(R.string.search_type_income), incomeTree, 1, ::rerender)
        }

        tvTip.setOnClickListener {
            if (selected.isNotEmpty()) {
                selected.clear()
                refreshChrome()
                rerender()
            }
        }
        btnConfirm.setOnClickListener {
            onConfirm(selected.toSet())
            dialog.dismiss()
        }

        CoroutineScope(Dispatchers.Main).launch {
            val repo = CategoryRepository(
                AppDatabase.getDatabase(ctx).categoryDao()
            )
            val trees = withContext(Dispatchers.IO) {
                repo.getCategoryTree(0) to repo.getCategoryTree(1)
            }
            expenseTree = trees.first
            incomeTree = trees.second
            refreshChrome()
            rerender()
            OverlayDialogs.applyBottomPickerEnterAnimation(dialog, view, scrollCategories)
            OverlayDialogs.showStyledDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.9f,
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                y = (56 * ctx.resources.displayMetrics.density).toInt(),
                clearDecorPadding = true
            )
        }
    }

    private fun createSubPanel(
        ctx: Context,
        parent: CategoryNode,
        anchorIndexInRow: Int,
        selected: String?,
        dbType: Int,
        onClick: (CategoryNode) -> Unit
    ): View {
        val normalIconColor   = if (dbType == 1) BillColors.income else BillColors.expense
        val normalBgColor = if (dbType == 1) ContextCompat.getColor(ctx, R.color.income_soft) else ContextCompat.getColor(ctx, R.color.expense_soft)
        val selectedIconColor = ContextCompat.getColor(ctx, R.color.brand_primary)
        val selectedBgColor = ContextCompat.getColor(ctx, R.color.brand_primary_soft)
        val wrapper = FrameLayout(ctx)
        val panel = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_rule_page_section)
            setPadding(10, 10, 10, 8)
        }
        val pointer = ImageView(ctx).apply {
            setImageResource(R.drawable.bg_category_subpanel_pointer)
        }
        val density = ctx.resources.displayMetrics.density
        val dialogContentWidth = (ctx.resources.displayMetrics.widthPixels * 0.9f).toInt() - (32 * density).toInt()
        val cellWidth = dialogContentWidth / 5f
        val pointerWidth = (20 * density).toInt()
        val pointerHeight = (10 * density).toInt()
        val panelTopMargin = pointerHeight - (1 * density).toInt()
        val pointerLeft = (((anchorIndexInRow + 0.5f) * cellWidth) - (pointerWidth / 2f)).toInt()
            .coerceAtLeast(0)
        val borderCutWidth = (22 * density).toInt()
        val borderCutHeight = (2 * density).toInt().coerceAtLeast(1)
        val borderCutLeft = (((anchorIndexInRow + 0.5f) * cellWidth) - (borderCutWidth / 2f)).toInt()
            .coerceAtLeast(0)
        val grid = GridLayout(ctx).apply {
            columnCount = 5
            setPadding(0, 0, 0, 0)
            parent.subs.forEach { sub ->
                val item = LayoutInflater.from(ctx).inflate(R.layout.item_category_grid, this, false)
                val isSelected = sub.name == selected
                item.findViewById<TextView>(R.id.tv_category_name).apply {
                    text = sub.name
                    setTextColor(if (isSelected) ContextCompat.getColor(ctx, R.color.brand_primary) else ContextCompat.getColor(ctx, R.color.text_primary))
                }
                val ivIcon = item.findViewById<ImageView>(R.id.iv_category_icon)
                ivIcon.setColorFilter(if (isSelected) selectedIconColor else normalIconColor)
                item.findViewById<View>(R.id.layout_category_icon_container).background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(if (isSelected) selectedBgColor else normalBgColor)
                    }
                OverlayDialogs.loadSafeCategoryIcon(ctx, sub.icon, ivIcon)
                item.setOnClickListener { onClick(sub) }
                addView(
                    item,
                    GridLayout.LayoutParams(
                        GridLayout.spec(GridLayout.UNDEFINED, 1f),
                        GridLayout.spec(GridLayout.UNDEFINED, 1f)
                    ).apply { width = 0 }
                )
            }
            val remainder = parent.subs.size % 5
            if (remainder != 0) {
                for (i in 0 until (5 - remainder)) {
                    addView(
                        View(ctx),
                        GridLayout.LayoutParams(
                            GridLayout.spec(GridLayout.UNDEFINED, 1f),
                            GridLayout.spec(GridLayout.UNDEFINED, 1f)
                        ).apply { width = 0 }
                    )
                }
            }
        }
        panel.addView(grid)
        wrapper.addView(
            panel,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = panelTopMargin
            }
        )
        wrapper.addView(
            View(ctx).apply {
                setBackgroundColor(ContextCompat.getColor(ctx, R.color.surface_card))
            },
            FrameLayout.LayoutParams(borderCutWidth, borderCutHeight).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = borderCutLeft
                topMargin = panelTopMargin
            }
        )
        wrapper.addView(
            pointer,
            FrameLayout.LayoutParams(pointerWidth, pointerHeight).apply {
                gravity = Gravity.TOP or Gravity.START
                leftMargin = pointerLeft
                topMargin = 0
            }
        )
        return wrapper.apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(0, 2, 0, 4)
            }
        }
    }

    fun showCategorySortDialog(ctx: Context, type: Int, onSaved: (() -> Unit)? = null) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val sortDb = AppDatabase.getDatabase(ctx)
        // 必须带 billDao：拖动排序会改变父级归属，换父级后要把账单里的展示路径快照一起重算
        val repo = CategoryRepository(sortDb.categoryDao(), sortDb.billDao(), sortDb.recurringPatternDao())
        val dbType = if (type == Prefs.TYPE_INCOME) 1 else 0

        val container = LinearLayout(themeContext).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 24, 32, 12)
        }

        val tip = TextView(themeContext).apply {
            text = ctx.getString(R.string.category_sort_tip)
            setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
            textSize = 12f
            setPadding(8, 0, 8, 18)
        }
        container.addView(tip)

        val rv = RecyclerView(themeContext).apply {
            layoutManager = LinearLayoutManager(themeContext)
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundResource(R.drawable.bg_search_box)
            clipToPadding = false
            setPadding(0, 8, 0, 8)
        }
        container.addView(
            rv,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (themeContext.resources.displayMetrics.heightPixels * 0.55f).toInt()
            )
        )

        val flatList = mutableListOf<Category>()
        val adapter = object : RecyclerView.Adapter<SortVH>() {
            init {
                setHasStableIds(true)
            }

            override fun getItemId(position: Int): Long = flatList[position].id

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): SortVH {
                val row = LinearLayout(themeContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = (54 * themeContext.resources.displayMetrics.density).toInt()
                    setPadding(18, 10, 18, 10)
                }

                val name = TextView(themeContext).apply {
                    id = android.R.id.text1
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
                    textSize = 14f
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val promote = TextView(themeContext).apply {
                    id = android.R.id.button1
                    text = ctx.getString(R.string.promote_to_top_level)
                    textSize = 11f
                    setTextColor(ContextCompat.getColor(ctx, R.color.alipay_brand))
                    setPadding(14, 8, 14, 8)
                    setBackgroundResource(R.drawable.bg_search_box)
                    visibility = View.GONE
                }
                val drag = TextView(themeContext).apply {
                    text = "\u2261"
                    setTextColor(ContextCompat.getColor(ctx, R.color.text_tertiary))
                    textSize = 19f
                    setPadding(18, 0, 0, 0)
                }
                row.addView(name)
                row.addView(promote)
                row.addView(drag)
                return SortVH(row)
            }

            override fun getItemCount(): Int = flatList.size

            override fun onBindViewHolder(holder: SortVH, position: Int) {
                val item = flatList[position]
                val isChild = item.parentId != null
                holder.title.text = if (isChild) "    ${item.name}" else item.name
                holder.title.setTypeface(null, if (isChild) Typeface.NORMAL else Typeface.BOLD)
                holder.promote?.visibility = if (isChild) View.VISIBLE else View.GONE
                holder.promote?.setOnClickListener {
                    val index = holder.adapterPosition
                    if (index == RecyclerView.NO_POSITION) return@setOnClickListener
                    flatList[index] = flatList[index].copy(parentId = null)
                    notifyItemChanged(index)
                }
            }
        }
        rv.adapter = adapter

        ItemTouchHelper(object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            override fun isLongPressDragEnabled(): Boolean = true

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.adapterPosition
                val to = target.adapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION || from == to) return false
                val moved = flatList.removeAt(from)
                flatList.add(to, moved)
                adapter.notifyItemMoved(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    viewHolder?.itemView?.animate()?.scaleX(1.03f)?.scaleY(1.03f)?.alpha(0.88f)?.setDuration(120)?.start()
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                viewHolder.itemView.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start()
            }
        }).attachToRecyclerView(rv)

        val dialog = AlertDialog.Builder(themeContext)
            .setTitle(ctx.getString(R.string.sort_category))
            .setView(container)
            .setPositiveButton(ctx.getString(R.string.save), null)
            .setNegativeButton(ctx.getString(R.string.cancel), null)
            .create()

        CoroutineScope(Dispatchers.Main).launch {
            val all = withContext(Dispatchers.IO) { repo.getCategoriesListByType(dbType) }
            val childrenByParent = all.filter { it.parentId != null }.groupBy { it.parentId }
            all.filter { it.parentId == null }.forEach { parent ->
                flatList += parent
                flatList += childrenByParent[parent.id].orEmpty()
            }
            flatList += all.filter { it.parentId != null && flatList.none { added -> added.id == it.id } }
            adapter.notifyDataSetChanged()

            OverlayDialogs.showStyledDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.92f
            )
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                CoroutineScope(Dispatchers.IO).launch {
                    repo.saveOrderedCategoryTree(flatList.toList())
                    withContext(Dispatchers.Main) {
                        dialog.dismiss()
                        onSaved?.invoke()
                    }
                }
            }
        }
    }

    private class SortVH(v: View) : RecyclerView.ViewHolder(v) {
        val title: TextView = v.findViewById(android.R.id.text1)
        val promote: TextView? = v.findViewById(android.R.id.button1)
    }

    /**
     * 选择迁移目标分类的网格面板。
     * @param excludeIds  需要从列表中排除的分类 ID（比如正在删除的分类及其子分类）
     * @param title       面板顶部标题
     * @param dbType      0=支出 1=收入
     * @param onConfirm   选择确认后的回调，返回选中的 CategoryNode
     */
    fun showMigrationTargetPicker(
        ctx: Context,
        excludeIds: Set<Long>,
        title: String = ctx.getString(R.string.select_migration_target),
        dbType: Int,
        onConfirm: (CategoryNode) -> Unit
    ) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val view = LayoutInflater.from(themeContext).inflate(R.layout.dialog_category_picker, null)

    // 设置自定义标题
        view.findViewById<TextView>(R.id.dialog_title)?.text = title

        val dialog = AlertDialog.Builder(themeContext).setView(view).create()
        val container = view.findViewById<LinearLayout>(R.id.container_categories)
        val categoryRepository = CategoryRepository(AppDatabase.getDatabase(ctx).categoryDao())

    // 当前选中的父级 CategoryNode
        var selectedParent: CategoryNode? = null
    // 当前选中的子级 CategoryNode（可为 null，表示选中父级本身）
        var selectedSub: CategoryNode? = null

        fun render(categories: List<CategoryNode>) {
            container.removeAllViews()
            val normalIconColor   = if (dbType == 1) BillColors.income else BillColors.expense
            val normalBgColor = if (dbType == 1) ContextCompat.getColor(ctx, R.color.income_soft) else ContextCompat.getColor(ctx, R.color.expense_soft)
            val selectedIconColor = ContextCompat.getColor(ctx, R.color.brand_primary)
            val selectedBgColor = ContextCompat.getColor(ctx, R.color.brand_primary_soft)

            categories.chunked(5).forEach { row ->
                val rowLayout = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
                row.forEach { cat ->
                    val itemView = LayoutInflater.from(ctx).inflate(R.layout.item_category_grid, rowLayout, false)
                    val isSelected = cat.name == selectedParent?.name
                    itemView.findViewById<TextView>(R.id.tv_category_name).apply {
                        text = cat.name
                        setTextColor(if (isSelected) ContextCompat.getColor(ctx, R.color.brand_primary) else ContextCompat.getColor(ctx, R.color.text_primary))
                    }
                    val ivIcon = itemView.findViewById<ImageView>(R.id.iv_category_icon)
                    ivIcon.setColorFilter(if (isSelected) selectedIconColor else normalIconColor)
                    itemView.findViewById<View>(R.id.layout_category_icon_container).background =
                        GradientDrawable().apply {
                            shape = GradientDrawable.OVAL
                            setColor(if (isSelected) selectedBgColor else normalBgColor)
                        }
                    OverlayDialogs.loadSafeCategoryIcon(ctx, cat.icon, ivIcon)
                    itemView.setOnClickListener {
                        if (selectedParent?.name == cat.name) {
                            selectedParent = null
                            selectedSub = null
                        } else {
                            selectedParent = cat
                            selectedSub = null
                        }
                        render(categories)
                    }
                    rowLayout.addView(itemView, LinearLayout.LayoutParams(0, -2, 1f))
                }
                if (row.size < 5) {
                    for (i in 0 until (5 - row.size)) rowLayout.addView(View(ctx), LinearLayout.LayoutParams(0, -2, 1f))
                }
                container.addView(rowLayout)

                // 展开子分类面板
                val curParent = selectedParent
                if (curParent != null && row.any { it.name == curParent.name } && curParent.subs.isNotEmpty()) {
                    val anchorIndex = row.indexOfFirst { it.name == curParent.name }.coerceAtLeast(0)
                    container.addView(createSubPanel(ctx, curParent, anchorIndex, selectedSub?.name, dbType, { sub ->
                        selectedSub = if (selectedSub?.name == sub.name) null else sub
                        render(categories)
                    }))
                }
            }
        }

        CoroutineScope(Dispatchers.Main).launch {
            val allCategories = withContext(Dispatchers.IO) { categoryRepository.getCategoryTree(dbType) }
            // 过滤掉需要排除的分类（自身及其子分类）
            val filtered = allCategories
                .filter { it.id !in excludeIds }
                .map { parent ->
                    val filteredSubs = parent.subs.filter { it.id !in excludeIds }.toMutableList()
                    CategoryNode(parent.name, parent.icon, filteredSubs).also { it.id = parent.id }
                }
            render(filtered)
        }

        view.findViewById<Button>(R.id.btn_confirm_category).setOnClickListener {
            val chosen = selectedSub ?: selectedParent
            if (chosen == null) {
                Toast.makeText(ctx, ctx.getString(R.string.please_select_category), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            onConfirm(chosen)
            dialog.dismiss()
        }

        OverlayDialogs.showStyledDialog(
            dialog = dialog,
            ctx = ctx,
            widthRatio = 0.9f,
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            y = (56 * ctx.resources.displayMetrics.density).toInt(),
            clearDecorPadding = true
        )
    }
}

/** 多选分类时用于记录「某类型下某父级是否展开」的稳定 key（纯函数，便于单测）。 */
internal fun categorySectionKey(dbType: Int, name: String): String = "$dbType::$name"
