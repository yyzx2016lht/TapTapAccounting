package com.taostudio.tapaccounting.ui.main.stats

import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.github.mikephil.charting.charts.PieChart
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.PieData
import com.github.mikephil.charting.data.PieDataSet
import com.github.mikephil.charting.data.PieEntry
import com.github.mikephil.charting.formatter.ValueFormatter
import com.github.mikephil.charting.highlight.Highlight
import com.github.mikephil.charting.listener.OnChartValueSelectedListener
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.BillColors
import com.taostudio.tapaccounting.CategoryIconHelper
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.ui.activity.EditBillActivity
import com.taostudio.tapaccounting.ui.billdetail.BillDetailDataLoader
import com.taostudio.tapaccounting.ui.billdetail.BillDetailSheetActions
import com.taostudio.tapaccounting.ui.billdetail.BillDetailSheetBinder
import com.taostudio.tapaccounting.ui.billdetail.BillDetailSheetRequest
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

private fun prepareStatsSheetWindow(dialog: Dialog?, contentView: View) {
    val bsDialog = dialog as? BottomSheetDialog ?: return
    bsDialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
        ?.setBackgroundColor(Color.TRANSPARENT)
    EdgeToEdgeInsets.prepareBottomSheetDialog(bsDialog.window, contentView)
}

internal fun computeBalancedPieRotation(values: List<Float>, total: Double): Float {
    if (values.size <= 1 || total <= 0.0) return 270f
    val sweeps = values.map { (it / total * 360.0).toFloat() }
    val labeled = values.map { (it / total * 100.0) >= PIE_MIN_LABEL_PERCENT }
    if (labeled.count { it } <= 1) return 270f

    var bestAngle = 270f
    var bestScore = Float.MAX_VALUE
    val minGap = 0.28f
    for (candidate in 0 until 360 step 6) {
        var start = candidate.toFloat()
        val leftY = mutableListOf<Float>()
        val rightY = mutableListOf<Float>()
        var edgePenalty = 0f
        sweeps.forEachIndexed { index, sweep ->
            if (labeled[index]) {
                val center = start + sweep / 2f
                val rad = Math.toRadians(center.toDouble())
                val y = sin(rad).toFloat()
                val x = cos(rad).toFloat()
                if (x >= 0f) rightY.add(y) else leftY.add(y)
                val absY = abs(y)
                if (absY > 0.90f) {
                    edgePenalty += (absY - 0.90f) * 2.5f
                }
            }
            start += sweep
        }

        fun sideScore(points: List<Float>): Float {
            if (points.size <= 1) return 0f
            val sorted = points.sorted()
            var score = 0f
            for (i in 1 until sorted.size) {
                val gap = sorted[i] - sorted[i - 1]
                if (gap < minGap) score += (minGap - gap)
            }
            return score
        }

        val score = sideScore(leftY) + sideScore(rightY) + edgePenalty
        if (score < bestScore) {
            bestScore = score
            bestAngle = candidate.toFloat()
        }
    }
    return bestAngle
}

