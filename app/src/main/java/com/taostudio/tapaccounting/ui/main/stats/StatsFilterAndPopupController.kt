package com.taostudio.tapaccounting.ui.main.stats

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager.BadTokenException
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillStatsContribution
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.logic.StatsAmountResolver
import com.taostudio.tapaccounting.ui.dialog.ElegantDatePickerSheet
import com.taostudio.tapaccounting.ui.dialog.LedgerViewScopeDialog
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.ui.main.YearMonthPickerDialog
import com.taostudio.tapaccounting.viewscope.LedgerViewScopeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 统计页「日期 / 账本 / 筛选 / 币种 / 账单与二级分类弹层」控制器。
 *
 * 全部为 `StatsFragment` 扩展函数：弹窗与协程仍绑定 Fragment 的
 * `viewLifecycleOwner.lifecycleScope` / `isAdded`，不持有任何静态引用。
 */

internal fun StatsFragment.showMonthYearPicker() {
    val state = viewModel.uiState.value

    if (state.isMonthMode) {
        val pickerLayout = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, 40, 0, 20)
        }

        val npYear = NumberPicker(requireContext()).apply {
            minValue = 2000
            maxValue = 2100
            value = state.year
        }

        val npMonth = NumberPicker(requireContext()).apply {
            minValue = 1
            maxValue = 12
            value = state.month + 1
            setFormatter { String.format(Locale.getDefault(), "%02d", it) }
        }

        pickerLayout.addView(npYear)
        pickerLayout.addView(npMonth)

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.select_month))
            .setView(pickerLayout)
            .setPositiveButton(getString(R.string.confirm)) { _, _ ->
                viewModel.setYearMonth(npYear.value, npMonth.value - 1)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        OverlayDialogs.showPageCenterDialog(dialog, requireContext())
    } else {
        val npYear = NumberPicker(requireContext()).apply {
            minValue = 2000
            maxValue = 2100
            value = state.year
        }

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(getString(R.string.select_year))
            .setView(npYear)
            .setPositiveButton(getString(R.string.confirm)) { _, _ ->
                viewModel.setYearMonth(npYear.value, state.month)
            }
            .setNegativeButton(getString(R.string.cancel), null)
            .create()
        OverlayDialogs.showPageCenterDialog(dialog, requireContext())
    }
}

internal fun StatsFragment.updateModeSwitcherByScroll(dy: Int, scrollY: Int) {
    if (!isLayoutModeSwitcherInitialized()) return
    val revealZonePx = resources.displayMetrics.density * 56f
    if (scrollY <= 0) modeSwitcherRevealProgress = 1f

    if (dy > 0) {
        // Behave like Home FAB: hide on upward swipe.
        modeSwitcherRevealProgress -= (dy / 120f).coerceAtMost(0.34f)
    } else if (dy < 0) {
        // Gentle downward swipe should bring it back.
        modeSwitcherRevealProgress += ((-dy) / 185f).coerceAtMost(0.22f)
    }

    if (scrollY in 1..revealZonePx.toInt()) {
        val nearTopProgress = 1f - (scrollY / revealZonePx).coerceIn(0f, 1f)
        modeSwitcherRevealProgress = maxOf(modeSwitcherRevealProgress, nearTopProgress)
    }

    modeSwitcherRevealProgress = modeSwitcherRevealProgress.coerceIn(0f, 1f)
    applyModeSwitcherProgress()
}

internal fun StatsFragment.applyModeSwitcherProgress() {
    val raw = modeSwitcherRevealProgress
    val eased = raw * raw * (3f - 2f * raw)
    layoutModeSwitcher.alpha = eased
    layoutModeSwitcher.translationY = -16f * (1f - eased)
    layoutModeSwitcher.scaleX = 0.95f + 0.05f * eased
    layoutModeSwitcher.scaleY = 0.95f + 0.05f * eased
    layoutModeSwitcher.isClickable = eased > 0.08f
}

internal fun StatsFragment.showUnifiedMonthYearPicker() {
    val state = viewModel.uiState.value
    if (state.isMonthMode) {
        YearMonthPickerDialog.show(
            context = requireContext(),
            title = "\u9009\u62E9\u6708\u4EFD",
            initialYear = state.year,
            initialMonth = state.month + 1
        ) { year, month ->
            viewModel.setYearMonth(year, month - 1)
        }
    } else {
        YearMonthPickerDialog.show(
            context = requireContext(),
            title = "\u9009\u62E9\u5E74\u4EFD",
            initialYear = state.year,
            initialMonth = state.month + 1,
            yearOnly = true
        ) { year, _ ->
            viewModel.setYearMonth(year, state.month)
        }
    }
}

