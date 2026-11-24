package com.taostudio.tapaccounting.ui.main.assets

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import com.github.mikephil.charting.animation.Easing
import com.github.mikephil.charting.components.MarkerView
import com.github.mikephil.charting.components.XAxis
import com.github.mikephil.charting.data.BarData
import com.github.mikephil.charting.data.BarDataSet
import com.github.mikephil.charting.data.BarEntry
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.PieData
import com.github.mikephil.charting.data.PieDataSet
import com.github.mikephil.charting.data.PieEntry
import com.github.mikephil.charting.formatter.ValueFormatter
import com.github.mikephil.charting.highlight.Highlight
import com.github.mikephil.charting.listener.ChartTouchListener
import com.github.mikephil.charting.listener.OnChartGestureListener
import com.github.mikephil.charting.listener.OnChartValueSelectedListener
import com.github.mikephil.charting.utils.MPPointD
import com.github.mikephil.charting.utils.MPPointF
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.BillStatsContribution
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.ui.dialog.ElegantDatePickerSheet
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.ui.main.stats.BillListBottomSheet
import com.taostudio.tapaccounting.ui.main.stats.SubCategoryBottomSheet
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

internal const val ASSET_STATS_TAG_BAR = "AssetStatsBar"

internal fun AssetStatsActivity.initCharts() {
    barChart.description.isEnabled = false
    barChart.axisRight.isEnabled = false
    barChart.legend.isEnabled = false
    barChart.setNoDataText(getString(R.string.no_chart_data))
    barChart.setNoDataTextColor(getColor(R.color.text_tertiary))
    barChart.setDrawGridBackground(false)
    barChart.setTouchEnabled(true)
    barChart.isDragEnabled = false
    barChart.setScaleEnabled(false)
    barChart.setPinchZoom(false)
    barChart.isDoubleTapToZoomEnabled = false
    // We resolve nearest column manually in onChartSingleTapped; disable default pixel-hit highlight
    // to avoid it clearing our highlight immediately when tap doesn't hit bar pixels.
    barChart.isHighlightPerTapEnabled = false
    barChart.setDrawMarkers(true)
    barChart.setMinOffset(0f)
    barChart.axisLeft.axisMinimum = 0f
    barChart.axisLeft.setDrawLabels(false)
    barChart.axisLeft.setDrawGridLines(false)
    barChart.axisLeft.setDrawAxisLine(false)

    barChart.xAxis.position = XAxis.XAxisPosition.BOTTOM
    barChart.xAxis.gridColor = Color.TRANSPARENT
    barChart.xAxis.textColor = getColor(R.color.text_tertiary)
    barChart.xAxis.textSize = 10f
    barChart.xAxis.setGranularityEnabled(true)
    barChart.xAxis.granularity = 1f
    barChart.xAxis.setDrawAxisLine(true)
    barChart.xAxis.axisLineColor = getColor(R.color.divider_soft)
    barChart.xAxis.axisLineWidth = 0.8f
    barChart.xAxis.setCenterAxisLabels(false)
    barChart.xAxis.setAvoidFirstLastClipping(false)
    barChart.xAxis.setDrawGridLines(false)
    barChart.setExtraOffsets(0f, 0f, 0f, 0f)
    // A-06: 复用首页同一套顶部圆角柱状渲染器，保证全站图表风格一致。
    barChart.renderer = com.taostudio.tapaccounting.ui.main.home.RoundedBarChartRenderer(
        barChart, barChart.animator, barChart.viewPortHandler
    )

    barMarker = AssetBarMarkerView(this) { index ->
        buildBarMarkerText(index)
    }
    barChart.marker = barMarker
    barMarker.chartView = barChart
    barChart.setOnChartValueSelectedListener(object : OnChartValueSelectedListener {
        override fun onValueSelected(e: Entry?, h: Highlight?) {
            Log.d(ASSET_STATS_TAG_BAR, "onValueSelected: entryX=${e?.x}, entryY=${e?.y}, highlightX=${h?.x}, ds=${h?.dataSetIndex}")
            barChart.invalidate()
        }
        override fun onNothingSelected() {
            Log.d(ASSET_STATS_TAG_BAR, "onNothingSelected")
        }
    })
    barChart.onChartGestureListener = object : OnChartGestureListener {
        override fun onChartSingleTapped(me: android.view.MotionEvent?) {
            if (me == null || currentBarValues.isEmpty()) return
            Log.d(ASSET_STATS_TAG_BAR, "onChartSingleTapped: touchX=${me.x}, touchY=${me.y}, valueCount=${currentBarValues.size}")
            highlightNearestBarByTouch(me.x, me.y)
        }
        override fun onChartGestureStart(me: android.view.MotionEvent?, lastPerformedGesture: ChartTouchListener.ChartGesture?) = Unit
        override fun onChartGestureEnd(me: android.view.MotionEvent?, lastPerformedGesture: ChartTouchListener.ChartGesture?) = Unit
        override fun onChartLongPressed(me: android.view.MotionEvent?) = Unit
        override fun onChartDoubleTapped(me: android.view.MotionEvent?) = Unit
        override fun onChartFling(me1: android.view.MotionEvent?, me2: android.view.MotionEvent?, velocityX: Float, velocityY: Float) = Unit
        override fun onChartScale(me: android.view.MotionEvent?, scaleX: Float, scaleY: Float) = Unit
        override fun onChartTranslate(me: android.view.MotionEvent?, dX: Float, dY: Float) = Unit
    }

    pieChart.description.isEnabled = false
    pieChart.legend.isEnabled = false
    pieChart.isDrawHoleEnabled = true
    pieChart.setHoleColor(getColor(R.color.surface_card))
    pieChart.setUsePercentValues(true)
    pieChart.setTransparentCircleColor(getColor(R.color.surface_card))
    pieChart.setTransparentCircleAlpha(0)
    pieChart.holeRadius = 58f
    pieChart.rotationAngle = 270f
    pieChart.isRotationEnabled = true
    pieChart.setEntryLabelColor(Color.TRANSPARENT)
    pieChart.setExtraOffsets(20f, 14f, 20f, 16f)
    pieChart.setNoDataText(getString(R.string.no_chart_data))
    pieChart.setNoDataTextColor(getColor(R.color.text_tertiary))
    pieChart.setOnChartValueSelectedListener(object : OnChartValueSelectedListener {
        override fun onValueSelected(e: Entry?, h: Highlight?) {
            val label = (e as? PieEntry)?.label ?: return
            if (categoryAdapter.findPositionByCategory(label) < 0) return
            categoryAdapter.pinCategory(label)
            (rvCategoryList.layoutManager as? androidx.recyclerview.widget.LinearLayoutManager)
                ?.scrollToPositionWithOffset(0, 0)
            rvCategoryList.post { rvCategoryList.smoothScrollToPosition(0) }
        }

        override fun onNothingSelected() {
            categoryAdapter.clearPinCategory()
        }
    })

    updateBarToggleState()
    updatePieToggleState()
}

