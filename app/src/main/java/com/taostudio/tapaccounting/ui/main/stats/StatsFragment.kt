package com.taostudio.tapaccounting.ui.main.stats

import android.graphics.Color
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.github.mikephil.charting.charts.PieChart
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.sync.SharedSyncScheduler
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.ui.budget.BudgetManageActivity
import com.taostudio.tapaccounting.ui.budget.BudgetYearActivity
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.main.home.HomeViewModel
import com.taostudio.tapaccounting.viewscope.LedgerViewScopeStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

class StatsFragment : Fragment() {
    companion object {
        internal const val TAG = "StatsFragment"
        internal const val ENABLE_JANK_MONITOR = false
        internal const val CHART_ANIMATE_MAX_ITEMS = 6
        internal const val CHART_ANIMATE_MAX_BILLS = 120
        internal const val CHART_HEAVY_BILLS_THRESHOLD = 180
        internal const val CHART_HEAVY_CATEGORIES_THRESHOLD = 8
        internal const val CHART_HEAVY_RENDER_DELAY_MS = 96L
        internal const val MODE_SWITCH_ANIM_MIN_INTERVAL_MS = 360L
        internal const val ENTER_ANIM_DURATION_MS = 120L
    }

    /** 与首页共享的时间状态（Activity 作用域） */
    internal val homeViewModel: HomeViewModel by activityViewModels()

    internal val viewModel: StatsViewModel by viewModels {
        // P2-9: use application context
        val db = AppDatabase.getDatabase(requireNotNull(activity).application)
        StatsViewModelFactory(db.billDao()) { bookName -> db.sharedLedgerDao().getByBookName(bookName)?.localMemberId }
    }

    internal lateinit var pieChart: PieChart
    internal lateinit var cardInsights: View
    internal lateinit var tvInsightComparison: TextView
    internal lateinit var rvInsightCards: RecyclerView
    internal lateinit var tvInsightEmpty: TextView
    internal lateinit var insightCardAdapter: InsightCardAdapter
    internal lateinit var rvCategoryList: RecyclerView
    internal lateinit var categoryAdapter: CategoryStatsAdapter
    internal var isCategoryExpense = true


    internal lateinit var tvTotalExpense: TextView
    internal lateinit var tvTotalIncome: TextView
    internal lateinit var tvBalance: TextView
    internal lateinit var tvDailyAvg: TextView
    internal lateinit var tvTotalExpenseLabel: TextView
    internal lateinit var tvTotalIncomeLabel: TextView
    internal lateinit var tvTotalTransfer: TextView
    internal lateinit var tvTotalRepayment: TextView
    internal lateinit var tvTotalRefund: TextView
    internal lateinit var tvBudgetStatus: TextView
    internal lateinit var tvBudgetEntryTitle: TextView
    internal lateinit var tvRecurringStatus: TextView
    internal lateinit var tvDateSelector: TextView
    internal lateinit var tvDailyAvgLabel: TextView
    internal lateinit var btnModeMonth: TextView
    internal lateinit var btnModeYear: TextView
    internal lateinit var btnCategoryExpense: View
    internal lateinit var btnCategoryIncome: View
    internal lateinit var indicatorModeMonth: View
    internal lateinit var indicatorModeYear: View

    internal lateinit var rowTotalExpense: View
    internal lateinit var rowTotalIncome: View
    internal lateinit var rowTotalDailyAvg: View
    internal lateinit var rowTransfer: View
    internal lateinit var rowRepayment: View
    internal lateinit var rowRefund: View
    internal lateinit var layoutOverviewExtra: View
    internal lateinit var layoutCategoryTypeSwitcher: View
    internal lateinit var tvCategoryReportTitle: TextView
    internal lateinit var rowRecurringEntry: View
    internal lateinit var layoutMemberStatsSection: View
    internal lateinit var layoutMemberStats: LinearLayout
    internal lateinit var btnOverviewExpandArea: View
    internal lateinit var ivOverviewExpand: View
    internal lateinit var tvBudgetScopeNote: TextView
    internal lateinit var btnBookSwitch: ImageView
    internal lateinit var btnFilter: ImageView
    internal lateinit var btnPrevDate: ImageView
    internal lateinit var btnNextDate: ImageView

