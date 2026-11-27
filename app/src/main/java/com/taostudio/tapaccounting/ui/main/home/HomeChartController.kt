package com.taostudio.tapaccounting.ui.main.home

import com.taostudio.tapaccounting.BillColors
import android.text.SpannableString
import android.view.View
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.Log
import android.view.LayoutInflater
import android.widget.TextView
import androidx.fragment.app.Fragment
import com.github.mikephil.charting.charts.BarChart
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.BarData
import com.github.mikephil.charting.data.BarDataSet
import com.github.mikephil.charting.data.BarEntry
import com.github.mikephil.charting.formatter.ValueFormatter
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.logic.BillStatsContribution
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Bill
import android.graphics.Typeface
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

internal class HomeChartController(
    private val fragment: Fragment,
    private val barChart: BarChart,
    private val tvChartTotal: TextView,
    private val tvChartTitle: TextView,
    private val tvChartCaption: TextView,
    private val tvMonthExpense: TextView,
    private val tvMonthIncome: TextView,
    private val tvMonthBalance: TextView,
    private val homeAdapter: HomeAdapter,
    private val homeViewModel: HomeViewModel,
    private val getCurrentType: () -> Int,
    private val setCurrentType: (Int) -> Unit,
    private val getCurrentTimeRange: () -> Int,
    private val setCurrentTimeRange: (Int) -> Unit,
    private val getIsChartHidden: () -> Boolean,
    private val setIsChartHidden: (Boolean) -> Unit,
    private val setChartAllowedByState: (Boolean) -> Unit,
    private val getSelectedYear: () -> Int,
    private val getSelectedMonth: () -> Int,
    private val getRoundedBarChartRenderer: () -> RoundedBarChartRenderer?,
    private val setRoundedBarChartRenderer: (RoundedBarChartRenderer?) -> Unit,
    private val dfChartKey: SimpleDateFormat,
    private val dfWeekday: SimpleDateFormat,
    private val dfDay: SimpleDateFormat,
) {
    fun setupChart() {
        barChart.apply {
            description.isEnabled = false
            setDrawGridBackground(false)
            setDrawBorders(false)
            setScaleEnabled(false)
            isDoubleTapToZoomEnabled = false
            setTouchEnabled(false)
            isHighlightPerTapEnabled = false
            isHighlightPerDragEnabled = false
            setNoDataText("暂无图表数据")
            setNoDataTextColor(fragment.requireContext().getColor(R.color.text_tertiary))
            // 顶部留白 14dp：最高柱的柱顶金额不被卡片顶边截断。
            setExtraOffsets(0f, 14f, 0f, 4f)

            axisLeft.axisMinimum = 0f
            axisLeft.setDrawGridLines(false)
            axisLeft.setDrawLabels(false)
            axisLeft.setDrawAxisLine(false)
            axisRight.isEnabled = false

            xAxis.position = XAxis.XAxisPosition.BOTTOM
            xAxis.setDrawGridLines(false)
            xAxis.setDrawAxisLine(true)
            xAxis.axisLineColor = fragment.requireContext().getColor(R.color.divider_soft)
            xAxis.axisLineWidth = 1f
            xAxis.granularity = 1f

            legend.isEnabled = false
            val renderer = RoundedBarChartRenderer(this, animator, viewPortHandler)
            setRoundedBarChartRenderer(renderer)
            setRenderer(renderer)
        }
    }

    fun updateChartTitleLabel() {
        val typeStr = when (getCurrentType()) {
            2 -> "收支"
            1 -> "收入"
            else -> "支出"
        }
        val rangeStr = when (getCurrentTimeRange()) {
            0 -> "最近7日"
            1 -> "最近15日"
            2 -> "本周"
            else -> ""
        }
        tvChartTitle.text = "$rangeStr$typeStr"
    }

    fun syncTrendCardState(): Boolean {
        val showByGlobalSwitch = Prefs.isShowHomeTrendCard(fragment.requireContext())
        val isCurrentMonth = getSelectedYear() == Calendar.getInstance().get(Calendar.YEAR) &&
            getSelectedMonth() == (Calendar.getInstance().get(Calendar.MONTH) + 1)
        setIsChartHidden(!showByGlobalSwitch)

        val shouldShow = showByGlobalSwitch && isCurrentMonth
        setChartAllowedByState(shouldShow)
        val changed = homeAdapter.showChart != shouldShow
        homeAdapter.showChart = shouldShow
        return changed
    }

    fun refreshTrendCardVisibility(forceResubmit: Boolean = false) {
        val changed = syncTrendCardState()
        if (forceResubmit || changed) {
            homeAdapter.submitList(homeViewModel.uiState.value.monthlyBills)
        }
    }

    fun showChartSettingsDialog() {
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(fragment.requireContext())
        val view = LayoutInflater.from(fragment.requireContext()).inflate(R.layout.layout_chart_settings_bottom_sheet, null)
        dialog.setContentView(view)

        var tempType = getCurrentType()
        if (tempType == 1) tempType = 2
        var tempRange = getCurrentTimeRange()
        var tempHidden = !Prefs.isShowHomeTrendCard(fragment.requireContext())

        val tvTypeExpense = view.findViewById<TextView>(R.id.tvTypeExpense)
        val tvTypeBoth = view.findViewById<TextView>(R.id.tvTypeBoth)
        val tvRangeWeek = view.findViewById<TextView>(R.id.tvRangeWeek)
        val tvRange7d = view.findViewById<TextView>(R.id.tvRange7d)
        val tvRange15d = view.findViewById<TextView>(R.id.tvRange15d)
        val tvRangeHide = view.findViewById<TextView>(R.id.tvRangeHide)
        val btnConfirm = view.findViewById<TextView>(R.id.btnConfirmSettings)

        fun updateTypeBg() {
            val selectedColor = ContextCompat.getColor(fragment.requireContext(), R.color.text_primary)
            val normalColor = ContextCompat.getColor(fragment.requireContext(), R.color.text_secondary)
            fun style(tv: TextView, on: Boolean) {
                tv.setBackgroundResource(if (on) R.drawable.bg_segment_on_pill else 0)
                tv.elevation = 0f
                tv.setTextColor(if (on) selectedColor else normalColor)
                tv.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            }
            style(tvTypeExpense, tempType == 0)
            style(tvTypeBoth, tempType == 2)
        }

        fun updateRangeBg() {
            val selectedColor = ContextCompat.getColor(fragment.requireContext(), R.color.text_primary)
            val normalColor = ContextCompat.getColor(fragment.requireContext(), R.color.text_secondary)
            fun style(tv: TextView, on: Boolean) {
                tv.setBackgroundResource(if (on) R.drawable.bg_segment_on_pill else 0)
                tv.elevation = 0f
                tv.setTextColor(if (on) selectedColor else normalColor)
                tv.setTypeface(null, if (on) Typeface.BOLD else Typeface.NORMAL)
            }
            style(tvRangeWeek, !tempHidden && tempRange == 2)
            style(tvRange7d, !tempHidden && tempRange == 0)
            style(tvRange15d, !tempHidden && tempRange == 1)
            style(tvRangeHide, tempHidden)
        }

        tvTypeExpense.setOnClickListener { tempType = 0; updateTypeBg() }
        tvTypeBoth.setOnClickListener { tempType = 2; updateTypeBg() }
        tvRangeWeek.setOnClickListener { tempRange = 2; tempHidden = false; updateRangeBg() }
        tvRange7d.setOnClickListener { tempRange = 0; tempHidden = false; updateRangeBg() }
        tvRange15d.setOnClickListener { tempRange = 1; tempHidden = false; updateRangeBg() }
        tvRangeHide.setOnClickListener { tempHidden = true; updateRangeBg() }

        updateTypeBg()
        updateRangeBg()

        btnConfirm.setOnClickListener {
            setCurrentType(tempType)
            setCurrentTimeRange(tempRange)
            setIsChartHidden(tempHidden)
            Prefs.setShowHomeTrendCard(fragment.requireContext(), !tempHidden)
            updateChartTitleLabel()
            refreshTrendCardVisibility(forceResubmit = true)
            homeViewModel.setChartSettings(getCurrentTimeRange(), getCurrentType(), getIsChartHidden())
            dialog.dismiss()
        }

        dialog.show()
    }

    fun updateSummary(
        transactions: List<Bill>,
        incomeOverride: Double? = null,
        balanceOverride: Double? = null
    ) {
        var expense = 0.0
        var income = 0.0

        transactions.forEach {
            if (it.subType == Bill.SUBTYPE_REFUND) return@forEach
            // 不计入统计只影响资产金额，不进入首页汇总。
            if (!BillStatsContribution.countsInStats(it)) return@forEach
            val amountCny = it.amount * it.exchangeRate
            if (it.type == Bill.TYPE_EXPENSE) expense += amountCny
            else if (it.type == Bill.TYPE_INCOME) income += amountCny
        }

        tvMonthExpense.text = buildHeadlineAmount(expense)
        tvMonthIncome.text = AmountFormatHelper.formatMoney(incomeOverride ?: income)
        tvMonthBalance.text = AmountFormatHelper.formatMoney(balanceOverride ?: (income - expense))
    }

    private fun buildHeadlineAmount(amount: Double): SpannableString {
        val raw = AmountFormatHelper.formatMoney(amount)
        val firstDigitIdx = raw.indexOfFirst { it.isDigit() }
        val dotIdx = raw.lastIndexOf('.')
        return SpannableString(raw).apply {
            if (firstDigitIdx > 0) {
                setSpan(RelativeSizeSpan(0.58f), 0, firstDigitIdx, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (dotIdx > 0 && dotIdx < raw.length - 1) {
                setSpan(RelativeSizeSpan(0.68f), dotIdx, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            setSpan(StyleSpan(Typeface.BOLD), 0, raw.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    /** 去掉紧凑金额的尾随 ".0"，如 "6.0" -> "6"、"2.0K" -> "2K"。 */
    private fun trimTrailingZero(s: String): String =
        if (s.endsWith(".0")) s.dropLast(2) else s

    private fun getStartTimeFromRange(rangeOpt: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)

        when (rangeOpt) {
            0 -> cal.add(Calendar.DAY_OF_YEAR, -6)
            1 -> cal.add(Calendar.DAY_OF_YEAR, -14)
            2 -> {
                cal.firstDayOfWeek = Calendar.MONDAY
                cal.set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
            }
        }
        return cal.timeInMillis
    }

    private fun getEndTimeFromRange(rangeOpt: Int): Long {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 23)
        cal.set(Calendar.MINUTE, 59)
        cal.set(Calendar.SECOND, 59)
        cal.set(Calendar.MILLISECOND, 999)

        if (rangeOpt == 2) {
            cal.firstDayOfWeek = Calendar.MONDAY
            cal.set(Calendar.DAY_OF_WEEK, Calendar.SUNDAY)
        }
        return cal.timeInMillis
    }

    fun updateChart(transactions: List<Bill>) {
        val chartT0 = System.currentTimeMillis()
        val currentTimeRange = getCurrentTimeRange()
        val currentType = getCurrentType()
        val startDateMs = getStartTimeFromRange(currentTimeRange)
        val endDateMs = getEndTimeFromRange(currentTimeRange)

        val dates = mutableListOf<String>()
        val displayLabels = mutableListOf<String>()

        val currCal = Calendar.getInstance().apply { timeInMillis = startDateMs }
        val endCal = Calendar.getInstance().apply { timeInMillis = endDateMs }

        while (currCal.timeInMillis <= endCal.timeInMillis) {
            val dStr = dfChartKey.format(currCal.time)
            if (!dates.contains(dStr)) {
                dates.add(dStr)
                val label = when (currentTimeRange) {
                    1 -> dfDay.format(currCal.time)
                    0, 2 -> dfWeekday.format(currCal.time)
                    else -> dfDay.format(currCal.time)
                }
                // 15 日密集模式隔日展示精简日期，避免 X 轴文字互相压盖。
                displayLabels.add(if (currentTimeRange == 1 && displayLabels.size % 2 == 1) "" else label)
            }
            currCal.add(Calendar.DAY_OF_YEAR, 1)
        }

        val expenseMap = mutableMapOf<String, Float>()
        val incomeMap = mutableMapOf<String, Float>()

        var totalExpense = 0f
        var totalIncome = 0f

        for (t in transactions) {
            if (t.subType == Bill.SUBTYPE_REFUND) continue
            // 不计入统计只影响资产金额，不进入趋势卡。
            if (!BillStatsContribution.countsInStats(t)) continue
            val dStr = dfChartKey.format(Date(t.time))
            val amount = (t.amount * t.exchangeRate).toFloat()
            if (t.type == Bill.TYPE_EXPENSE) {
                expenseMap[dStr] = (expenseMap[dStr] ?: 0f) + amount
                totalExpense += amount
            } else if (t.type == Bill.TYPE_INCOME) {
                incomeMap[dStr] = (incomeMap[dStr] ?: 0f) + amount
                totalIncome += amount
            }
        }

        tvChartTotal.text = when (currentType) {
            2 -> "收入 ¥${AmountFormatHelper.formatAmount(totalIncome.toDouble())} · 支出 ¥${AmountFormatHelper.formatAmount(totalExpense.toDouble())}"
            1 -> "总计 ¥${AmountFormatHelper.formatAmount(totalIncome.toDouble())}"
            else -> "总计 ¥${AmountFormatHelper.formatAmount(totalExpense.toDouble())}"
        }
        val monthStart = Calendar.getInstance().apply {
            set(Calendar.YEAR, getSelectedYear())
            set(Calendar.MONTH, getSelectedMonth() - 1)
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val crossesMonth = startDateMs < monthStart && (totalExpense > 0f || totalIncome > 0f)
        tvChartCaption.visibility = if (crossesMonth) View.VISIBLE else View.GONE

        val expenseEntries = mutableListOf<BarEntry>()
        val incomeEntries = mutableListOf<BarEntry>()
        dates.forEachIndexed { index, dStr ->
            expenseEntries.add(BarEntry(index.toFloat(), expenseMap[dStr] ?: 0f))
            incomeEntries.add(BarEntry(index.toFloat(), incomeMap[dStr] ?: 0f))
        }

        barChart.xAxis.valueFormatter = object : ValueFormatter() {
            override fun getFormattedValue(value: Float): String {
                val idx = value.toInt()
                return if (idx in displayLabels.indices) displayLabels[idx] else ""
            }
        }
        barChart.xAxis.setLabelCount(displayLabels.size, false)
        barChart.xAxis.textColor = fragment.requireContext().getColor(R.color.text_tertiary)
        barChart.xAxis.textSize = 11f
        barChart.setExtraOffsets(0f, 14f, 0f, 4f)

        // 只按当前可见类型和展示日期算 Y 轴上限：支出模式不再被同窗收入拉高，
        // 小金额柱子才能占满卡片高度。
        val visibleMax = when (currentType) {
            0 -> dates.maxOfOrNull { expenseMap[it] ?: 0f } ?: 0f
            1 -> dates.maxOfOrNull { incomeMap[it] ?: 0f } ?: 0f
            else -> dates.maxOfOrNull { maxOf(expenseMap[it] ?: 0f, incomeMap[it] ?: 0f) } ?: 0f
        }
        barChart.axisLeft.axisMaximum = if (visibleMax > 0f) visibleMax * 1.24f else 1f

        val dataSets = mutableListOf<BarDataSet>()
        val formatterK = object : ValueFormatter() {
            override fun getFormattedValue(value: Float): String {
                if (value == 0f) return ""
                if (value >= 1000) {
                    // P2-4: 不能用 replace("0K","K")，会把 100K 削成 10K
                    val k = value / 1000f
                    return if (k == kotlin.math.floor(k)) {
                        "${k.toLong()}K"
                    } else {
                        trimTrailingZero(String.format(Locale.US, "%.2fK", k))
                    }
                }
                val s = String.format(Locale.US, "%.2f", value)
                return trimTrailingZero(s)
            }
        }
        // 密集柱（最近15日）专用金额格式：标签最多 4 个字符（如 "85"、"1.2K"、"99K"），
        // 让 15 根柱子的柱顶金额互不压盖且清晰可读。
        val formatterCompact = object : ValueFormatter() {
            override fun getFormattedValue(value: Float): String {
                if (value <= 0f) return ""
                return when {
                    value < 10f -> trimTrailingZero(String.format(Locale.getDefault(), "%.1f", value))
                    value < 995f -> String.format(Locale.getDefault(), "%.0f", value)
                    value < 9_950f -> trimTrailingZero(String.format(Locale.getDefault(), "%.1fK", value / 1000f))
                    value < 995_000f -> String.format(Locale.getDefault(), "%.0fK", value / 1000f)
                    else -> trimTrailingZero(String.format(Locale.getDefault(), "%.1fM", value / 1_000_000f))
                }
            }
        }
        val isDenseRange = currentTimeRange == 1
        // 15日柱子密集（每柱槽位约20dp）：金额用紧凑格式+更小字号，由渲染器做防重叠绘制；
        // 7日/本周维持原有 K 格式与 11f 字号不变。
        val chartValueFormatter = if (isDenseRange || currentType == 2) formatterCompact else formatterK
        val chartValueTextSize = if (isDenseRange) 9f else 11f
        // 收&支分组模式同样绘制柱顶数值，由渲染器统一做防重叠。
        val shouldDrawValues = true

        if (currentType == 0 || currentType == 2) {
            dataSets.add(
                BarDataSet(expenseEntries, "支出").apply {
                    color = BillColors.expense
                    setDrawValues(shouldDrawValues)
                    valueTextSize = chartValueTextSize
                    valueTextColor = BillColors.expense
                    valueFormatter = chartValueFormatter
                }
            )
        }
        if (currentType == 1 || currentType == 2) {
            dataSets.add(
                BarDataSet(incomeEntries, "收入").apply {
                    color = BillColors.income
                    setDrawValues(shouldDrawValues)
                    valueTextSize = chartValueTextSize
                    valueTextColor = BillColors.income
                    valueFormatter = chartValueFormatter
                }
            )
        }

        val barData = BarData(dataSets.toList() as List<com.github.mikephil.charting.interfaces.datasets.IBarDataSet>)
        barChart.data = barData
        getRoundedBarChartRenderer()?.let {
            it.denseValueLabels = isDenseRange || currentType == 2
        }

        if (currentType == 2) {
            // (0.24 + 0.06) * 2 + 0.40 = 1.00f，每组稳居日期刻度正中，组内 6% 呼吸缝、组间 40% 留白
            barData.barWidth = 0.24f
            barChart.xAxis.setCenterAxisLabels(true)
            barChart.groupBars(0f, 0.40f, 0.06f)
            barChart.xAxis.axisMinimum = 0f
            barChart.xAxis.axisMaximum = dates.size.toFloat()
        } else {
            barData.barWidth = if (isDenseRange) 0.32f else 0.36f
            barChart.xAxis.setCenterAxisLabels(false)
            barChart.xAxis.axisMinimum = -0.5f
            barChart.xAxis.axisMaximum = dates.size - 0.5f
        }

        barChart.notifyDataSetChanged()
        barChart.invalidate()
        Log.d("HomePerf", "updateChart done  [${System.currentTimeMillis() - chartT0}ms on main thread]")
    }
}