internal fun AssetStatsActivity.renderSummary(bills: List<Bill>) {
    var totalExpense = 0.0
    var totalIncome = 0.0
    var totalTransfer = 0.0
    var totalRefund = 0.0

    bills.forEach { bill ->
        // 不计入统计只影响资产金额，不进入资产统计页的合计（行仍保留显示）。
        if (!BillStatsContribution.countsInStats(bill)) return@forEach
        when {
            bill.subType == Bill.SUBTYPE_REFUND -> {
                totalRefund += AssetStatsCalculator.amountInAssetCurrency(
                    bill,
                    assetId,
                    true,
                    currentAsset?.currency
                )
            }
            bill.type == Bill.TYPE_EXPENSE -> {
                totalExpense += AssetStatsCalculator.amountInAssetCurrency(
                    bill,
                    assetId,
                    false,
                    currentAsset?.currency
                )
            }
            bill.type == Bill.TYPE_INCOME -> {
                totalIncome += AssetStatsCalculator.amountInAssetCurrency(
                    bill,
                    assetId,
                    true,
                    currentAsset?.currency
                )
            }
            bill.type == Bill.TYPE_TRANSFER -> {
                totalTransfer += AssetStatsCalculator.amountForAssetRow(
                    bill,
                    assetId,
                    currentAsset?.currency
                )
            }
        }
    }

    val symbol = CurrencyManager.getSymbol(currentAsset?.currency ?: "CNY")
    tvTotalExpense.text = String.format(Locale.getDefault(), "%s%,.2f", symbol, totalExpense)
    tvTotalIncome.text = String.format(Locale.getDefault(), "%s%,.2f", symbol, totalIncome)
    tvTotalTransfer.text = String.format(Locale.getDefault(), "%s%,.2f", symbol, totalTransfer)
    tvTotalRefund.text = String.format(Locale.getDefault(), "%s%,.2f", symbol, totalRefund)
    tvTotalCount.text = bills.count { BillStatsContribution.countsInStats(it) }.toString()

    val balance = totalIncome - totalExpense
    tvBalance.text = BillDisplayFormatter.formatMoney(balance, currentAsset?.currency ?: "CNY")
    tvBalance.setTextColor(
        when {
            balance > 0 -> getColor(R.color.income_color)
            balance < 0 -> getColor(R.color.expense_color)
            else -> getColor(R.color.text_primary)
        }
    )
}