internal fun StatsFragment.showBookFilterDialog() {
    viewLifecycleOwner.lifecycleScope.launch {
        val context = requireContext().applicationContext
        val db = AppDatabase.getDatabase(context)
        val current = withContext(Dispatchers.IO) {
            LedgerViewScopeStore.resolve(context, db, BookAccountManager.getSelectedBook(context))
        }
        LedgerViewScopeDialog.show(requireContext(), current) { scope ->
            LedgerViewScopeStore.save(context, scope)
            viewLifecycleOwner.lifecycleScope.launch {
                val resolved = withContext(Dispatchers.IO) {
                    LedgerViewScopeStore.resolve(context, db, current.legacyBookName)
                }
                BookAccountManager.setSelectedBook(requireContext(), resolved.legacyBookName, syncViewScope = false)
                lastHostSyncSignature = null
                viewModel.setViewScope(resolved)
                homeViewModel.switchBook(resolved.legacyBookName)
            }
        }
    }
}

internal fun StatsFragment.showCustomFilterSheet() {
    if (!isAdded || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
    val hostContext = requireContext()
    val view = layoutInflater.inflate(R.layout.layout_stats_filter_sheet, null)

    val chipToday = view.findViewById<MaterialButton>(R.id.chip_filter_today)
    val chipYesterday = view.findViewById<MaterialButton>(R.id.chip_filter_yesterday)
    val chipDayBeforeYesterday = view.findViewById<MaterialButton>(R.id.chip_filter_day_before_yesterday)
    val chipThisWeek = view.findViewById<MaterialButton>(R.id.chip_filter_this_week)
    val chipLastWeek = view.findViewById<MaterialButton>(R.id.chip_filter_last_week)
    val chipThisMonth = view.findViewById<MaterialButton>(R.id.chip_filter_this_month)
    val chipLastMonth = view.findViewById<MaterialButton>(R.id.chip_filter_last_month)
    val chipThisYear = view.findViewById<MaterialButton>(R.id.chip_filter_this_year)
    val chipLastYear = view.findViewById<MaterialButton>(R.id.chip_filter_last_year)
    val chipAll = view.findViewById<MaterialButton>(R.id.chip_filter_all)

    val cardStart = view.findViewById<View>(R.id.tv_filter_start_date)
    val cardEnd = view.findViewById<View>(R.id.tv_filter_end_date)
    val tvStart = view.findViewById<TextView>(R.id.tv_filter_start_date_text)
    val tvEnd = view.findViewById<TextView>(R.id.tv_filter_end_date_text)
    val currencySection = view.findViewById<View>(R.id.layout_filter_currency_section)
    val tvCurrency = view.findViewById<TextView>(R.id.tv_filter_currency_selector)
    val currencySelectorContainer = view.findViewById<View>(R.id.layout_filter_currency_selector)
    val currencyExpandIcon = view.findViewById<ImageView>(R.id.iv_filter_currency_expand)
    val categorySelectorContainer = view.findViewById<View>(R.id.layout_filter_category_selector)
    val tvCategorySelector = view.findViewById<TextView>(R.id.tv_filter_category_selector)

    val btnClose = view.findViewById<View>(R.id.btn_close_filter_sheet)
    val btnConfirm = view.findViewById<View>(R.id.btn_confirm_filter_sheet)
    val btnReset = view.findViewById<View>(R.id.btn_reset_filter_sheet)

    val state = viewModel.uiState.value
    var customStart: Long? = null
    var customEnd: Long? = null
    var selectedCurrency: String? = state.selectedCurrency
    val draftCategories = selectedCategories.toMutableSet()
    var availableCurrencies: List<String> = emptyList()
    var suppressQuickSync = false
    var currencyPopup: PopupWindow? = null
    var selectedQuickLabel: String? = null
    var timeFilterTouched = false
    val quickChipLabelPairs = listOf(
        chipToday to "\u4eca\u5929",
        chipYesterday to "\u6628\u5929",
        chipDayBeforeYesterday to "\u524d\u5929",
        chipThisWeek to "\u672c\u5468",
        chipLastWeek to "\u4e0a\u5468",
        chipThisMonth to "\u672c\u6708",
        chipLastMonth to "\u4e0a\u6708",
        chipThisYear to "\u4eca\u5e74",
        chipLastYear to "\u53bb\u5e74",
        chipAll to "\u5168\u90e8"
    )
    val quickChips = quickChipLabelPairs.map { it.first }

    fun clearQuickChips() {
        suppressQuickSync = true
        quickChips.forEach { it.isChecked = false }
        suppressQuickSync = false
        selectedQuickLabel = null
    }

    fun updateDateField(fieldView: TextView, value: Long?, placeholder: String) {
        val ctx = fieldView.context
        if (value == null) {
            fieldView.text = placeholder
            fieldView.setTextColor(ContextCompat.getColor(ctx, R.color.text_tertiary))
            fieldView.setTypeface(null, Typeface.BOLD)
        } else {
            fieldView.text = dfDateLabel.format(Date(value))
            fieldView.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
            fieldView.setTypeface(null, Typeface.BOLD)
        }
    }

    fun updateCategorySelectorLabel() {
        tvCategorySelector.text = when {
            draftCategories.isEmpty() -> "全部分类"
            draftCategories.size <= 2 -> draftCategories.joinToString("、")
            else -> "已选 ${draftCategories.size} 个分类"
        }
    }

    fun resetDateLabels() {
        updateDateField(tvStart, customStart, "开始")
        updateDateField(tvEnd, customEnd, "结束")
    }

    fun updateCustomRangeByQuick(label: String) {
        val range = statsQuickRangeFor(label)
        customStart = range.first
        customEnd = range.second
        resetDateLabels()
    }

    fun selectQuickChip(target: MaterialButton, label: String) {
        suppressQuickSync = true
        quickChips.forEach { it.isChecked = it == target }
        suppressQuickSync = false
        selectedQuickLabel = label
        updateCustomRangeByQuick(label)
    }

    tvCurrency.text = selectedCurrency ?: "全部币种"
    updateCategorySelectorLabel()
    resetDateLabels()

    categorySelectorContainer.setOnClickListener {
        OverlayDialogs.showCategoryMultiPicker(
            requireContext(),
            draftCategories.toSet()
        ) { picked ->
            draftCategories.clear()
            draftCategories.addAll(picked)
            updateCategorySelectorLabel()
        }
    }

    when (state.forcedLabel) {
        "\u4eca\u5929" -> selectQuickChip(chipToday, "\u4eca\u5929")
        "\u6628\u5929" -> selectQuickChip(chipYesterday, "\u6628\u5929")
        "\u524d\u5929" -> selectQuickChip(chipDayBeforeYesterday, "\u524d\u5929")
        "\u672c\u5468" -> selectQuickChip(chipThisWeek, "\u672c\u5468")
        "\u4e0a\u5468" -> selectQuickChip(chipLastWeek, "\u4e0a\u5468")
        "\u672c\u6708" -> selectQuickChip(chipThisMonth, "\u672c\u6708")
        "\u4e0a\u6708" -> selectQuickChip(chipLastMonth, "\u4e0a\u6708")
        "\u4eca\u5e74" -> selectQuickChip(chipThisYear, "\u4eca\u5e74")
        "\u53bb\u5e74" -> selectQuickChip(chipLastYear, "\u53bb\u5e74")
        "\u5168\u90e8" -> selectQuickChip(chipAll, "\u5168\u90e8")
    }

    if (state.forcedStartTime != null && state.forcedEndTime != null && state.forcedEndTime != Long.MAX_VALUE) {
        customStart = state.forcedStartTime
        customEnd = state.forcedEndTime
        if (!isQuickLabel(state.forcedLabel)) {
            clearQuickChips()
        }
        resetDateLabels()
    }

    quickChipLabelPairs.forEach { (chip, label) ->
        chip.setOnClickListener {
            if (suppressQuickSync) return@setOnClickListener
            timeFilterTouched = true
            selectQuickChip(chip, label)
        }
    }

    cardStart.setOnClickListener {
        showDatePicker { ts ->
            timeFilterTouched = true
            customStart = ts
            resetDateLabels()
            clearQuickChips()
        }
    }

    cardEnd.setOnClickListener {
        showDatePicker { ts ->
            timeFilterTouched = true
            customEnd = ts
            resetDateLabels()
            clearQuickChips()
        }
    }

    lifecycleScope.launch(Dispatchers.IO) {
        val context = requireContext().applicationContext
        val currencies = AppDatabase.getDatabase(context).assetDao().getAllAssetsList()
            .map { it.currency }
            .filter { it.isNotBlank() }
            .distinct()
            .sorted()
        withContext(Dispatchers.Main) {
            availableCurrencies = currencies
            val hasMultipleCurrencies = availableCurrencies.size > 1
            currencySection.visibility = if (hasMultipleCurrencies) View.VISIBLE else View.GONE
            if (selectedCurrency != null && !availableCurrencies.contains(selectedCurrency)) {
                selectedCurrency = null
                tvCurrency.text = "全部币种"
            }
            if (!hasMultipleCurrencies) {
                selectedCurrency = null
                currencyPopup?.dismiss()
                currencyPopup = null
                currencyExpandIcon.rotation = 0f
                tvCurrency.text = "全部币种"
            }
        }
    }

    (currencySelectorContainer ?: tvCurrency).setOnClickListener {
        if (currencySection.visibility != View.VISIBLE) return@setOnClickListener
        if (currencyPopup?.isShowing == true) {
            currencyPopup?.dismiss()
            return@setOnClickListener
        }
        currencyPopup = showCurrencyAnchorPopup(
            anchor = currencySelectorContainer ?: tvCurrency,
            options = mutableListOf("全部币种").apply { addAll(availableCurrencies) },
            current = selectedCurrency,
            onSelected = { selected ->
                selectedCurrency = selected
                tvCurrency.text = selectedCurrency ?: "全部币种"
            },
            onDismiss = {
                currencyExpandIcon.animate().rotation(0f).setDuration(140L).start()
                currencyPopup = null
            }
        )
        currencyExpandIcon.animate().rotation(180f).setDuration(140L).start()
    }

    var dialogRef: android.app.Dialog? = null

    btnClose.setOnClickListener {
        currencyPopup?.dismiss()
        runCatching { dialogRef?.dismiss() }
    }

    btnReset.setOnClickListener {
        timeFilterTouched = true
        clearQuickChips()
        customStart = null
        customEnd = null
        selectQuickChip(chipThisMonth, "本月")
        selectedCurrency = null
        draftCategories.clear()
        updateCategorySelectorLabel()
        resetDateLabels()
        tvCurrency.text = "全部币种"
        currencyPopup?.dismiss()
        currencyPopup = null
        currencyExpandIcon.rotation = 0f
    }
    btnConfirm.setOnClickListener {
        if (timeFilterTouched) {
            when {
                selectedQuickLabel == "今天" -> viewModel.applyTodayFilter()
                selectedQuickLabel == "昨天" -> viewModel.applyYesterdayFilter()
                selectedQuickLabel == "前天" -> customStart?.let { start -> customEnd?.let { end -> viewModel.applyCustomDateFilter(start, end) } }
                selectedQuickLabel == "本周" -> viewModel.applyThisWeekFilter()
                selectedQuickLabel == "上周" -> viewModel.applyLastWeekFilter()
                selectedQuickLabel == "本月" -> {
                    val now = Calendar.getInstance()
                    viewModel.setMode(true)
                    viewModel.setYearMonth(now.get(Calendar.YEAR), now.get(Calendar.MONTH))
                }
                selectedQuickLabel == "上月" -> {
                    val cal = Calendar.getInstance().apply { add(Calendar.MONTH, -1) }
                    viewModel.setMode(true)
                    viewModel.setYearMonth(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH))
                }
                selectedQuickLabel == "今年" -> {
                    viewModel.setMode(false)
                    viewModel.applyThisYearFilter()
                }
                selectedQuickLabel == "去年" -> {
                    viewModel.setMode(false)
                    viewModel.applyLastYearFilter()
                }
                selectedQuickLabel == "全部" -> viewModel.applyAllTimeFilter()
                customStart != null && customEnd != null -> viewModel.applyCustomDateFilter(customStart!!, customEnd!!)
                customStart != null || customEnd != null -> {
                    Toast.makeText(requireContext(), "\u8bf7\u5148\u9009\u62e9\u5b8c\u6574\u7684\u5f00\u59cb\u548c\u7ed3\u675f\u65e5\u671f", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                else -> viewModel.applyThisMonthFilter()
            }
        }

        selectedCategories = draftCategories.toSet()
        lastScreenRenderKey = null
        lastCategoryListRenderKey = null
        viewModel.setCurrencyFilter(selectedCurrency)
        updateUI(viewModel.uiState.value)
        currencyPopup?.dismiss()
        runCatching { dialogRef?.dismiss() }
    }

    // 左右弹窗统一走共享全宽贴底外壳（StatsBottomSheetHost）：透明无边距窗口 + 底部 0.80 高度 +
    // 仅底部操作栏一次 navInsets + 顶部把手下拉关闭。旧的 BottomSheetDialog + getIdentifier 包名写法
    // 永远返回 0 导致提前返回（从未执行到透明背景/Behavior），且根布局与底部栏双重 padding 把圆角顶起。
    if (!isAdded || !lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return
    dialogRef = com.taostudio.tapaccounting.ui.dialog.StatsBottomSheetHost.show(
        context = hostContext,
        contentView = view,
        dragHeader = view.findViewById(R.id.layout_filter_drag_header),
        bottomActions = view.findViewById(R.id.layout_filter_bottom_actions),
        heightRatio = com.taostudio.tapaccounting.ui.dialog.StatsBottomSheetHost.SHEET_HEIGHT_RATIO
    )
}

internal fun StatsFragment.showDatePicker(onDateSelected: (Long) -> Unit) {
    ElegantDatePickerSheet.show(
        context = requireContext(),
        onDateSelected = onDateSelected
    )
}

internal fun StatsFragment.showCurrencyAnchorPopup(
    anchor: View,
    options: List<String>,
    current: String?,
    onSelected: (String?) -> Unit,
    onDismiss: () -> Unit
): PopupWindow {
    val density = resources.displayMetrics.density
    fun dp(value: Int): Int = (value * density).toInt()
    val rowHeight = dp(38)
    val rowGap = dp(4)
    val panelPadding = dp(8)
    val visibleRows = options.size.coerceIn(2, 5)
    val desiredListHeight = (visibleRows * rowHeight) + ((visibleRows - 1) * rowGap)
    val desiredPopupHeight = desiredListHeight + panelPadding * 2

    val listContainer = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(panelPadding, panelPadding, panelPadding, panelPadding)
        setBackgroundResource(R.drawable.bg_currency_popup_panel)
    }
    val scroll = NestedScrollView(requireContext()).apply {
        overScrollMode = View.OVER_SCROLL_NEVER
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.MATCH_PARENT
        )
    }
    val rows = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
    scroll.addView(
        rows,
        ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    )
    listContainer.addView(scroll)

    val selectedValue = current ?: "全部币种"
    var selectedRow: View? = null
    var popupRef: PopupWindow? = null
    options.forEachIndexed { index, option ->
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                rowHeight
            ).apply { if (index > 0) topMargin = rowGap }
            setPadding(dp(10), 0, dp(10), 0)
            if (option == selectedValue) {
                setBackgroundResource(R.drawable.bg_currency_popup_option_selected)
            } else {
                setBackgroundColor(Color.TRANSPARENT)
            }
        }
        val label = TextView(requireContext()).apply {
            text = option
            textSize = 13f
            setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (option == selectedValue) R.color.brand_primary else R.color.text_primary
                )
            )
            if (option == selectedValue) {
                setTypeface(typeface, Typeface.BOLD)
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val check = ImageView(requireContext()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14))
            setImageResource(R.drawable.ic_check_circle)
            imageTintList = android.content.res.ColorStateList.valueOf(
                ContextCompat.getColor(requireContext(), R.color.brand_primary)
            )
            visibility = if (option == selectedValue) View.VISIBLE else View.INVISIBLE
        }
        row.addView(label)
        row.addView(check)
        row.setOnClickListener {
            onSelected(if (option == "全部币种") null else option)
            popupRef?.dismiss()
        }
        if (option == selectedValue) selectedRow = row
        rows.addView(row)
    }

    val anchorLoc = IntArray(2)
    anchor.getLocationOnScreen(anchorLoc)
    val availableAbove = (anchorLoc[1] - dp(12)).coerceAtLeast(dp(92))
    val popupHeight = desiredPopupHeight.coerceAtMost(availableAbove)
    val popup = PopupWindow(
        listContainer,
        anchor.width,
        popupHeight,
        true
    )
    popup.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
    popup.isOutsideTouchable = true
    popup.isClippingEnabled = true
    popup.setOnDismissListener(onDismiss)
    popupRef = popup
    try {
        if (anchor.isAttachedToWindow && anchor.windowToken != null) {
            popup.showAsDropDown(anchor, 0, -(anchor.height + popupHeight + dp(8)))
        } else {
            onDismiss()
        }
    } catch (_: BadTokenException) {
        onDismiss()
    } catch (_: IllegalStateException) {
        onDismiss()
    }

    selectedRow?.let { row ->
        scroll.post {
            val target = (row.top - rowGap).coerceAtLeast(0)
            scroll.scrollTo(0, target)
        }
    }
    return popup
}

