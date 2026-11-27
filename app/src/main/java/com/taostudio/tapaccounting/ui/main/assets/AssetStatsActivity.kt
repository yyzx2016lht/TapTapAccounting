package com.taostudio.tapaccounting.ui.main.assets

import android.graphics.Color
import android.os.Bundle
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.mikephil.charting.charts.BarChart
import com.github.mikephil.charting.charts.PieChart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.ui.main.stats.CategoryStatsAdapter
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

class AssetStatsActivity : AppCompatActivity() {
    companion object {
        const val EXTRA_ASSET_ID = "ASSET_ID"

        private val assetStatsCacheByAssetId = mutableMapOf<Long, AssetStatsCache>()
    }

    internal lateinit var tvToolbarTitle: TextView
    internal lateinit var tvPeriodLabel: TextView
    internal lateinit var rvDateStrip: RecyclerView
    internal lateinit var rvBillList: RecyclerView
    internal lateinit var rvCategoryList: RecyclerView
    internal lateinit var barChart: BarChart
    internal lateinit var pieChart: PieChart

    internal lateinit var tvTotalExpense: TextView
    internal lateinit var tvTotalIncome: TextView
    internal lateinit var tvBalance: TextView
    internal lateinit var tvTotalTransfer: TextView
    internal lateinit var tvTotalRefund: TextView
    internal lateinit var tvTotalCount: TextView

    internal lateinit var btnBarExpense: TextView
    internal lateinit var btnBarIncome: TextView
    internal lateinit var btnPieExpense: TextView
    internal lateinit var btnPieIncome: TextView
    internal lateinit var layoutMultiSelectActions: View
    internal lateinit var tvMsSummary: TextView
    internal lateinit var btnMsCancel: TextView
    internal lateinit var btnMsSelectAll: TextView
    internal lateinit var btnMsMove: TextView
    internal lateinit var btnMsDelete: TextView
    internal lateinit var btnMsExcludeStats: TextView
    internal lateinit var nsvContent: NestedScrollView
    private lateinit var appBarStats: View

    internal lateinit var dateStripAdapter: DateStripAdapter
    internal lateinit var billAdapter: AssetStatsBillAdapter
    internal lateinit var categoryAdapter: CategoryStatsAdapter

    internal var assetId: Long = -1L
    internal var currentAsset: Asset? = null
    internal var allAssetBills: List<Bill> = emptyList()
    internal var dateChips: List<DateChipItem> = emptyList()

    internal var periodMode: PeriodMode = PeriodMode.YEAR
    internal var barMode: ChartMode = ChartMode.EXPENSE
    internal var pieMode: ChartMode = ChartMode.EXPENSE
    internal var selectedYear: Int = Calendar.getInstance().get(Calendar.YEAR)
    internal var selectedMonth: Int = Calendar.getInstance().get(Calendar.MONTH) + 1
    internal var forcedStartTime: Long? = null
    internal var forcedEndTime: Long? = null
    internal var forcedLabel: String? = null
    internal var forcedBillType: FilterBillType = FilterBillType.ANY
    internal var currentBarLabels: List<String> = emptyList()
    internal var currentBarValues: List<Float> = emptyList()
    internal var selectedBarIndex: Int? = null
    private var loadSequence: Int = 0
    internal var fullBillsLoadJob: Job? = null
    internal var billListProgressJob: Job? = null
    internal var pieRenderJob: Job? = null
    internal var billRenderToken: Long = 0L
    internal var pieRenderToken: Long = 0L
    private var hasResumedOnce = false
    internal var pieChartHasRendered = false
    internal var pagedBillRows: List<Any> = emptyList()
    internal var pagedBillChunkEnds: List<Int> = emptyList()
    internal var pagedNextChunkIndex: Int = 0
    internal var pagedFilterKey: String = ""
    internal var pagedAppendInFlight: Boolean = false
    internal val filteredBillsCache = mutableMapOf<String, List<Bill>>()
    internal val billRowsCache = mutableMapOf<String, List<Any>>()
    internal val categoryBreakdownCache = mutableMapOf<String, CategoryBreakdownModel>()
    internal lateinit var barMarker: AssetBarMarkerView
    private lateinit var topDoubleTapDetector: GestureDetector