internal fun AssetStatsActivity.renderBarChart(bills: List<Bill>) {
    val labels: List<String>
    val values: List<Float>
    if (periodMode == PeriodMode.YEAR) {
        val monthly = DoubleArray(12) { 0.0 }
        val cal = Calendar.getInstance()
        bills.forEach { bill ->
            cal.timeInMillis = bill.time
            val month = cal.get(Calendar.MONTH)
            monthly[month] += AssetStatsCalculator.amountForBar(
                bill,
                barMode,
                assetId,
                currentAsset?.currency
            )
        }
        labels = (1..12).map { "${it}月" }
        values = monthly.map { it.toFloat() }
    } else {
        val cal = Calendar.getInstance().apply {
            set(Calendar.YEAR, selectedYear)
            set(Calendar.MONTH, selectedMonth - 1)
            set(Calendar.DAY_OF_MONTH, 1)
        }
        val dayCount = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
        val daily = DoubleArray(dayCount) { 0.0 }
        val billCal = Calendar.getInstance()
        bills.forEach { bill ->
            billCal.timeInMillis = bill.time
            val day = billCal.get(Calendar.DAY_OF_MONTH) - 1
            if (day in daily.indices) {
                daily[day] += AssetStatsCalculator.amountForBar(
                    bill,
                    barMode,
                    assetId,
                    currentAsset?.currency
                )
            }
        }
        labels = (1..dayCount).map { it.toString() }
        values = daily.map { it.toFloat() }
    }

    val entries = values.mapIndexed { index, amount -> BarEntry(index.toFloat(), amount) }
    val dataSet = BarDataSet(entries, "")
    dataSet.color = if (barMode == ChartMode.EXPENSE) {
        getColor(R.color.expense_color)
    } else {
        getColor(R.color.income_color)
    }
    dataSet.setDrawValues(periodMode == PeriodMode.YEAR)
    dataSet.valueTextSize = 7.5f
    dataSet.valueTextColor = if (barMode == ChartMode.EXPENSE) {
        getColor(R.color.expense_color)
    } else {
        getColor(R.color.income_color)
    }
    dataSet.valueFormatter = object : ValueFormatter() {
        override fun getBarLabel(barEntry: BarEntry?): String {
            if (periodMode != PeriodMode.YEAR || barEntry == null || barEntry.y <= 0f) return ""
            return AssetStatsCalculator.shortenAmount(barEntry.y.toDouble())
        }
    }
    dataSet.highLightColor = getColor(R.color.ai_accent)
    dataSet.highLightAlpha = 255

    val barData = BarData(dataSet).apply { barWidth = if (periodMode == PeriodMode.YEAR) 0.86f else 0.82f }
    barChart.data = barData
    currentBarLabels = labels
    currentBarValues = values
    selectedBarIndex = null
    barChart.highlightValue(null)

    barChart.xAxis.valueFormatter = object : ValueFormatter() {
        override fun getFormattedValue(value: Float): String {
            val nearest = value.roundToInt()
            if (kotlin.math.abs(value - nearest) > 0.001f) return ""
            val index = nearest
            if (index !in labels.indices) return ""
            return if (periodMode == PeriodMode.MONTH) {
                val day = labels[index].toIntOrNull() ?: return ""
                if (day % 2 == 0) labels[index] else ""
            } else {
                labels[index]
            }
        }
    }
    val axisPadding = if (periodMode == PeriodMode.YEAR) 0.4f else 0.5f
    barChart.xAxis.axisMinimum = -axisPadding
    barChart.xAxis.axisMaximum = labels.size - 1 + axisPadding
    if (periodMode == PeriodMode.MONTH) {
        barChart.xAxis.setLabelCount(labels.size, false)
    } else {
        barChart.xAxis.setLabelCount(12, false)
    }
    barChart.fitScreen()
    barChart.moveViewToX(-axisPadding)
    barChart.setExtraTopOffset(if (periodMode == PeriodMode.MONTH) 8f else 4f)
    barChart.setExtraBottomOffset(2f)
    barChart.invalidate()
}

internal fun AssetStatsActivity.highlightNearestBarByTouch(touchX: Float, touchY: Float) {
    val values = currentBarValues
    if (values.isEmpty()) return
    val dataSet = barChart.data?.getDataSetByIndex(0) ?: return
    val contentRect = barChart.viewPortHandler.contentRect
    Log.d(
        ASSET_STATS_TAG_BAR,
        "highlightNearestBarByTouch: touchX=$touchX, touchY=$touchY, content=[${contentRect.left},${contentRect.top},${contentRect.right},${contentRect.bottom}]"
    )
    if (touchX < contentRect.left || touchX > contentRect.right) {
        Log.d(ASSET_STATS_TAG_BAR, "touch ignored: x out of chart content")
        selectedBarIndex = null
        barChart.highlightValue(null)
        barChart.invalidate()
        return
    }
    val point = barChart.getTransformer(dataSet.axisDependency)
        .getValuesByTouchPoint(touchX, contentRect.centerY())
    val nearestIndex = point.x.roundToInt().coerceIn(0, values.lastIndex)
    Log.d(ASSET_STATS_TAG_BAR, "mapped index=$nearestIndex, mappedX=${point.x}, mappedY=${point.y}, value=${values[nearestIndex]}")
    MPPointD.recycleInstance(point)
    val targetValue = values[nearestIndex]
    if (targetValue <= 0f) {
        Log.d(ASSET_STATS_TAG_BAR, "skip marker: index=$nearestIndex has no expense/income")
        selectedBarIndex = null
        barChart.highlightValue(null)
        barChart.invalidate()
        return
    }
    if (selectedBarIndex == nearestIndex) {
        Log.d(ASSET_STATS_TAG_BAR, "toggle off marker: index=$nearestIndex")
        selectedBarIndex = null
        barChart.highlightValue(null)
        barChart.invalidate()
        return
    }
    selectedBarIndex = nearestIndex
    val highlight = Highlight(nearestIndex.toFloat(), targetValue, 0)
    Log.d(ASSET_STATS_TAG_BAR, "highlight -> x=${highlight.x}, y=${highlight.y}, ds=${highlight.dataSetIndex}")
    barChart.highlightValue(highlight, true)
    barChart.invalidate()
}