class SubCategoryBottomSheet(
    private val title: String,
    private val isExpense: Boolean,
    private val subStats: Map<String, Double>,
    private val totalAmount: Double,
    private val colors: List<Int>,
    private val currencySymbol: String,
    private val onSubCategoryClick: (String) -> Unit
) : BottomSheetDialogFragment() {

    private lateinit var rootView: View
    private lateinit var rvSub: RecyclerView
    private lateinit var tvTip: TextView
    private lateinit var categoryAdapter: CategoryStatsAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val root = inflater.inflate(R.layout.bottom_sheet_category_report, container, false)
        rootView = root
        root.findViewById<TextView>(R.id.tv_sheet_title).text = title
        tvTip = root.findViewById(R.id.tv_sub_category_tip)

        // 先构建并排序 categoryStats
        val categoryStats = subStats.map { (name, amount) ->
            CategoryStat(
                categoryName = name,
                amount = amount,
                percentage = if (totalAmount > 0) (amount / totalAmount * 100).toFloat() else 0f,
                amountDiffFromLastPeriod = 0.0
            )
        }.sortedByDescending { it.amount }

        // 缓存排序后的类目列表，用于饼图与列表颜色对齐
        val sortedCategoryNames = categoryStats.map { it.categoryName }

        val pieChart = root.findViewById<PieChart>(R.id.pie_chart_sub)

        rvSub = root.findViewById(R.id.rv_sub_categories)
        rvSub.layoutManager = LinearLayoutManager(requireNotNull(context) { "SubCategoryBottomSheet context null" })
        // 构造即带首帧行（CategoryStatsAdapter init 已落定 displayRows），不再空白。
        val safeColors = colors.ifEmpty { listOf(android.graphics.Color.GRAY) }
        categoryAdapter = CategoryStatsAdapter(safeColors, categoryStats, isExpense, currencySymbol) {
            if (isAdded) onSubCategoryClick(it)
        }
        rvSub.adapter = categoryAdapter

        runCatching { setupPieChart(pieChart) }
        runCatching { updatePieChart(pieChart, sortedCategoryNames) }
        return root
    }

    override fun onStart() {
        super.onStart()
        if (!::rootView.isInitialized) return
        val dialog = dialog as? BottomSheetDialog ?: return
        runCatching { prepareStatsSheetWindow(dialog, rootView) }
        val sheet = dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet) ?: return
        val maxHeight = runCatching { (resources.displayMetrics.heightPixels * 0.88f).toInt() }
            .getOrDefault(ViewGroup.LayoutParams.WRAP_CONTENT)
        runCatching {
            BottomSheetBehavior.from(sheet).apply {
                skipCollapsed = true
                isFitToContents = true
                isHideable = true
                isDraggable = true
                state = BottomSheetBehavior.STATE_EXPANDED
            }
        }
        sheet.post {
            if (!isAdded) return@post
            runCatching {
                val contentHeight = (sheet as? ViewGroup)?.getChildAt(0)?.measuredHeight
                    ?: sheet.measuredHeight
                val desiredHeight = minOf(contentHeight, maxHeight).coerceAtLeast(1)
                sheet.layoutParams = sheet.layoutParams.apply {
                    height = desiredHeight
                }
                sheet.requestLayout()
            }
        }
    }

    private fun setupPieChart(pieChart: PieChart) {
        val ctx = context ?: return
        pieChart.description.isEnabled = false
        pieChart.legend.isEnabled = false
        pieChart.isDrawHoleEnabled = true
        pieChart.setHoleColor(ContextCompat.getColor(ctx, R.color.surface_card))
        pieChart.setTransparentCircleColor(ContextCompat.getColor(ctx, R.color.surface_card))
        pieChart.setTransparentCircleAlpha(0)
        pieChart.holeRadius = 56f
        pieChart.rotationAngle = 270f
        pieChart.isRotationEnabled = true
        pieChart.setDrawCenterText(true)
        pieChart.setUsePercentValues(true)
        pieChart.setEntryLabelColor(Color.TRANSPARENT)
        pieChart.setExtraOffsets(28f, 14f, 28f, 14f)
        pieChart.setNoDataText("暂无图表数据")
        pieChart.setNoDataTextColor(ContextCompat.getColor(ctx, R.color.text_tertiary))
        pieChart.useSmallSliceLabelRenderer()
        pieChart.setOnChartValueSelectedListener(object : OnChartValueSelectedListener {
            override fun onValueSelected(e: Entry?, h: Highlight?) {
                val label = (e as? PieEntry)?.label ?: return
                categoryAdapter.pinCategory(label)
                (rvSub.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(0, 0)
                rvSub.post { rvSub.smoothScrollToPosition(0) }
            }

            override fun onNothingSelected() {
                categoryAdapter.clearPinCategory()
            }
        })
    }

    private fun updatePieChart(pieChart: PieChart, sortedCategoryNames: List<String>) {
        // 空 palette 兜底：避免 colors[index % 0] ArithmeticException / colors[0] 越界。
        val safeColors = colors.ifEmpty { listOf(Color.GRAY) }
        // 同步颜色到列表，使图表和列表颜色一致
        val colorByName = sortedCategoryNames.mapIndexed { index, name ->
            name to safeColors[index % safeColors.size]
        }.toMap()
        runCatching { categoryAdapter.setColorMap(colorByName) }

        val chartNames = sortedCategoryNames.filter { (subStats[it] ?: 0.0) > 0.0 }
        if (chartNames.isEmpty() || totalAmount <= 0.0) {
            tvTip.visibility = View.GONE
            pieChart.clear()
            pieChart.invalidate()
            return
        }
        tvTip.visibility = View.VISIBLE

        // build entries in the same order as the list
        val entries = chartNames.map { name ->
            val amount = subStats[name] ?: 0.0
            PieEntry(amount.toFloat(), name)
        }
        val dataSet = SmallSliceLabelPieDataSet(entries, totalAmount)
        val labeledCount = entries.count { dataSet.shouldShowLabel(it) }

        val sliceColors = chartNames.map { colorByName[it] ?: safeColors[0] }
        dataSet.colors = sliceColors
        dataSet.xValuePosition = PieDataSet.ValuePosition.OUTSIDE_SLICE
        dataSet.yValuePosition = PieDataSet.ValuePosition.OUTSIDE_SLICE
        dataSet.valueLinePart1OffsetPercentage = 100f
        dataSet.valueLinePart1Length = if (labeledCount >= 8) 0.24f else 0.30f
        dataSet.valueLinePart2Length = if (labeledCount >= 8) 0.45f else 0.65f
        dataSet.selectionShift = 4f
        dataSet.setValueLineVariableLength(true)
        dataSet.setUsingSliceColorAsValueLineColor(true)

        dataSet.valueTextSize = when {
            labeledCount >= 12 -> 7.5f
            labeledCount >= 9 -> 8.0f
            else -> 9.0f
        }
        dataSet.setValueTextColors(sliceColors)
        
        dataSet.valueFormatter = object : ValueFormatter() {
            override fun getFormattedValue(value: Float): String = ""
            override fun getPieLabel(value: Float, pieEntry: PieEntry): String {
                if (!dataSet.shouldShowLabel(pieEntry)) return ""
                val pct = if (totalAmount > 0) (pieEntry.value / totalAmount * 100f) else 0f
                return "${pieEntry.label} ${String.format(Locale.getDefault(), "%.1f%%", pct)}"
            }
        }

        pieChart.data = PieData(dataSet)
        pieChart.setDrawEntryLabels(false)
        val centerSubtitle = if (isExpense) "子分类支出" else "子分类收入"
        pieChart.centerText = "$currencySymbol${AmountFormatHelper.formatAmount(totalAmount)}\n$centerSubtitle"
        pieChart.rotationAngle = computeBalancedPieRotation(entries.map { it.value }, totalAmount)
        pieChart.setCenterTextSize(12f)
        context?.let { pieChart.setCenterTextColor(ContextCompat.getColor(it, R.color.text_primary)) }
        if (isAdded) runCatching { pieChart.animateY(260) }
        pieChart.invalidate()
    }
}