    internal lateinit var emptyStateContainer: View
    internal lateinit var statsContentContainer: View
    internal lateinit var topPanel: View
    internal var topPanelBaseMarginTop: Int = 0
    internal lateinit var nsvStats: NestedScrollView
    internal lateinit var layoutModeSwitcher: View
    internal var modeSwitcherRevealProgress: Float = 1f

    internal var selectedCategories: Set<String> = emptySet()
    internal var isOverviewExpanded = false
    internal var hasAppliedBudgetModeDefaultExpansion = false
    internal var hasSharedMembers = false
    internal var lastModeIsMonth: Boolean? = null
    internal var lastDateLabel: String? = null
    internal var lastHostSyncSignature: String? = null
    internal var lastScreenRenderKey: Long? = null
    internal var lastCategoryListRenderKey: Long? = null
    private var lastChartRenderKey: Long? = null
    internal var chartRenderJob: Job? = null
    internal var featureEntryStatusJob: Job? = null
    internal var memberStatsJob: Job? = null
    internal var budgetOverviewJob: Job? = null
    private var hostSyncJob: Job? = null
    internal var lastFeatureEntryStatusKey: String? = null
    internal var hasPlayedEnterAnimation = false
    internal var lastModeSwitchAnimAt = 0L
    private var frameCallbackPosted = false
    private var lastFrameNs = 0L
    private var frameSampleUntilMs = 0L
    internal var perfStage = "idle"
    private val frameCallback: Choreographer.FrameCallback = Choreographer.FrameCallback { frameTimeNanos ->
        if (!frameCallbackPosted) return@FrameCallback
        if (lastFrameNs != 0L) {
            val deltaMs = (frameTimeNanos - lastFrameNs) / 1_000_000.0
            if (deltaMs >= 24.0) {
                Log.w(TAG, "jank frame: ${"%.1f".format(Locale.US, deltaMs)}ms stage=$perfStage")
            }
        }
        lastFrameNs = frameTimeNanos
        if (SystemClock.elapsedRealtime() <= frameSampleUntilMs) {
            Choreographer.getInstance().postFrameCallback(frameCallback)
        } else {
            frameCallbackPosted = false
            lastFrameNs = 0L
            perfStage = "idle"
            Log.d(TAG, "jank monitor stop: timeout")
        }
    }

    // 方案 B 暖色序列（浅色）：鼠尾草青 / 赤陶红 / 琥珀 / 松针绿 / 紫 / 赭黄 / 砖橙 / 石墨
    private val lightChartColors = listOf(
        "#0D9488", "#DC4C3E", "#D97706", "#15803D", "#7C3AED", "#A16207", "#C2410C", "#52525B"
    ).map { Color.parseColor(it) }

    // 深色对应提亮版，保证深色底上仍清晰可辨
    private val darkChartColors = listOf(
        "#2DD4BF", "#F87171", "#FBBF24", "#4ADE80", "#A78BFA", "#FCD34D", "#FB923C", "#A1A1AA"
    ).map { Color.parseColor(it) }

    internal val chartColors: List<Int>
        get() = if (context?.let { EdgeToEdgeInsets.isNightMode(it) } == true) darkChartColors else lightChartColors