internal fun AssetStatsActivity.buildBarMarkerText(index: Int): String {
    if (index !in currentBarValues.indices || index !in currentBarLabels.indices) return ""
    val value = currentBarValues[index].toDouble()
    val symbol = CurrencyManager.getSymbol(currentAsset?.currency ?: "CNY")
    val label = currentBarLabels[index]
    val firstLine = if (periodMode == PeriodMode.YEAR) {
        label
    } else {
        val day = label.toIntOrNull() ?: return ""
        String.format(
            Locale.getDefault(),
            "%02d-%02d",
            selectedMonth,
            day
        )
    }
    val modeText = if (barMode == ChartMode.EXPENSE) getString(R.string.expense_label) else getString(R.string.income_label)
    return "$firstLine\n$modeText: $symbol${String.format(Locale.getDefault(), "%,.2f", value)}"
}

internal class AssetBarMarkerView(
    context: android.content.Context,
    private val textProvider: (Int) -> String
) : MarkerView(context, R.layout.view_asset_bar_marker) {
    private val tvText: TextView = findViewById(R.id.tv_marker_text)

    override fun refreshContent(e: Entry?, highlight: Highlight?) {
        val index = highlight?.x?.roundToInt() ?: e?.x?.roundToInt() ?: return
        tvText.text = textProvider(index)
        Log.d(ASSET_STATS_TAG_BAR, "marker refresh: index=$index, text=${tvText.text}")
        super.refreshContent(e, highlight)
    }

    override fun getOffset(): MPPointF {
        return MPPointF(-(width / 2f), -height.toFloat() - 10f)
    }

    override fun getOffsetForDrawingAtPoint(posX: Float, posY: Float): MPPointF {
        val base = getOffset()
        val chart = chartView ?: return base
        val offset = MPPointF(base.x, base.y)

        if (posX + offset.x < 0f) {
            offset.x = -posX
        } else if (posX + width + offset.x > chart.width) {
            offset.x = chart.width - posX - width.toFloat()
        }

        if (posY + offset.y < 0f) {
            offset.y = 0f
        }
        return offset
    }
}

internal fun AssetStatsActivity.renderPieChartAsync(filterKey: String, bills: List<Bill>) {
    pieRenderJob?.cancel()
    val token = ++pieRenderToken
    val modeSnapshot = pieMode
    val cacheKey = "${filterKey}_${modeSnapshot.name}"
    val loadingStartedAtMs = SystemClock.elapsedRealtime()
    showPieLoadingState()
    pieRenderJob = lifecycleScope.launch {
        // 至少给 UI 一个帧周期，确保“加载中 -> 动画”过渡可见。
        delay(18L)
        if (!isActive || modeSnapshot != pieMode || token != pieRenderToken) return@launch
        val model = categoryBreakdownCache[cacheKey] ?: withContext(Dispatchers.Default) {
            AssetStatsCalculator.buildCategoryBreakdown(
                bills,
                modeSnapshot,
                assetId,
                currentAsset?.currency,
                piePalette
            )
        }
        if (!isActive || modeSnapshot != pieMode || token != pieRenderToken) return@launch
        if (!categoryBreakdownCache.containsKey(cacheKey)) {
            categoryBreakdownCache[cacheKey] = model
        }
        val elapsed = SystemClock.elapsedRealtime() - loadingStartedAtMs
        if (elapsed < ASSET_STATS_PIE_LOADING_MIN_MS) {
            delay(ASSET_STATS_PIE_LOADING_MIN_MS - elapsed)
        }
        if (!isActive || modeSnapshot != pieMode || token != pieRenderToken) return@launch
        applyPieChartModel(model.pieModel)
        renderCategoryStats(model, modeSnapshot)
    }
}