    internal val dfMonthKey = SimpleDateFormat("yyyy-MM", Locale.getDefault())
    internal val dfMonthTitle = SimpleDateFormat("MM月", Locale.getDefault())
    internal val dfDayTitle = SimpleDateFormat("MM.dd", Locale.getDefault())
    internal val dfWeekday = SimpleDateFormat("E", Locale.CHINESE)
    internal val dfBillDate = SimpleDateFormat("MM-dd", Locale.getDefault())
    internal val dfDateLabel = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    internal val db by lazy { AppDatabase.getDatabase(this) }
    private val billDetailSheetController by lazy(LazyThreadSafetyMode.NONE) {
        AssetBillDetailSheetController(
            activity = this,
            db = db,
            scope = lifecycleScope,
            getCurrentAssetCurrency = { currentAsset?.currency },
            getDefaultAssetId = { assetId },
            amountForAssetRow = { bill, ownerAssetId ->
                AssetStatsCalculator.amountForAssetRow(bill, ownerAssetId, currentAsset?.currency)
            },
            detailOwnerAssetId = { bill -> AssetStatsCalculator.detailOwnerAssetId(bill, assetId) },
            refundedAmountInBillCurrency = { bill ->
                AssetStatsCalculator.refundedAmountInBillCurrency(bill)
            },
            baseOriginalAmount = { bill -> AssetStatsCalculator.baseOriginalAmount(bill) },
            buildAssetDetailFormula = { bill, ownerAssetId ->
                AssetStatsCalculator.buildAssetDetailFormula(bill, ownerAssetId) { refundBill, refunded ->
                    getString(
                        R.string.refund_deduct_formula_simple,
                        BillDisplayFormatter.formatMoney(refunded, refundBill.currency),
                        BillDisplayFormatter.formatMoney(refundBill.amount, refundBill.currency)
                    )
                }
            },
            onDataChanged = { refreshAssetAndBillsPreservingSelection() },
            getRecyclerView = { rvBillList }
        )
    }
    internal val piePalette = listOf(
        "#0D9488", "#DC4C3E", "#D97706", "#15803D", "#7C3AED", "#A16207",
        "#C2410C", "#52525B", "#2DD4BF", "#F87171", "#FBBF24", "#A1A1AA"
    ).map { Color.parseColor(it) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_asset_stats)