    internal val dfDateLabel = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val root = inflater.inflate(R.layout.fragment_stats, container, false)
        initViews(root)
        setupListeners(root)
        observeViewModel()
        return root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        syncHostSelectionIfNeeded("onViewCreated")
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                AppDatabase.getDatabase(requireContext().applicationContext)
                    .budgetDao()
                    .observeAll()
                    .collectLatest { updateUI(viewModel.uiState.value) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden && isAdded) {
            com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(
                window = requireActivity().window,
                context = requireContext(),
                decorFitsSystemWindows = false
            )
        }
        syncHostSelectionIfNeeded("onResume")
        refreshFeatureEntryStatus()
        if (!isHidden) SharedSyncScheduler.enqueueIfHasSharedLedgers(requireContext().applicationContext)
        val state = viewModel.uiState.value
        updateUI(state)
        playEnterAnimationIfNeeded()
        startJankMonitor("onResume")
        view?.let { root ->
            BillUndoController.consumePending(root) {
                updateUI(viewModel.uiState.value)
            }
        }
    }

    override fun onPause() {
        stopJankMonitor("onPause")
        super.onPause()
    }

    /**
     * MainActivity 使用 hide/show 管理 Tab，切换 Tab 时不会触发 onResume，
     * 需要在 onHiddenChanged 中同步日期。
     */
    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            if (isAdded) {
                com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets.applyDefaultSurfaceStatusBar(
                    window = requireActivity().window,
                    context = requireContext(),
                    decorFitsSystemWindows = false
                )
            }
            // Fragment 从隐藏变为可见（即切换到统计 Tab）
            syncHostSelectionIfNeeded("onHiddenChanged:show")
            refreshFeatureEntryStatus()
            SharedSyncScheduler.enqueueIfHasSharedLedgers(requireContext().applicationContext)
            startJankMonitor("onHiddenChanged:show")
        } else {
            stopJankMonitor("onHiddenChanged:hidden")
        }
    }

    /**
     * 将统计页日期对齐到首页账单页正在查看的年月：
     * - 月模式时：显示同年同月（如 2025-03）
     * - 年模式时：显示同年（如 2025）
     */
    private fun syncDateFromHomeIfNeeded() {
        val homeState = homeViewModel.uiState.value
        val targetYear = homeState.selectedYear
        val targetMonth = (homeState.selectedMonth - 1).coerceIn(0, 11)
        val statsState = viewModel.uiState.value

        if (statsState.year != targetYear || statsState.month != targetMonth) {
            viewModel.setYearMonth(targetYear, targetMonth)
        }
    }

    private fun syncHostSelectionIfNeeded(reason: String) {
        val homeState = homeViewModel.uiState.value
        val targetYear = homeState.selectedYear
        val targetMonth = (homeState.selectedMonth - 1).coerceIn(0, 11)
        val globalBook = BookAccountManager.normalizeBookName(BookAccountManager.getSelectedBook(requireContext()))
        hostSyncJob?.cancel()
        hostSyncJob = viewLifecycleOwner.lifecycleScope.launch {
            val context = requireContext().applicationContext
            val scope = withContext(Dispatchers.IO) {
                LedgerViewScopeStore.resolve(context, AppDatabase.getDatabase(context), globalBook)
            }
            val targetBookFilter = scope.singleBookName
            val signature = "$targetYear|$targetMonth|${scope.signature}"
            val current = viewModel.uiState.value
            if (
                signature != lastHostSyncSignature ||
                current.year != targetYear ||
                current.month != targetMonth ||
                current.viewScope?.signature != scope.signature
            ) {
                lastHostSyncSignature = signature
                Log.d(TAG, "syncHostSelectionIfNeeded: reason=$reason, signature=$signature")
                viewModel.syncHostSelection(targetYear, targetMonth, targetBookFilter, scope)
            }
        }
    }

    private fun syncHomeDateFromStatsIfNeeded(state: StatsUiState) {
        if (!isAdded || isHidden || !isVisible || !isResumed) return
        if (!state.isMonthMode) return
        if (state.forcedStartTime != null || state.forcedEndTime != null) return

        val targetYear = state.year
        val targetMonth = state.month + 1
        val homeState = homeViewModel.uiState.value
        if (homeState.selectedYear != targetYear || homeState.selectedMonth != targetMonth) {
            homeViewModel.setMonth(targetYear, targetMonth)
        }
    }

    private fun initViews(root: View) {
        topPanel = root.findViewById(R.id.stats_top_panel)
        topPanelBaseMarginTop = (topPanel.layoutParams as ViewGroup.MarginLayoutParams).topMargin
        nsvStats = root.findViewById(R.id.nsv_stats)
        EdgeToEdgeInsets.applyBottomNavInsets(nsvStats)
        layoutModeSwitcher = root.findViewById(R.id.layout_mode_switcher)
        topPanel.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            val lp = layoutModeSwitcher.layoutParams as? ViewGroup.MarginLayoutParams ?: return@addOnLayoutChangeListener
            if (v.height > 0 && lp.topMargin != v.height) {
                lp.topMargin = v.height
                layoutModeSwitcher.layoutParams = lp
            }
        }
        layoutModeSwitcher.bringToFront()
        layoutModeSwitcher.post { layoutModeSwitcher.bringToFront() }
        applyModeSwitcherProgress()

        pieChart = root.findViewById(R.id.pie_chart)

        cardInsights = root.findViewById(R.id.card_stats_insights)
        tvInsightComparison = root.findViewById(R.id.tv_insight_comparison)
        rvInsightCards = root.findViewById(R.id.rv_insight_cards)
        tvInsightEmpty = root.findViewById(R.id.tv_insight_empty)
        rvInsightCards.layoutManager = LinearLayoutManager(context)
        rvInsightCards.itemAnimator = null
        insightCardAdapter = InsightCardAdapter { card -> onInsightClick(card) }
        rvInsightCards.adapter = insightCardAdapter

        tvTotalExpense = root.findViewById(R.id.tv_total_expense)
        tvTotalIncome = root.findViewById(R.id.tv_total_income)
        tvBalance = root.findViewById(R.id.tv_balance)
        tvDailyAvg = root.findViewById(R.id.tv_daily_avg)
        tvTotalExpenseLabel = root.findViewById(R.id.tv_total_expense_label)
        tvTotalIncomeLabel = root.findViewById(R.id.tv_total_income_label)
        tvTotalTransfer = root.findViewById(R.id.tv_total_transfer)
        tvTotalRepayment = root.findViewById(R.id.tv_total_repayment)
        tvTotalRefund = root.findViewById(R.id.tv_total_refund)
        tvBudgetStatus = root.findViewById(R.id.tv_budget_status)
        tvBudgetEntryTitle = root.findViewById(R.id.tv_budget_entry_title)
        tvRecurringStatus = root.findViewById(R.id.tv_recurring_status)
        tvDateSelector = root.findViewById(R.id.tv_date_selector)
        tvDailyAvgLabel = root.findViewById(R.id.tv_daily_avg_label)
        btnModeMonth = root.findViewById(R.id.btn_mode_month)
        btnModeYear = root.findViewById(R.id.btn_mode_year)
        btnCategoryExpense = root.findViewById(R.id.btn_category_expense)
        btnCategoryIncome = root.findViewById(R.id.btn_category_income)
        indicatorModeMonth = root.findViewById(R.id.indicator_mode_month)
        indicatorModeYear = root.findViewById(R.id.indicator_mode_year)

        rowTotalExpense = root.findViewById(R.id.row_total_expense)
        rowTotalIncome = root.findViewById(R.id.row_total_income)
        rowTotalDailyAvg = root.findViewById(R.id.row_total_daily_avg)
        rowTransfer = root.findViewById(R.id.row_total_transfer)
        rowRepayment = root.findViewById(R.id.row_total_repayment)
        rowRefund = root.findViewById(R.id.row_total_refund)
        layoutOverviewExtra = root.findViewById(R.id.layout_overview_extra)
        layoutCategoryTypeSwitcher = root.findViewById(R.id.layout_category_type_switcher)
        tvCategoryReportTitle = root.findViewById(R.id.tv_category_report_title)
        rowRecurringEntry = root.findViewById(R.id.row_recurring_entry)
        layoutMemberStatsSection = root.findViewById(R.id.layout_member_stats_section)
        layoutMemberStats = root.findViewById(R.id.layout_member_stats)
        btnOverviewExpandArea = root.findViewById(R.id.btn_overview_expand_area)
        ivOverviewExpand = root.findViewById(R.id.iv_overview_expand)
        tvBudgetScopeNote = root.findViewById(R.id.tv_budget_scope_note)
        btnBookSwitch = root.findViewById(R.id.btn_book_switch)
        btnFilter = root.findViewById(R.id.btn_filter)
        btnPrevDate = root.findViewById(R.id.btn_prev_date)
        btnNextDate = root.findViewById(R.id.btn_next_date)

        emptyStateContainer = root.findViewById(R.id.empty_state_container)
        statsContentContainer = root.findViewById(R.id.stats_content_container)

        rvCategoryList = root.findViewById(R.id.rv_category_list)
        rvCategoryList.layoutManager = LinearLayoutManager(context)
        rvCategoryList.isNestedScrollingEnabled = false
        rvCategoryList.overScrollMode = View.OVER_SCROLL_NEVER
        rvCategoryList.itemAnimator = null
        categoryAdapter = CategoryStatsAdapter(
            chartColors = chartColors,
            items = emptyList(),
            isExpense = isCategoryExpense,
            currencySymbol = "¥"
        ) { categoryName ->
            showSubCategoryDetails(categoryName)
        }
        rvCategoryList.adapter = categoryAdapter

        setupPieChart()
        updateOverviewExpandState()
        applyStatusBarInset(root)
    }

    private fun applyStatusBarInset(root: View) {
        val spacer = root.findViewById<View>(R.id.stats_status_spacer) ?: return
        EdgeToEdgeInsets.applyStatusSpacerHeight(spacer)
    }

    private fun setupListeners(root: View) {
        root.findViewById<View>(R.id.btn_book_switch).setOnClickListener {
            showBookFilterDialog()
        }

        root.findViewById<View>(R.id.btn_filter).setOnClickListener {
            showCustomFilterSheet()
        }

        btnCategoryExpense.setOnClickListener {
            if (!isCategoryExpense) {
                isCategoryExpense = true
                (statsContentContainer as? ViewGroup)?.let { androidx.transition.TransitionManager.beginDelayedTransition(it) }
                updateUI(viewModel.uiState.value)
            }
        }

        btnCategoryIncome.setOnClickListener {
            if (isCategoryExpense) {
                isCategoryExpense = false
                (statsContentContainer as? ViewGroup)?.let { androidx.transition.TransitionManager.beginDelayedTransition(it) }
                updateUI(viewModel.uiState.value)
            }
        }

        btnModeMonth.setOnClickListener {
            viewModel.setMode(true)
        }

        btnModeYear.setOnClickListener {
            viewModel.setMode(false)
        }

        btnPrevDate.setOnClickListener {
            viewModel.prevDate()
        }

        btnNextDate.setOnClickListener {
            viewModel.nextDate()
        }

        root.findViewById<View>(R.id.layout_date_selector).setOnClickListener {
            showUnifiedMonthYearPicker()
        }
        nsvStats.setOnScrollChangeListener { _, _, scrollY, _, oldScrollY ->
            updateModeSwitcherByScroll(scrollY - oldScrollY, scrollY)
        }
        rvCategoryList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                updateModeSwitcherByScroll(dy, nsvStats.scrollY)
            }
        })

        root.findViewById<View>(R.id.btn_overview_expand_area).setOnClickListener {
            isOverviewExpanded = !isOverviewExpanded
            updateOverviewExpandState()
        }

        rowTotalExpense.setOnClickListener {
            val state = viewModel.uiState.value
            val budgetMode = isStatsBudgetModeEnabled(state)
            val range = budgetStatsYearMonthRange(state)
            val isYearRange = range != null && range.first != range.second
            when (resolveStatsOverviewClickAction(budgetMode, StatsOverviewSlot.FIRST, isYearRange)) {
                StatsOverviewClickAction.OPEN_BUDGET_MANAGE,
                StatsOverviewClickAction.OPEN_BUDGET_YEAR -> openBudgetDestination(state)
                StatsOverviewClickAction.SHOW_EXPENSE_BILLS -> showOverviewBillList(
                    title = "支出账单",
                    bills = viewModel.getExpenseBills().filter { matchesSelectedCategories(it) },
                    emptyMessage = "暂无支出账单"
                )
                else -> Unit
            }
        }
        rowTotalIncome.setOnClickListener {
            val state = viewModel.uiState.value
            val budgetMode = isStatsBudgetModeEnabled(state)
            val range = budgetStatsYearMonthRange(state)
            val isYearRange = range != null && range.first != range.second
            when (resolveStatsOverviewClickAction(budgetMode, StatsOverviewSlot.SECOND, isYearRange)) {
                StatsOverviewClickAction.SHOW_EXPENSE_BILLS -> showOverviewBillList(
                    title = if (budgetMode) budgetSpentBillsTitle(isYearRange) else "收入账单",
                    bills = if (budgetMode) {
                        viewModel.getExpenseBills().filter { matchesSelectedCategories(it) }
                    } else {
                        viewModel.getIncomeBills().filter { matchesSelectedCategories(it) }
                    },
                    emptyMessage = if (budgetMode) "暂无支出账单" else "暂无收入账单"
                )
                StatsOverviewClickAction.SHOW_INCOME_BILLS -> showOverviewBillList(
                    title = "收入账单",
                    bills = viewModel.getIncomeBills().filter { matchesSelectedCategories(it) },
                    emptyMessage = "暂无收入账单"
                )
                else -> Unit
            }
        }
        rowTotalDailyAvg.setOnClickListener {
            val state = viewModel.uiState.value
            val budgetMode = isStatsBudgetModeEnabled(state)
            if (!budgetMode) return@setOnClickListener
            val range = budgetStatsYearMonthRange(state)
            val isYearRange = range != null && range.first != range.second
            when (resolveStatsOverviewClickAction(budgetMode, StatsOverviewSlot.THIRD, isYearRange)) {
                StatsOverviewClickAction.OPEN_BUDGET_MANAGE,
                StatsOverviewClickAction.OPEN_BUDGET_YEAR -> openBudgetDestination(state)
                else -> Unit
            }
        }
        rowTransfer.setOnClickListener {
            showOverviewBillList(
                title = "转账账单",
                bills = viewModel.getTransferBills().filter { matchesSelectedCategories(it) },
                emptyMessage = "暂无转账账单"
            )
        }
        rowRepayment.setOnClickListener {
            showOverviewBillList(
                title = "还款账单",
                bills = viewModel.getRepaymentBills().filter { matchesSelectedCategories(it) },
                emptyMessage = "暂无还款账单"
            )
        }
        rowRefund.setOnClickListener {
            showOverviewBillList(
                title = "退款账单",
                bills = viewModel.getRefundBills().filter { matchesSelectedCategories(it) },
                emptyMessage = "暂无退款账单"
            )
        }

        // P0-1: 预算管理入口（与概览第一格/第三格同口径，见 resolveBudgetDestination）
        root.findViewById<View>(R.id.row_budget_entry)?.setOnClickListener {
            openBudgetDestination(viewModel.uiState.value)
        }

        // P0-4: 周期账单入口
        root.findViewById<View>(R.id.row_recurring_entry)?.setOnClickListener {
            startActivity(android.content.Intent(requireContext(), com.taostudio.tapaccounting.ui.recurring.RecurringBillsActivity::class.java))
        }
    }

    private fun observeViewModel() {
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.insightReport.collect { report -> renderInsights(report) }
                }
                viewModel.uiState.collect { state ->
                    if (state.isLoading && state.bills.isEmpty() && lastScreenRenderKey == null) {
                        return@collect
                    }
                    val screenRenderKey = buildScreenRenderKey(state, selectedCategories)
                    if (screenRenderKey != lastScreenRenderKey) {
                        updateUI(state)
                        lastScreenRenderKey = screenRenderKey
                    }
                    syncHomeDateFromStatsIfNeeded(state)
                }
            }
        }
    }

    internal fun updateUI(rawState: StatsUiState) {
        perfStage = "updateUI:bindSummary"
        val updateStart = SystemClock.elapsedRealtime()
        val state = applyCategoryFilter(rawState)
        val modeChanged = lastModeIsMonth != null && lastModeIsMonth != state.isMonthMode
        val symbol = state.selectedCurrency?.let { CurrencyManager.getSymbol(it) } ?: "¥"

        val hasActiveFilter = selectedCategories.isNotEmpty() ||
            state.selectedCurrency != null ||
            state.forcedStartTime != null
        btnFilter.imageTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(
                requireContext(),
                if (hasActiveFilter) R.color.brand_primary else R.color.stats_segmented_text_active
            )
        )
        val hasCustomScope = state.viewScope?.isAllBooks == false
        btnBookSwitch.imageTintList = android.content.res.ColorStateList.valueOf(
            ContextCompat.getColor(
                requireContext(),
                if (hasCustomScope) R.color.brand_primary else R.color.stats_segmented_text_active
            )
        )

        tvDateSelector.text = if (state.dateLabel.isNotBlank()) {
            state.dateLabel
        } else if (state.isMonthMode) {
            String.format(Locale.getDefault(), "%04d-%02d", state.year, state.month + 1)
        } else {
            String.format(Locale.getDefault(), "%04d", state.year)
        }

        val budgetMode = renderStatsOverview(state, symbol)
        // 非预算模式第三格历史上不可点：关闭点击避免误触与 ripple，保持原行为。
        rowTotalDailyAvg.isClickable = budgetMode
        rowTotalDailyAvg.isFocusable = budgetMode
        tvTotalTransfer.text = "$symbol${AmountFormatHelper.formatAmount(state.totalTransfer)}"
        tvTotalRepayment.text = "$symbol${AmountFormatHelper.formatAmount(state.totalRepayment)}"
        tvTotalRefund.text = "$symbol${AmountFormatHelper.formatAmount(state.totalRefund)}"
        renderMemberStats(state, symbol)
        btnPrevDate.setImageResource(if (state.isMonthMode) R.drawable.ic_chevron_left else R.drawable.ic_chevrons_left)
        btnNextDate.setImageResource(if (state.isMonthMode) R.drawable.ic_chevron_right else R.drawable.ic_chevrons_right)
        updateFeatureEntryStatus(state)
        btnPrevDate.contentDescription = if (state.isMonthMode) "上个月" else "上一年"
        btnNextDate.contentDescription = if (state.isMonthMode) "下个月" else "下一年"
        updateModeTabStyles(state.isMonthMode)
        updateCategoryTabStyles(isCategoryExpense)
        if (modeChanged) {
            playModeSwitchAnimation(state)
        } else if (lastDateLabel != null && lastDateLabel != tvDateSelector.text.toString()) {
            animateContentTransition()
        }
        lastModeIsMonth = state.isMonthMode
        lastDateLabel = tvDateSelector.text.toString()

        val hasAnyCategoryData = state.categoryStatsExpense.isNotEmpty() ||
            (!budgetMode && state.categoryStatsIncome.isNotEmpty())
        
        emptyStateContainer.visibility = if (!hasAnyCategoryData && !state.isLoading) View.VISIBLE else View.GONE
        statsContentContainer.visibility = if (hasAnyCategoryData) View.VISIBLE else View.GONE

        val list = if (isCategoryExpense) state.categoryStatsExpense else state.categoryStatsIncome
        
        // 处理当前 Tab 的空状态展示
        val layoutTabEmptyState = view?.findViewById<View>(R.id.layout_tab_empty_state)
        val tvTabEmptyText = view?.findViewById<TextView>(R.id.tv_tab_empty_text)
        val btnTabClearFilter = view?.findViewById<TextView>(R.id.btn_tab_clear_filter)
        val layoutCategoryTip = view?.findViewById<View>(R.id.layout_category_tip)
        
        if (list.isNotEmpty()) {
            pieChart.visibility = View.VISIBLE
            layoutTabEmptyState?.visibility = View.GONE
            btnTabClearFilter?.visibility = View.GONE
            layoutCategoryTip?.visibility = View.VISIBLE
        } else {
            pieChart.visibility = View.INVISIBLE
            layoutTabEmptyState?.visibility = View.VISIBLE
            layoutCategoryTip?.visibility = View.INVISIBLE
            if (hasActiveFilter) {
                tvTabEmptyText?.text = "当前筛选条件下暂无数据"
                btnTabClearFilter?.visibility = View.VISIBLE
                btnTabClearFilter?.setOnClickListener {
                    selectedCategories = emptySet()
                    if (state.forcedStartTime != null) {
                        viewModel.applyThisMonthFilter()
                    }
                    viewModel.setCurrencyFilter(null)
                    lastScreenRenderKey = null
                    lastCategoryListRenderKey = null
                    updateUI(viewModel.uiState.value)
                }
            } else {
                btnTabClearFilter?.visibility = View.GONE
                tvTabEmptyText?.text = if (isCategoryExpense) "本期暂无支出数据" else "本期暂无收入数据"
            }
        }

        val listRenderKey = buildCategoryListRenderKey(list, isCategoryExpense, symbol)
        val shouldSkipTransientEmptyList = state.isLoading && list.isEmpty() && lastCategoryListRenderKey == null
        if (!shouldSkipTransientEmptyList && listRenderKey != lastCategoryListRenderKey) {
            perfStage = "updateUI:submitList"
            categoryAdapter.submitList(list, isCategoryExpense, symbol)
            lastCategoryListRenderKey = listRenderKey
        }

        perfStage = "updateUI:scheduleChart"
        if (!shouldSkipTransientEmptyList) {
            scheduleCategoryChartUpdate(state, list.size)
        }

        val cost = SystemClock.elapsedRealtime() - updateStart
        Log.d(TAG, "updateUI done: bills=${state.bills.size}, list=${list.size}, costMs=$cost")
        perfStage = "idle"
    }

    internal fun isStatsBudgetModeEnabled(state: StatsUiState = viewModel.uiState.value): Boolean {
        if (state.viewScope?.supportsBudgetSummary == false) return false
        return com.taostudio.tapaccounting.Prefs.isStatsBudgetModeEnabled(
            requireContext(),
            state.viewScope?.legacyBookName ?: BookAccountManager.getSelectedBook(requireContext())
        )
    }

    internal fun openBudgetDestination(state: StatsUiState) {
        if (!isAdded) return
        val bookName = budgetBookNameOf(state)
        when (val dest = resolveBudgetDestination(budgetStatsYearMonthRange(state), bookName)) {
            is BudgetDestination.Year -> startActivity(
                BudgetYearActivity.intent(requireContext(), dest.year, dest.bookName)
            )
            is BudgetDestination.Manage -> startActivity(
                BudgetManageActivity.intent(
                    requireContext(),
                    yearMonth = dest.yearMonth,
                    bookName = dest.bookName
                )
            )
        }
    }

    private fun syncBookFromGlobalIfNeeded() {
        syncHostSelectionIfNeeded("globalBookChanged")
    }

    internal fun isLayoutModeSwitcherInitialized(): Boolean = ::layoutModeSwitcher.isInitialized

    internal fun isFeatureEntryViewsInitialized(): Boolean =
        ::tvBudgetStatus.isInitialized && ::tvRecurringStatus.isInitialized

    private fun startJankMonitor(reason: String) {
        if (!ENABLE_JANK_MONITOR) return
        frameSampleUntilMs = SystemClock.elapsedRealtime() + 5000L
        if (frameCallbackPosted) return
        frameCallbackPosted = true
        lastFrameNs = 0L
        perfStage = "starting"
        Log.d(TAG, "jank monitor start: $reason")
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun stopJankMonitor(reason: String) {
        if (!ENABLE_JANK_MONITOR) return
        if (!frameCallbackPosted) return
        frameCallbackPosted = false
        lastFrameNs = 0L
        perfStage = "idle"
        Log.d(TAG, "jank monitor stop: $reason")
    }
}