internal fun AssetStatsActivity.applyPieChartModel(model: PieRenderModel?) {
    if (model == null) {
        showPieEmptyState()
        pieChartHasRendered = false
        return
    }
    val dataSet = PieDataSet(model.entries, "").apply {
        colors = model.sliceColors
        xValuePosition = if (model.useOutsideLabel) {
            PieDataSet.ValuePosition.OUTSIDE_SLICE
        } else {
            PieDataSet.ValuePosition.INSIDE_SLICE
        }
        yValuePosition = if (model.useOutsideLabel) {
            PieDataSet.ValuePosition.OUTSIDE_SLICE
        } else {
            PieDataSet.ValuePosition.INSIDE_SLICE
        }
        valueLinePart1OffsetPercentage = 100f
        valueLinePart1Length = if (model.entries.size >= 10) 0.22f else 0.30f
        valueLinePart2Length = if (model.entries.size >= 10) 0.55f else 0.78f
        selectionShift = 4f
        setValueLineVariableLength(model.useOutsideLabel)
        setUsingSliceColorAsValueLineColor(model.useOutsideLabel)
        valueTextSize = model.labelSize
        setValueTextColors(model.sliceColors)
        valueFormatter = object : ValueFormatter() {
            override fun getFormattedValue(value: Float): String = ""
            override fun getPieLabel(value: Float, pieEntry: PieEntry): String {
                return model.labelByCategory[pieEntry.label] ?: pieEntry.label
            }
        }
    }

    val pieData = PieData(dataSet).apply { setDrawValues(false) }
    pieChart.data = pieData
    pieChart.data?.notifyDataChanged()
    pieChart.notifyDataSetChanged()
    pieChart.highlightValues(null)
    pieChart.centerText = ""
    pieChart.setDrawEntryLabels(false)
    pieChart.rotationAngle = model.rotation
    pieChart.clearAnimation()
    pieChart.animate().cancel()
    pieChart.isRotationEnabled = true
    pieChartHasRendered = true
    pieChart.alpha = 0f
    pieChart.animate()
        .alpha(1f)
        .setDuration(280L)
        .start()
    pieChart.post {
        pieChart.animateY(ASSET_STATS_PIE_ANIM_DURATION_MS, Easing.EaseInOutCubic)
        pieChart.postDelayed({
            pieChart.data?.setDrawValues(true)
            pieChart.data?.notifyDataChanged()
            pieChart.notifyDataSetChanged()
            pieChart.invalidate()
        }, ASSET_STATS_PIE_ANIM_DURATION_MS.toLong() + 16L)
    }
}

internal fun AssetStatsActivity.renderCategoryStats(model: CategoryBreakdownModel, mode: ChartMode) {
    categoryAdapter.clearPinCategory()
    categoryAdapter.setColorMap(model.colorByCategory)
    categoryAdapter.submitList(
        model.categoryStats,
        mode == ChartMode.EXPENSE,
        currentAsset?.currency?.let { CurrencyManager.getSymbol(it) } ?: "¥"
    )
}

internal fun AssetStatsActivity.showPieLoadingState() {
    pieChart.clearAnimation()
    pieChart.animate().cancel()
    pieChart.setNoDataText(getString(R.string.data_loading))
    pieChart.clear()
    pieChart.invalidate()
}

internal fun AssetStatsActivity.showPieEmptyState() {
    pieChart.clearAnimation()
    pieChart.animate().cancel()
    pieChart.setNoDataText(getString(R.string.no_chart_data))
    pieChart.clear()
    pieChart.invalidate()
}

internal fun AssetStatsActivity.updateBarToggleState() {
    if (barMode == ChartMode.EXPENSE) {
        btnBarExpense.background = getDrawable(R.drawable.bg_stats_toggle_selected)
        btnBarIncome.background = ColorDrawable(Color.TRANSPARENT)
        btnBarExpense.setTextColor(getColor(R.color.text_primary))
        btnBarIncome.setTextColor(getColor(R.color.text_secondary))
    } else {
        btnBarIncome.background = getDrawable(R.drawable.bg_stats_toggle_selected)
        btnBarExpense.background = ColorDrawable(Color.TRANSPARENT)
        btnBarIncome.setTextColor(getColor(R.color.text_primary))
        btnBarExpense.setTextColor(getColor(R.color.text_secondary))
    }
}

internal fun AssetStatsActivity.updatePieToggleState() {
    if (pieMode == ChartMode.EXPENSE) {
        btnPieExpense.background = getDrawable(R.drawable.bg_stats_toggle_selected)
        btnPieIncome.background = ColorDrawable(Color.TRANSPARENT)
        btnPieExpense.setTextColor(getColor(R.color.text_primary))
        btnPieIncome.setTextColor(getColor(R.color.text_secondary))
    } else {
        btnPieIncome.background = getDrawable(R.drawable.bg_stats_toggle_selected)
        btnPieExpense.background = ColorDrawable(Color.TRANSPARENT)
        btnPieIncome.setTextColor(getColor(R.color.text_primary))
        btnPieExpense.setTextColor(getColor(R.color.text_secondary))
    }
}

internal fun AssetStatsActivity.initDateChips(resetSelection: Boolean) {
    val now = Calendar.getInstance()
    val nowYear = now.get(Calendar.YEAR)
    val nowMonth = now.get(Calendar.MONTH) + 1
    val cal = Calendar.getInstance()
    var minBillYear = Int.MAX_VALUE
    allAssetBills.forEach { bill ->
        cal.timeInMillis = bill.time
        val y = cal.get(Calendar.YEAR)
        if (y < minBillYear) minBillYear = y
    }
    if (minBillYear == Int.MAX_VALUE) minBillYear = nowYear - 1
    val minYear = minOf(minBillYear, nowYear)
    val maxYear = nowYear
    val chips = mutableListOf<DateChipItem>()
    for (year in maxYear downTo minYear) {
        chips.add(DateChipItem(type = DateChipType.YEAR, year = year))
        val monthUpperBound = if (year == nowYear) nowMonth else 12
        for (month in monthUpperBound downTo 1) {
            chips.add(DateChipItem(type = DateChipType.MONTH, year = year, month = month))
        }
    }
    dateChips = chips
    if (resetSelection || selectedYear == 0) {
        selectedYear = nowYear
        selectedMonth = nowMonth
        periodMode = PeriodMode.YEAR
    } else {
        val yearExists = chips.any { it.type == DateChipType.YEAR && it.year == selectedYear }
        if (!yearExists) {
            selectedYear = nowYear
            selectedMonth = nowMonth
            periodMode = PeriodMode.YEAR
        }
    }
}