class BillListBottomSheet(
    private val title: String,
    initialBills: List<Bill>
) : BottomSheetDialogFragment() {
    companion object {
        private const val DEFAULT_VISIBLE_BILL_COUNT = 5
    }

    private val dfDate = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    private var newestFirst = true
    private var bills: List<Bill> = initialBills
    private var displayBills: List<Bill> = emptyList()
    private var hasResumedOnce = false

    private lateinit var rootView: View
    private lateinit var rvBills: RecyclerView
    private lateinit var tvSheetTitle: TextView
    private lateinit var btnSortTime: TextView
    private lateinit var adapter: RecyclerView.Adapter<RecyclerView.ViewHolder>
    private var sheetCallback: BottomSheetBehavior.BottomSheetCallback? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val root = inflater.inflate(R.layout.bottom_sheet_bill_list, container, false)
        rootView = root
        tvSheetTitle = root.findViewById(R.id.tv_sheet_title)
        btnSortTime = root.findViewById(R.id.btn_sheet_sort_time)
        rvBills = root.findViewById(R.id.rv_sheet_bills)

        rvBills.layoutManager = LinearLayoutManager(root.context)
        adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
                val itemView = LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_home_transaction, parent, false)
                return object : RecyclerView.ViewHolder(itemView) {}
            }

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                // 快速切换排序/刷新时 Diff/notify 间隙可能越界，直接跳过等待下一帧。
                if (position !in displayBills.indices) return
                val bill = displayBills[position]
                runCatching { bindBillItem(holder.itemView, bill) }
                holder.itemView.setOnClickListener {
                    if (!isAdded || parentFragmentManager.isStateSaved) return@setOnClickListener
                    val hostActivity = activity ?: return@setOnClickListener
                    runCatching {
                        if (Prefs.isIndependentDetailEnabled(hostActivity) && bill.id > 0L) {
                            com.taostudio.tapaccounting.ui.activity.BillDetailActivity.start(hostActivity, bill.id)
                        } else {
                            BillDetailBottomSheet(bill)
                                .show(parentFragmentManager, "bill_detail_${bill.id}_${System.currentTimeMillis()}")
                        }
                    }
                }
            }

            override fun getItemCount(): Int = displayBills.size
        }
        rvBills.adapter = adapter

        btnSortTime.setOnClickListener {
            newestFirst = !newestFirst
            applySort()
        }

        applySort()
        return root
    }

    override fun onResume() {
        super.onResume()
        if (!hasResumedOnce) {
            hasResumedOnce = true
            return
        }
        if (!isAdded) return
        val appContext = context?.applicationContext ?: return
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                val ids = bills.map { it.id }.filter { it > 0L }
                bills = withContext(Dispatchers.IO) {
                    if (ids.isEmpty()) emptyList()
                    else AppDatabase.getDatabase(appContext).billDao().getBillsByIds(ids)
                }
                if (isAdded) applySort()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!::rootView.isInitialized || !::rvBills.isInitialized) return
        val bsDialog = dialog as? BottomSheetDialog ?: return
        runCatching { prepareStatsSheetWindow(bsDialog, rootView) }
        val bottomSheet =
            bsDialog.findViewById<FrameLayout>(com.google.android.material.R.id.design_bottom_sheet)
                ?: return
        val behavior = runCatching { BottomSheetBehavior.from(bottomSheet) }.getOrNull() ?: return

        runCatching {
            bottomSheet.layoutParams = bottomSheet.layoutParams.apply {
                height = ViewGroup.LayoutParams.MATCH_PARENT
            }
        }

        behavior.isFitToContents = false
        behavior.isHideable = true
        behavior.isDraggable = true
        behavior.skipCollapsed = false

        rootView.post {
            if (!isAdded) return@post
            runCatching {
                // 让 rootView 撑满整个 BottomSheet 容器，这样 RecyclerView 凭借 weight=1 会自动填满屏幕，
                // 上滑时就能直接看到已经渲染好的内容，而不需要等待状态变为 EXPANDED 才去修改高度。
                rootView.layoutParams = rootView.layoutParams.apply {
                    height = ViewGroup.LayoutParams.MATCH_PARENT
                }

                val targetSheetHeight = computeTargetSheetHeight()
                behavior.peekHeight = targetSheetHeight
                behavior.expandedOffset = 0
                sheetCallback?.let(behavior::removeBottomSheetCallback)
                behavior.state = BottomSheetBehavior.STATE_COLLAPSED
            }
        }
    }

    private fun applySort() {
        if (!::tvSheetTitle.isInitialized || !::btnSortTime.isInitialized || !::adapter.isInitialized) return
        displayBills = sortBillsForSheet(bills, newestFirst)
        tvSheetTitle.text = "$title (${displayBills.size}条)"
        btnSortTime.text = if (newestFirst) "时间 ↓" else "时间 ↑"
        runCatching { adapter.notifyDataSetChanged() }
    }

    private fun computeSheetChromeHeight(): Int {
        val recyclerTop = rvBills.top.takeIf { it > 0 } ?: 0
        return recyclerTop
    }

    private fun computeTargetSheetHeight(): Int {
        if (!::rvBills.isInitialized) return 1
        val chromeHeight = computeSheetChromeHeight()
        val listHeight = computeListHeight(DEFAULT_VISIBLE_BILL_COUNT) // 刚好显示 5 条
        val screenHeight = runCatching { resources.displayMetrics.heightPixels }.getOrDefault(0)
        // 与可单测的 computeBillSheetTargetHeight 同口径（封顶 0.9 屏）。
        return computeBillSheetTargetHeight(chromeHeight, listHeight, screenHeight)
    }

    private fun computeListHeight(itemCount: Int): Int {
        if (itemCount <= 0) return 0
        val visibleCount = itemCount.coerceAtMost(displayBills.size)
        if (visibleCount <= 0) return rvBills.paddingTop

        // 逐条测量前 N 条真实高度（而非用单条高度乘法），
        // 避免字体缩放/文案长度差异导致第 6 条露出一截。
        val measuredContentHeight = (0 until visibleCount).sumOf { position ->
            measureBillItemHeight(position)
        }
        return measuredContentHeight + rvBills.paddingTop
    }

    private fun measureBillItemHeight(position: Int): Int {
        if (!::rvBills.isInitialized || !::adapter.isInitialized) {
            return (72 * (rvBills.takeIf { ::rvBills.isInitialized }?.resources?.displayMetrics?.density ?: 3f)).toInt()
        }
        return runCatching {
            val widthSpec = View.MeasureSpec.makeMeasureSpec(
                rvBills.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels,
                View.MeasureSpec.EXACTLY
            )
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            val holder = adapter.createViewHolder(rvBills, 0)
            if (position in displayBills.indices) {
                adapter.bindViewHolder(holder, position)
            }
            holder.itemView.measure(widthSpec, heightSpec)
            holder.itemView.measuredHeight
                .takeIf { it > 0 }
                ?: (72 * resources.displayMetrics.density).toInt()
        }.getOrDefault((72 * resources.displayMetrics.density).toInt())
    }

    private fun bindBillItem(itemView: View, bill: Bill) {
        val tvCategory = itemView.findViewById<TextView>(R.id.tv_bill_category) ?: return
        val tvAmount = itemView.findViewById<TextView>(R.id.tv_bill_amount) ?: return
        val tvDetail = itemView.findViewById<TextView>(R.id.tv_bill_detail) ?: return
        val tvTime = itemView.findViewById<TextView>(R.id.tv_bill_time) ?: return
        val ivIcon = itemView.findViewById<ImageView>(R.id.iv_bill_category_icon) ?: return
        val iconContainer = itemView.findViewById<View>(R.id.layout_icon_container) ?: return

        val isTransfer = bill.type == Bill.TYPE_TRANSFER
        val isRepayment = isTransfer && bill.subType == Bill.SUBTYPE_REPAYMENT
        val isRefund = bill.subType == Bill.SUBTYPE_REFUND
        // 用行 View 的 context（绝不用 requireContext），detach 时也不抛 IllegalStateException。
        val prefsContext = itemView.context
        val showCategoryIcon = runCatching { Prefs.isShowBillCategoryIcon(prefsContext) }.getOrDefault(true)
        val showFullCategory = runCatching { Prefs.isShowBillFullCategory(prefsContext) }.getOrDefault(true)
        val remarkPriority = runCatching { Prefs.isBillRemarkPriority(prefsContext) }.getOrDefault(false)
        val baseCategoryName = stripRefundPrefix(bill.categoryName)
        val symbol = runCatching { CurrencyManager.getSymbol(bill.currency) }.getOrDefault("¥")

        val ctx = itemView.context
        itemView.setBackgroundResource(R.drawable.bg_bill_group_single)
        val circleBgColor = when {
            isRefund -> ContextCompat.getColor(ctx, R.color.surface_secondary)
            bill.type == Bill.TYPE_EXPENSE -> ContextCompat.getColor(ctx, R.color.expense_soft)
            bill.type == Bill.TYPE_INCOME -> ContextCompat.getColor(ctx, R.color.income_soft)
            else -> ContextCompat.getColor(ctx, R.color.surface_secondary)
        }
        iconContainer.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(circleBgColor)
        }
        tvCategory.setTextColor(
            ContextCompat.getColor(ctx, if (isRefund) R.color.text_tertiary else R.color.text_primary)
        )
        tvDetail.setTextColor(
            ContextCompat.getColor(ctx, if (isRefund) R.color.text_tertiary else R.color.text_secondary)
        )
        tvTime.setTextColor(ContextCompat.getColor(ctx, R.color.text_tertiary))

        val categoryText = when {
            isRepayment -> "还款"
            isTransfer -> "转账"
            else -> BillDisplayFormatter.formatCategoryByPreference(bill.categoryName, showFullCategory).ifEmpty { "未分类" }
        }
        val (primaryText, secondaryText) = BillDisplayFormatter.resolvePrimarySecondaryText(
            categoryText = categoryText,
            remarkText = bill.remark,
            suffixText = bill.accountName,
            remarkPriority = remarkPriority
        )
        tvCategory.text = primaryText

        val refundAmount = BillDisplayFormatter.refundAmountOfExpenseBill(bill)
        tvAmount.text = if (!isRefund && bill.type == Bill.TYPE_EXPENSE && refundAmount > 0.0) {
            BillDisplayFormatter.buildRefundedExpenseAmountText(
                netAmount = bill.amount,
                originalAmount = BillDisplayFormatter.originalAmountOfExpenseBill(bill),
                currency = bill.currency
            )
        } else {
            val sign = when {
                isRefund -> ""
                bill.type == Bill.TYPE_EXPENSE -> "-"
                bill.type == Bill.TYPE_INCOME -> "+"
                else -> ""
            }
            "$sign$symbol${AmountFormatHelper.formatAmount(bill.amount)}"
        }
        tvAmount.setTextColor(
            when {
                isRefund -> ContextCompat.getColor(ctx, R.color.text_tertiary)
                bill.type == Bill.TYPE_EXPENSE -> BillColors.expense
                bill.type == Bill.TYPE_INCOME -> BillColors.income
                else -> ContextCompat.getColor(ctx, R.color.text_secondary)
            }
        )

        if (secondaryText.isNotBlank()) {
            tvDetail.text = secondaryText
            tvDetail.visibility = View.VISIBLE
        } else {
            tvDetail.visibility = View.GONE
        }
        tvTime.text = dfDate.format(Date(bill.time))
        tvTime.visibility = View.VISIBLE

        if (!showCategoryIcon) {
            iconContainer.setBackgroundColor(Color.TRANSPARENT)
            iconContainer.layoutParams = iconContainer.layoutParams.apply {
                val widthPx = (itemView.resources.displayMetrics.density * 10).toInt()
                val heightPx = (itemView.resources.displayMetrics.density * 44).toInt()
                width = widthPx
                height = heightPx
            }
            ivIcon.clearColorFilter()
            ivIcon.layoutParams = ivIcon.layoutParams.apply {
                val px = (ivIcon.resources.displayMetrics.density * 6).toInt()
                width = px
                height = px
            }
            ivIcon.setImageResource(
                when (bill.type) {
                    Bill.TYPE_EXPENSE -> R.drawable.bg_bill_dot_expense
                    Bill.TYPE_INCOME -> R.drawable.bg_bill_dot_income
                    else -> R.drawable.bg_bill_dot_neutral
                }
            )
        } else {
            iconContainer.layoutParams = iconContainer.layoutParams.apply {
                val widthPx = (itemView.resources.displayMetrics.density * 44).toInt()
                val heightPx = (itemView.resources.displayMetrics.density * 44).toInt()
                width = widthPx
                height = heightPx
            }
            val iconLookupName = if (isRefund) baseCategoryName else bill.categoryName
            val iconLookupType = if (isRefund) Bill.TYPE_EXPENSE else bill.type
            val iconTint = when {
                isRefund -> ContextCompat.getColor(ctx, R.color.text_tertiary)
                bill.type == Bill.TYPE_EXPENSE -> BillColors.expense
                bill.type == Bill.TYPE_INCOME -> BillColors.income
                else -> ContextCompat.getColor(ctx, R.color.text_tertiary)
            }
            ivIcon.layoutParams = ivIcon.layoutParams.apply {
                val px = (ivIcon.resources.displayMetrics.density * 21).toInt()
                width = px
                height = px
            }
            ivIcon.setImageResource(R.mipmap.ic_launcher)
            ivIcon.setColorFilter(iconTint)
            // 跟随 Fragment 视图生命周期：退出即取消，不再裸 CoroutineScope 泄漏；
            // 用 applicationContext 查库避免持有 Activity，Glide 绑定 ivIcon 且双重校验 tag/isAdded。
            val iconTag = "$iconLookupType|$iconLookupName"
            ivIcon.tag = iconTag
            val viewScope = runCatching { viewLifecycleOwner.lifecycleScope }.getOrNull() ?: return
            viewScope.launch {
                val appContext = ivIcon.context.applicationContext
                val iconUrl = withContext(Dispatchers.IO) {
                    runCatching { CategoryIconHelper.findCategoryIcon(appContext, iconLookupName, iconLookupType) }
                        .getOrDefault("")
                }
                if (!isAdded) return@launch
                if (iconUrl.isNotEmpty() && ivIcon.tag == iconTag) {
                    runCatching {
                        Glide.with(ivIcon)
                            .load(iconUrl)
                            .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                            .into(ivIcon)
                    }
                }
            }
        }
    }

    private fun stripRefundPrefix(categoryName: String): String {
        val prefix = "退款："
        return if (categoryName.startsWith(prefix)) categoryName.removePrefix(prefix).trim() else categoryName.trim()
    }
}