        assetId = intent.getLongExtra(EXTRA_ASSET_ID, -1L)
        if (assetId <= 0L) {
            finish()
            return
        }
        initViews()
        initListeners()
        initCharts()
        setupBackPressForMultiSelect()
        loadAssetAndBills()
    }

    override fun onResume() {
        super.onResume()
        if (hasResumedOnce) {
            // 独立账单详情页返回后，刷新账单列表和统计缓存，保留当前年月筛选。
            refreshAssetAndBillsPreservingSelection()
        } else {
            hasResumedOnce = true
        }
    }

    override fun onDestroy() {
        fullBillsLoadJob?.cancel()
        billListProgressJob?.cancel()
        pieRenderJob?.cancel()
        super.onDestroy()
    }

    private fun initViews() {
        tvToolbarTitle = findViewById(R.id.tv_toolbar_title)
        tvPeriodLabel = findViewById(R.id.tv_period_label)
        rvDateStrip = findViewById(R.id.rv_date_strip)
        rvBillList = findViewById(R.id.rv_bill_list)
        rvCategoryList = findViewById(R.id.rv_category_list)
        barChart = findViewById(R.id.bar_chart)
        pieChart = findViewById(R.id.pie_chart)

        tvTotalExpense = findViewById(R.id.tv_total_expense)
        tvTotalIncome = findViewById(R.id.tv_total_income)
        tvBalance = findViewById(R.id.tv_balance)
        tvTotalTransfer = findViewById(R.id.tv_total_transfer)
        tvTotalRefund = findViewById(R.id.tv_total_refund)
        tvTotalCount = findViewById(R.id.tv_total_count)

        btnBarExpense = findViewById(R.id.btn_bar_expense)
        btnBarIncome = findViewById(R.id.btn_bar_income)
        btnPieExpense = findViewById(R.id.btn_pie_expense)
        btnPieIncome = findViewById(R.id.btn_pie_income)
        layoutMultiSelectActions = findViewById(R.id.layout_multi_select_actions)
        tvMsSummary = findViewById(R.id.tv_ms_summary)
        btnMsCancel = findViewById(R.id.btn_ms_cancel)
        btnMsSelectAll = findViewById(R.id.btn_ms_select_all)
        btnMsMove = findViewById(R.id.btn_ms_move)
        btnMsDelete = findViewById(R.id.btn_ms_delete)
        btnMsExcludeStats = findViewById(R.id.btn_ms_exclude_stats)
        nsvContent = findViewById(R.id.nsv_content)
        EdgeToEdgeInsets.applyBottomNavInsets(nsvContent)
        appBarStats = findViewById(R.id.appbar_stats)

        dateStripAdapter = DateStripAdapter { item ->
            when (item.type) {
                DateChipType.YEAR -> {
                    periodMode = PeriodMode.YEAR
                    selectedYear = item.year
                }
                DateChipType.MONTH -> {
                    periodMode = PeriodMode.MONTH
                    selectedYear = item.year
                    selectedMonth = item.month ?: 1
                }
            }
            renderAll()
        }
        rvDateStrip.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        rvDateStrip.adapter = dateStripAdapter

        categoryAdapter = CategoryStatsAdapter(
            chartColors = piePalette,
            items = emptyList(),
            isExpense = pieMode == ChartMode.EXPENSE,
            currencySymbol = "¥"
        ) { categoryName ->
            showCategoryDetails(categoryName)
        }
        rvCategoryList.layoutManager = LinearLayoutManager(this)
        rvCategoryList.isNestedScrollingEnabled = false
        rvCategoryList.overScrollMode = View.OVER_SCROLL_NEVER
        rvCategoryList.itemAnimator = null
        rvCategoryList.adapter = categoryAdapter

        billAdapter = AssetStatsBillAdapter(
            currencyProvider = { currentAsset?.currency ?: "CNY" },
            amountProvider = { bill ->
                AssetStatsCalculator.amountForAssetRow(bill, assetId, currentAsset?.currency)
            },
            ownerAssetIdProvider = { assetId },
            scope = lifecycleScope
        ).apply {
            onBillItemClick = { bill -> billDetailSheetController.showBillDetailSheet(bill, AssetStatsCalculator.detailOwnerAssetId(bill, assetId)) }
            onSelectionChanged = { count -> updateStatsMultiSelectUi(count) }
        }
        rvBillList.layoutManager = LinearLayoutManager(this)
        rvBillList.itemAnimator = null
        rvBillList.adapter = billAdapter
        setupMultiSelectActions()
    }

    private fun initListeners() {
        findViewById<View>(R.id.btn_back).setOnClickListener { finish() }
        findViewById<View>(R.id.layout_asset_switch).setOnClickListener { switchAsset() }
        findViewById<View>(R.id.btn_filter).setOnClickListener { showCustomFilterSheet() }
        setupTopBarDoubleTapToTop()

        btnBarExpense.setOnClickListener {
            barMode = ChartMode.EXPENSE
            pieMode = ChartMode.EXPENSE
            updateBarToggleState()
            updatePieToggleState()
            renderBarChart(filteredBills())
            renderPieChartAsync(currentFilterCacheKey(), filteredBills())
        }
        btnBarIncome.setOnClickListener {
            barMode = ChartMode.INCOME
            pieMode = ChartMode.INCOME
            updateBarToggleState()
            updatePieToggleState()
            renderBarChart(filteredBills())
            renderPieChartAsync(currentFilterCacheKey(), filteredBills())
        }
        btnPieExpense.setOnClickListener {
            pieMode = ChartMode.EXPENSE
            updatePieToggleState()
            renderPieChartAsync(currentFilterCacheKey(), filteredBills())
        }
        btnPieIncome.setOnClickListener {
            pieMode = ChartMode.INCOME
            updatePieToggleState()
            renderPieChartAsync(currentFilterCacheKey(), filteredBills())
        }
        nsvContent.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            if (scrollY <= oldScrollY) return@setOnScrollChangeListener
            tryAppendNextBillChunkByScroll()
        }
    }

    private fun setupTopBarDoubleTapToTop() {
        topDoubleTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                nsvContent.post { nsvContent.smoothScrollTo(0, 0) }
                rvBillList.post { rvBillList.scrollToPosition(0) }
                return true
            }
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::appBarStats.isInitialized && isEventInsideView(ev, appBarStats)) {
            topDoubleTapDetector.onTouchEvent(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun isEventInsideView(ev: MotionEvent, view: View): Boolean {
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val x = ev.rawX
        val y = ev.rawY
        return x >= loc[0] && x <= loc[0] + view.width && y >= loc[1] && y <= loc[1] + view.height
    }

    private fun setupBackPressForMultiSelect() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (billAdapter.isMultiSelectMode) {
                    billAdapter.clearSelection()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    internal fun refreshAssetAndBillsPreservingSelection() {
        filteredBillsCache.clear()
        billRowsCache.clear()
        categoryBreakdownCache.clear()
        assetStatsCacheByAssetId.remove(assetId)
        loadAssetAndBills(resetSelection = false)
    }

    internal fun loadAssetAndBills(resetSelection: Boolean = true) {
        val requestSeq = ++loadSequence
        fullBillsLoadJob?.cancel()
        billListProgressJob?.cancel()

        val cached = assetStatsCacheByAssetId[assetId]
        if (cached != null) {
            currentAsset = cached.asset
            allAssetBills = cached.bills
            filteredBillsCache.clear()
            initDateChips(resetSelection = resetSelection)
            renderAll()
        }

        lifecycleScope.launch {
            val previewResult = withContext(Dispatchers.IO) {
                db.billDao().backfillAssetLinksByName()
                val asset = db.assetDao().getAssetById(assetId)
                if (asset == null) {
                    null
                } else {
                    val bills = db.billDao().getBillsByAssetIdOrNameListLimited(
                        asset.id,
                        asset.name,
                        ASSET_STATS_INITIAL_BILL_LIST_SIZE
                    )
                    asset to bills
                }
            }
            if (requestSeq != loadSequence) return@launch
            if (previewResult == null) {
                finish()
                return@launch
            }

            val previewAsset = previewResult.first
            val previewBills = previewResult.second
                .sortedWith(compareByDescending<Bill> { it.time }.thenByDescending { it.id })
            val shouldRenderPreview = (resetSelection || currentAsset?.id != previewAsset.id) &&
                (cached == null || cached.asset.id != previewAsset.id)
            if (shouldRenderPreview) {
                currentAsset = previewAsset
                allAssetBills = previewBills
                filteredBillsCache.clear()
                billRowsCache.clear()
                categoryBreakdownCache.clear()
                initDateChips(resetSelection = resetSelection)
                renderAll()
            }

            fullBillsLoadJob = lifecycleScope.launch {
                val fullBills = withContext(Dispatchers.IO) {
                    db.billDao().getBillsByAssetIdOrNameList(previewAsset.id, previewAsset.name)
                }.sortedWith(compareByDescending<Bill> { it.time }.thenByDescending { it.id })
                if (requestSeq != loadSequence) return@launch

                val changed = currentAsset != previewAsset || fullBills != allAssetBills

                currentAsset = previewAsset
                allAssetBills = fullBills
                filteredBillsCache.clear()
                billRowsCache.clear()
                categoryBreakdownCache.clear()
                assetStatsCacheByAssetId[assetId] = AssetStatsCache(
                    asset = previewAsset,
                    bills = fullBills,
                    updatedAtMs = System.currentTimeMillis()
                )
                initDateChips(resetSelection = false)
                if (changed || shouldRenderPreview) {
                    renderAll()
                }
            }
        }
    }

    internal fun renderAll() {
        val asset = currentAsset ?: return
        if (billAdapter.isMultiSelectMode) {
            billAdapter.clearSelection()
        }
        tvToolbarTitle.text = getString(R.string.asset_stats_title_fmt, asset.name)
        val periodText = if (periodMode == PeriodMode.YEAR) {
            String.format(Locale.getDefault(), "%04d年", selectedYear)
        } else {
            String.format(Locale.getDefault(), "%04d-%02d", selectedYear, selectedMonth)
        }
        val filterText = buildFilterLabel()
        tvPeriodLabel.text = if (filterText.isNotBlank()) {
            "$periodText｜$filterText${getString(R.string.period_switch_hint)}"
        } else {
            "$periodText${getString(R.string.period_switch_hint)}"
        }

        dateStripAdapter.submit(dateChips, periodMode, selectedYear, selectedMonth)
        scrollDateStripToSelection()

        val filterKey = currentFilterCacheKey()
        val bills = filteredBills(filterKey)
        renderSummary(bills)
        renderBarChart(bills)
        renderPieChartAsync(filterKey, bills)
        renderBillSectionsProgressively(filterKey, bills)
    }

    internal fun currentFilterCacheKey(): String {
        return "${periodMode.name}_${selectedYear}_${selectedMonth}_${forcedLabel.orEmpty()}_${forcedStartTime ?: -1L}_${forcedEndTime ?: -1L}_${forcedBillType.name}_${allAssetBills.size}_${allAssetBills.firstOrNull()?.id ?: -1L}"
    }

    internal fun filteredBills(key: String = currentFilterCacheKey()): List<Bill> {
        filteredBillsCache[key]?.let { return it }
        val cal = Calendar.getInstance()
        val result = allAssetBills.filter { bill ->
            val timeMatched = if (forcedLabel == "全部") {
                true
            } else if (forcedStartTime != null && forcedEndTime != null) {
                bill.time in forcedStartTime!!..forcedEndTime!!
            } else {
                cal.timeInMillis = bill.time
                val year = cal.get(Calendar.YEAR)
                if (periodMode == PeriodMode.YEAR) {
                    year == selectedYear
                } else {
                    year == selectedYear && (cal.get(Calendar.MONTH) + 1) == selectedMonth
                }
            }
            val typeMatched = when (forcedBillType) {
                FilterBillType.EXPENSE -> !bill.excludeFromStats && bill.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && bill.type == Bill.TYPE_EXPENSE && bill.subType != Bill.SUBTYPE_REFUND
                FilterBillType.INCOME -> !bill.excludeFromStats && bill.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && bill.type == Bill.TYPE_INCOME && bill.subType != Bill.SUBTYPE_REFUND
                FilterBillType.TRANSFER -> !bill.excludeFromStats && bill.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && bill.type == Bill.TYPE_TRANSFER && bill.subType != Bill.SUBTYPE_REPAYMENT && bill.subType != Bill.SUBTYPE_REFUND
                FilterBillType.REPAYMENT -> !bill.excludeFromStats && bill.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && bill.type == Bill.TYPE_TRANSFER && bill.subType == Bill.SUBTYPE_REPAYMENT
                FilterBillType.REFUND -> !bill.excludeFromStats && bill.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED && bill.subType == Bill.SUBTYPE_REFUND
                FilterBillType.ANY -> !bill.excludeFromStats && bill.subType != Bill.SUBTYPE_BALANCE_ADJUSTMENT_EXCLUDED
            }
            timeMatched && typeMatched
        }
        filteredBillsCache[key] = result
        return result
    }
}