internal fun AssetStatsActivity.switchAsset() {
    val activity = this
    OverlayDialogs.showGridAssetPicker(
        this,
        currentAsset?.name.orEmpty(),
        getString(R.string.select_asset),
        allowClear = false
    ) { selectedName ->
        lifecycleScope.launch {
            val selected = withContext(Dispatchers.IO) {
                db.assetDao().getAssetByName(selectedName)
            }
            if (selected == null) {
                Toast.makeText(activity, getString(R.string.asset_not_found), Toast.LENGTH_SHORT).show()
                return@launch
            }
            assetId = selected.id
            loadAssetAndBills()
        }
    }
}

internal fun AssetStatsActivity.showCustomFilterSheet() {
    val dialog = BottomSheetDialog(this)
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
    val tvCurrency = view.findViewById<View>(R.id.tv_filter_currency_selector)

    val btnClose = view.findViewById<View>(R.id.btn_close_filter_sheet)
    val btnConfirm = view.findViewById<View>(R.id.btn_confirm_filter_sheet)
    val btnReset = view.findViewById<View>(R.id.btn_reset_filter_sheet)

    currencySection.visibility = View.GONE
    tvCurrency.visibility = View.GONE

    var customStart = forcedStartTime
    var customEnd = forcedEndTime
    var selectedQuickLabel = forcedLabel?.takeIf { AssetStatsCalculator.isQuickLabel(it) }
    var suppressQuickSync = false

    fun clearQuickChips() {
        suppressQuickSync = true
        listOf(
            chipToday,
            chipYesterday,
            chipDayBeforeYesterday,
            chipThisWeek,
            chipLastWeek,
            chipThisMonth,
            chipLastMonth,
            chipThisYear,
            chipLastYear,
            chipAll
        ).forEach { it.isChecked = false }
        suppressQuickSync = false
        selectedQuickLabel = null
    }

    fun updateDateField(view: TextView, value: Long?, placeholder: String) {
        if (value == null) {
            view.text = placeholder
            view.setTextColor(view.context.getColor(R.color.text_tertiary))
            view.setTypeface(null, Typeface.BOLD)
        } else {
            view.text = dfDateLabel.format(Date(value))
            view.setTextColor(view.context.getColor(R.color.text_primary))
            view.setTypeface(null, Typeface.BOLD)
        }
    }

    fun resetDateLabels() {
        updateDateField(tvStart, customStart, "开始")
        updateDateField(tvEnd, customEnd, "结束")
    }

    fun setDayStart(cal: Calendar) {
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
    }

    fun setDayEnd(cal: Calendar) {
        cal.set(Calendar.HOUR_OF_DAY, 23)
        cal.set(Calendar.MINUTE, 59)
        cal.set(Calendar.SECOND, 59)
        cal.set(Calendar.MILLISECOND, 999)
    }

    fun updateCustomRangeByQuick(label: String) {
        selectedQuickLabel = label
        when (label) {
            "今天" -> {
                val cal = Calendar.getInstance()
                setDayStart(cal)
                customStart = cal.timeInMillis
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "昨天" -> {
                val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
                setDayStart(cal)
                customStart = cal.timeInMillis
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "前天" -> {
                val cal = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -2) }
                setDayStart(cal)
                customStart = cal.timeInMillis
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "本周" -> {
                val cal = Calendar.getInstance().apply {
                    firstDayOfWeek = Calendar.MONDAY
                    set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
                }
                setDayStart(cal)
                customStart = cal.timeInMillis
                cal.add(Calendar.DAY_OF_YEAR, 6)
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "上周" -> {
                val cal = Calendar.getInstance().apply {
                    firstDayOfWeek = Calendar.MONDAY
                    set(Calendar.DAY_OF_WEEK, Calendar.MONDAY)
                    add(Calendar.WEEK_OF_YEAR, -1)
                }
                setDayStart(cal)
                customStart = cal.timeInMillis
                cal.add(Calendar.DAY_OF_YEAR, 6)
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "本月" -> {
                val cal = Calendar.getInstance().apply { set(Calendar.DAY_OF_MONTH, 1) }
                setDayStart(cal)
                customStart = cal.timeInMillis
                cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "上月" -> {
                val cal = Calendar.getInstance().apply {
                    add(Calendar.MONTH, -1)
                    set(Calendar.DAY_OF_MONTH, 1)
                }
                setDayStart(cal)
                customStart = cal.timeInMillis
                cal.set(Calendar.DAY_OF_MONTH, cal.getActualMaximum(Calendar.DAY_OF_MONTH))
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "今年" -> {
                val cal = Calendar.getInstance().apply {
                    set(Calendar.MONTH, Calendar.JANUARY)
                    set(Calendar.DAY_OF_MONTH, 1)
                }
                setDayStart(cal)
                customStart = cal.timeInMillis
                cal.set(Calendar.MONTH, Calendar.DECEMBER)
                cal.set(Calendar.DAY_OF_MONTH, 31)
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "去年" -> {
                val cal = Calendar.getInstance().apply {
                    add(Calendar.YEAR, -1)
                    set(Calendar.MONTH, Calendar.JANUARY)
                    set(Calendar.DAY_OF_MONTH, 1)
                }
                setDayStart(cal)
                customStart = cal.timeInMillis
                cal.set(Calendar.MONTH, Calendar.DECEMBER)
                cal.set(Calendar.DAY_OF_MONTH, 31)
                setDayEnd(cal)
                customEnd = cal.timeInMillis
            }
            "全部" -> {
                customStart = null
                customEnd = null
            }
        }
        resetDateLabels()
    }

    fun selectQuickChip(target: MaterialButton, label: String) {
        suppressQuickSync = true
        listOf(
            chipToday,
            chipYesterday,
            chipDayBeforeYesterday,
            chipThisWeek,
            chipLastWeek,
            chipThisMonth,
            chipLastMonth,
            chipThisYear,
            chipLastYear,
            chipAll
        ).forEach { it.isChecked = it == target }
        suppressQuickSync = false
        updateCustomRangeByQuick(label)
    }

    resetDateLabels()
    when (selectedQuickLabel) {
        "今天" -> chipToday.isChecked = true
        "昨天" -> chipYesterday.isChecked = true
        "前天" -> chipDayBeforeYesterday.isChecked = true
        "本周" -> chipThisWeek.isChecked = true
        "上周" -> chipLastWeek.isChecked = true
        "本月" -> chipThisMonth.isChecked = true
        "上月" -> chipLastMonth.isChecked = true
        "今年" -> chipThisYear.isChecked = true
        "去年" -> chipLastYear.isChecked = true
        "全部" -> chipAll.isChecked = true
    }

    listOf(
        chipToday to "今天",
        chipYesterday to "昨天",
        chipDayBeforeYesterday to "前天",
        chipThisWeek to "本周",
        chipLastWeek to "上周",
        chipThisMonth to "本月",
        chipLastMonth to "上月",
        chipThisYear to "今年",
        chipLastYear to "去年",
        chipAll to "全部"
    ).forEach { (chip, label) ->
        chip.setOnClickListener {
            if (suppressQuickSync) return@setOnClickListener
            selectQuickChip(chip, label)
        }
    }

    cardStart.setOnClickListener {
        showDatePicker { ts ->
            customStart = ts
            resetDateLabels()
            clearQuickChips()
        }
    }

    cardEnd.setOnClickListener {
        showDatePicker { ts ->
            customEnd = ts
            resetDateLabels()
            clearQuickChips()
        }
    }

    btnClose.setOnClickListener { dialog.dismiss() }

    btnReset.setOnClickListener {
        clearQuickChips()
        customStart = null
        customEnd = null
        resetDateLabels()
    }

    btnConfirm.setOnClickListener {
        when {
            selectedQuickLabel == "全部" -> {
                forcedLabel = "全部"
                forcedStartTime = null
                forcedEndTime = null
            }
            selectedQuickLabel != null && customStart != null && customEnd != null -> {
                forcedLabel = selectedQuickLabel
                forcedStartTime = customStart
                forcedEndTime = customEnd
            }
            customStart != null && customEnd != null -> {
                forcedLabel = getString(R.string.filter_custom)
                forcedStartTime = customStart
                forcedEndTime = customEnd
            }
            customStart != null || customEnd != null -> {
                Toast.makeText(this, getString(R.string.select_date_range), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            else -> {
                forcedLabel = null
                forcedStartTime = null
                forcedEndTime = null
            }
        }
        filteredBillsCache.clear()
        billRowsCache.clear()
        categoryBreakdownCache.clear()
        renderAll()
        dialog.dismiss()
    }

    dialog.setContentView(view)
    dialog.setOnShowListener {
        val bottomSheetId = resources.getIdentifier(
            "design_bottom_sheet",
            "id",
            "com.google.android.material"
        )
        if (bottomSheetId == 0) return@setOnShowListener
        val bottomSheet = dialog.findViewById<View>(bottomSheetId) ?: return@setOnShowListener
        bottomSheet.layoutParams = bottomSheet.layoutParams.apply {
            height = ViewGroup.LayoutParams.MATCH_PARENT
        }
        BottomSheetBehavior.from(bottomSheet).apply {
            skipCollapsed = true
            isFitToContents = true
            this.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }
    dialog.show()
}

internal fun AssetStatsActivity.showDatePicker(onDateSelected: (Long) -> Unit) {
    ElegantDatePickerSheet.show(
        context = this,
        onDateSelected = onDateSelected
    )
}

internal fun AssetStatsActivity.buildFilterLabel(): String {
    val parts = mutableListOf<String>()
    val label = forcedLabel
    if (!label.isNullOrBlank()) {
        val timePart = when {
            label == "全部" -> getString(R.string.filter_all_time)
            label == getString(R.string.filter_custom) && forcedStartTime != null && forcedEndTime != null ->
                AssetStatsCalculator.formatDateRangeLabel(forcedStartTime!!, forcedEndTime!!)
            else -> label
        }
        parts += timePart
    } else if (forcedStartTime != null && forcedEndTime != null) {
        parts += AssetStatsCalculator.formatDateRangeLabel(forcedStartTime!!, forcedEndTime!!)
    }
    val typePart = when (forcedBillType) {
        FilterBillType.EXPENSE -> getString(R.string.expense_label)
        FilterBillType.INCOME -> getString(R.string.income_label)
        FilterBillType.TRANSFER -> getString(R.string.transfer_label)
        FilterBillType.REPAYMENT -> getString(R.string.repayment_label)
        FilterBillType.REFUND -> getString(R.string.refund_label)
        FilterBillType.ANY -> ""
    }
    if (typePart.isNotBlank()) parts += typePart
    return parts.joinToString("｜")
}

internal fun AssetStatsActivity.scrollDateStripToSelection() {
    val targetIndex = dateChips.indexOfFirst {
        when (periodMode) {
            PeriodMode.YEAR -> it.type == DateChipType.YEAR && it.year == selectedYear
            PeriodMode.MONTH -> it.type == DateChipType.MONTH && it.year == selectedYear && it.month == selectedMonth
        }
    }
    if (targetIndex >= 0) {
        rvDateStrip.post { rvDateStrip.smoothScrollToPosition(targetIndex) }
    }
}

internal fun AssetStatsActivity.hasSubCategories(categoryName: String, mode: ChartMode): Boolean {
    return getBillsForCategory(categoryName, mode).any { bill ->
        val normalized = BillDisplayFormatter.stripRefundPrefix(bill.categoryName).trim()
        val parts = normalized.split(Regex("\\s*>\\s*|/::/| - |::|·"))
        parts.size > 1 && parts.getOrNull(1)?.trim().orEmpty().isNotBlank()
    }
}

internal fun AssetStatsActivity.getBillsForCategory(categoryName: String, mode: ChartMode): List<Bill> {
    return filteredBills().filter { bill ->
        AssetStatsCalculator.amountForPieByMode(
            bill,
            mode,
            assetId,
            currentAsset?.currency
        ) > 0.0 &&
            AssetStatsCalculator.topLevelCategory(bill.categoryName) == categoryName
    }
}

internal fun AssetStatsActivity.getSubCategoryStats(
    categoryName: String,
    mode: ChartMode
): Map<String, Double> {
    val map = mutableMapOf<String, Double>()
    getBillsForCategory(categoryName, mode).forEach { bill ->
        val amount = AssetStatsCalculator.amountForPieByMode(
            bill,
            mode,
            assetId,
            currentAsset?.currency
        )
        if (amount <= 0.0) return@forEach
        val subCategory = AssetStatsCalculator.secondLevelCategory(bill.categoryName)
        map[subCategory] = (map[subCategory] ?: 0.0) + amount
    }
    return map.toList()
        .sortedByDescending { it.second }
        .toMap()
}

internal fun AssetStatsActivity.getBillsForSubCategory(
    categoryName: String,
    subCategory: String,
    mode: ChartMode
): List<Bill> {
    return getBillsForCategory(categoryName, mode).filter { bill ->
        AssetStatsCalculator.secondLevelCategory(bill.categoryName) == subCategory
    }
}

internal fun AssetStatsActivity.showCategoryDetails(categoryName: String) {
    if (supportFragmentManager.isStateSaved) return
    val mode = pieMode
    val categoryBills = getBillsForCategory(categoryName, mode)
    if (categoryBills.isEmpty()) {
        Toast.makeText(this, getString(R.string.no_category_bills), Toast.LENGTH_SHORT).show()
        return
    }

    if (!hasSubCategories(categoryName, mode)) {
        BillListBottomSheet(categoryName, categoryBills)
            .show(supportFragmentManager, "asset_category_bills")
        return
    }

    val subStats = getSubCategoryStats(categoryName, mode)
    if (subStats.isEmpty()) {
        BillListBottomSheet(categoryName, categoryBills)
            .show(supportFragmentManager, "asset_category_bills")
        return
    }

    SubCategoryBottomSheet(
        title = categoryName,
        isExpense = mode == ChartMode.EXPENSE,
        subStats = subStats,
        totalAmount = subStats.values.sum(),
        colors = piePalette,
        currencySymbol = currentAsset?.currency?.let { CurrencyManager.getSymbol(it) } ?: "¥"
    ) { subCategory ->
        if (!supportFragmentManager.isStateSaved) {
            val bills = getBillsForSubCategory(categoryName, subCategory, mode)
            if (bills.isEmpty()) {
                Toast.makeText(this, getString(R.string.no_category_bills), Toast.LENGTH_SHORT).show()
            } else {
                BillListBottomSheet(subCategory, bills)
                    .show(supportFragmentManager, "asset_sub_category_bills")
            }
        }
    }.show(supportFragmentManager, "asset_sub_categories")
}