class BillDetailBottomSheet(
    private val bill: Bill
) : BottomSheetDialogFragment() {

    private lateinit var rootView: View

    /**
     * 统计页只读弹层：保留 BottomSheetDialogFragment 外壳（生命周期不动），
     * 视图绑定统一交给 [BillDetailSheetBinder]，只留「编辑」可用。
     */
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val root = inflater.inflate(R.layout.layout_bill_detail_bottom_sheet, container, false)
        rootView = root
        val ctx = context ?: return root
        val request = BillDetailSheetRequest(bill = bill, readOnly = true)
        val loader = BillDetailDataLoader(ctx)
        val scope = runCatching { viewLifecycleOwner.lifecycleScope }.getOrNull() ?: return root
        val actions = object : BillDetailSheetActions(
            context = ctx,
            scope = scope
        ) {
            override fun onEdit(bill: Bill) {
                val hostActivity = activity ?: return
                val intent = Intent(hostActivity, EditBillActivity::class.java).apply {
                    putExtra("BILL_ID", bill.id)
                }
                runCatching { hostActivity.startActivity(intent) }
                dismissAllowingStateLoss()
            }
        }
        actions.attach(dismiss = { dismissAllowingStateLoss() }, recyclerView = null)

        runCatching { BillDetailSheetBinder.bind(ctx, root, loader.initialState(request), actions, scope) }
        applyStatsDetailEnhancements(root)
        scope.launch {
            runCatching {
                val model = loader.load(request)
                if (!isAdded) return@launch
                BillDetailSheetBinder.bind(ctx, root, model, actions, scope)
                applyStatsDetailEnhancements(root)
            }
        }
        return root
    }

    override fun onStart() {
        super.onStart()
        if (!::rootView.isInitialized) return
        runCatching { prepareStatsSheetWindow(dialog, rootView) }
    }

    private fun applyStatsDetailEnhancements(root: View) {
        val ctx = context ?: return
        if (bill.type == Bill.TYPE_TRANSFER) {
            root.findViewById<TextView>(R.id.tv_detail_amount)
                ?.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary))
        }
        val refunded = BillDisplayFormatter.refundAmountOfExpenseBill(bill)
        if (bill.subType != Bill.SUBTYPE_REFUND && bill.type == Bill.TYPE_EXPENSE && refunded > 0.0) {
            val original = BillDisplayFormatter.originalAmountOfExpenseBill(bill)
            root.findViewById<TextView>(R.id.tv_detail_amount_formula)?.apply {
                text = "原金额 ${BillDisplayFormatter.formatMoney(original, bill.currency)} · 退款 ${BillDisplayFormatter.formatMoney(refunded, bill.currency)} · 实付 ${BillDisplayFormatter.formatMoney(bill.amount, bill.currency)}"
                visibility = View.VISIBLE
            }
        }
    }
}