internal fun StatsFragment.showOverviewBillList(title: String, bills: List<Bill>, emptyMessage: String) {
    if (!isAdded) return
    if (bills.isEmpty()) {
        runCatching { Toast.makeText(requireContext(), emptyMessage, Toast.LENGTH_SHORT).show() }
        return
    }
    // 状态已保存时 show() 必抛 IllegalStateException，直接吞掉避免总支出/总收入点击闪退。
    if (childFragmentManager.isStateSaved) return
    runCatching {
        BillListBottomSheet(title, bills).show(childFragmentManager, "overview_bills")
    }
}

internal fun StatsFragment.showSubCategoryDetails(
    categoryName: String,
    isExpense: Boolean = isCategoryExpense
) {
    if (!isAdded) return
    val categoryBills = runCatching {
        viewModel.getBillsForCategory(categoryName, isExpense)
            .filter { matchesSelectedCategories(it) }
    }.getOrDefault(emptyList())
    fun showBillsSafe(tag: String, list: List<Bill>) {
        if (!isAdded || childFragmentManager.isStateSaved) return
        runCatching { BillListBottomSheet(tag, list).show(childFragmentManager, "bills") }
    }
    val hasSubCategories = categoryBills.any { bill ->
        val normalized = bill.categoryName.removePrefix("退款：").removePrefix("退款·").trim()
        val parts = normalized.split(Regex("\\s*>\\s*|/::/| - |::|·"))
        parts.size >= 2 && parts[1].trim().isNotEmpty()
    }
    if (!hasSubCategories) {
        if (categoryBills.isEmpty()) {
            runCatching { Toast.makeText(requireContext(), "暂无该分类账单", Toast.LENGTH_SHORT).show() }
        } else {
            showBillsSafe(categoryName, categoryBills)
        }
        return
    }

    val subStats = linkedMapOf<String, Double>()
    val selectedCurrency = viewModel.uiState.value.selectedCurrency
    categoryBills.forEach { bill ->
        val amount = StatsAmountResolver.resolve(bill, selectedCurrency)
        val sub = extractSecondLevelCategory(bill.categoryName)
        val contribution = BillStatsContribution.from(bill, amount)
        val catAmt = if (isExpense) contribution.expense else contribution.income
        if (catAmt != 0.0) subStats[sub] = (subStats[sub] ?: 0.0) + catAmt
    }
    val filteredSubStats = subStats.filterValues { it > 0 }
    if (filteredSubStats.isEmpty()) {
        if (categoryBills.isEmpty()) {
            runCatching { Toast.makeText(requireContext(), "暂无该分类账单", Toast.LENGTH_SHORT).show() }
        } else {
            showBillsSafe(categoryName, categoryBills)
        }
        return
    }
    val total = filteredSubStats.values.sum()

    val sheet = SubCategoryBottomSheet(
        title = categoryName,
        isExpense = isExpense,
        subStats = filteredSubStats,
        totalAmount = total,
        colors = chartColors,
        currencySymbol = selectedCurrency
            ?.let { CurrencyManager.getSymbol(it) } ?: "¥"
    ) { subCategory ->
        if (!isAdded) return@SubCategoryBottomSheet
        val bills = categoryBills.filter { extractSecondLevelCategory(it.categoryName) == subCategory }
        if (bills.isEmpty()) {
            runCatching { Toast.makeText(requireContext(), "\u6682\u65E0\u8BE5\u5206\u7C7B\u8D26\u5355", Toast.LENGTH_SHORT).show() }
        } else {
            showBillsSafe(subCategory, bills)
        }
    }
    if (!isAdded || childFragmentManager.isStateSaved) return
    runCatching { sheet.show(childFragmentManager, "sub_categories") }
}
