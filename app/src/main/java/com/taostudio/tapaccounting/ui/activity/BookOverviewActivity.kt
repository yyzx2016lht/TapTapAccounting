package com.taostudio.tapaccounting.ui.activity

import android.os.Bundle
import android.widget.TextView
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillStatsContribution
import com.taostudio.tapaccounting.ui.main.SharedYearMonthSession
import com.taostudio.tapaccounting.ui.main.YearMonthPickerDialog
import java.util.Calendar
import java.util.Locale

class BookOverviewActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_CURRENT_BOOK = "extra_current_book"
        const val EXTRA_SELECTED_YEAR = "extra_selected_year"
        const val EXTRA_SELECTED_MONTH = "extra_selected_month"
        private const val STATE_YEAR_MODE = "state_year_mode"
        private const val STATE_COLLAPSED_EXPANDED = "state_collapsed_expanded"
        private const val STATE_SELECTED_YEAR = "state_selected_year"
        private const val STATE_SELECTED_MONTH = "state_selected_month"
    }

    private var selectedYear: Int = Calendar.getInstance().get(Calendar.YEAR)
    private var selectedMonth: Int = Calendar.getInstance().get(Calendar.MONTH) + 1
    private var isYearMode: Boolean = false
    private var collapsedBooksExpanded: Boolean = false
    private var skipNextOnResumeLoad: Boolean = false

    private lateinit var secondaryHeader: com.taostudio.tapaccounting.ui.widget.SecondaryPageHeaderView
    private lateinit var tvCurrentPeriod: TextView
    private lateinit var tvTotalExpense: TextView
    private lateinit var tvTotalIncome: TextView
    private lateinit var tvTotalBalance: TextView
    private lateinit var btnPeriodPrev: ImageView
    private lateinit var btnPeriodNext: ImageView
    private lateinit var layoutCurrentPeriodTrigger: android.view.View
    private lateinit var btnViewMonth: TextView
    private lateinit var btnViewYear: TextView
    private lateinit var rvBookOverview: RecyclerView
    private lateinit var tvEmptyBookOverview: TextView

    private lateinit var adapter: BookOverviewAdapter
    private var currentBook: String = BookAccountManager.DEFAULT_BOOK

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_book_overview)

        currentBook = intent.getStringExtra(EXTRA_CURRENT_BOOK)
            ?: BookAccountManager.getDefaultBook(this)
        val (sessionYear, sessionMonth) = SharedYearMonthSession.getYearMonth()
        selectedYear = (savedInstanceState?.getInt(STATE_SELECTED_YEAR)
            ?: intent.getIntExtra(EXTRA_SELECTED_YEAR, sessionYear)).coerceIn(2000, 2100)
        selectedMonth = (savedInstanceState?.getInt(STATE_SELECTED_MONTH)
            ?: intent.getIntExtra(EXTRA_SELECTED_MONTH, sessionMonth)).coerceIn(1, 12)
        if (savedInstanceState != null) {
            isYearMode = savedInstanceState.getBoolean(STATE_YEAR_MODE, false)
            collapsedBooksExpanded = savedInstanceState.getBoolean(STATE_COLLAPSED_EXPANDED, false)
        }

        findViewById<android.view.View>(R.id.btn_back).setOnClickListener { finish() }

        bindViews()
        com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets.applySurfaceStatusBar(window, decorFitsSystemWindows = false)
        com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets.applyStatusBarTopPadding(secondaryHeader)
        com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets.applyBottomNavInsets(rvBookOverview)
        setupAdapter()
        setupDragDrop()
        setupPeriodControls()
        skipNextOnResumeLoad = true
        loadData()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_YEAR_MODE, isYearMode)
        outState.putBoolean(STATE_COLLAPSED_EXPANDED, collapsedBooksExpanded)
        outState.putInt(STATE_SELECTED_YEAR, selectedYear)
        outState.putInt(STATE_SELECTED_MONTH, selectedMonth)
    }

    private fun bindViews() {
        secondaryHeader = findViewById(R.id.secondary_header)
        secondaryHeader.viewModeSwitch.visibility = android.view.View.VISIBLE
        tvCurrentPeriod = findViewById(R.id.tvCurrentPeriod)
        tvTotalExpense = findViewById(R.id.tvTotalExpense)
        tvTotalIncome = findViewById(R.id.tvTotalIncome)
        tvTotalBalance = findViewById(R.id.tvTotalBalance)
        btnPeriodPrev = findViewById(R.id.btnPeriodPrev)
        btnPeriodNext = findViewById(R.id.btnPeriodNext)
        layoutCurrentPeriodTrigger = findViewById(R.id.layoutCurrentPeriodTrigger)
        btnViewMonth = secondaryHeader.viewModeMonthBtn
        btnViewYear = secondaryHeader.viewModeYearBtn
        rvBookOverview = findViewById(R.id.rvBookOverview)
        tvEmptyBookOverview = findViewById(R.id.tvEmptyBookOverview)
    }

    private fun setupAdapter() {
        adapter = BookOverviewAdapter(
            onCardClick = cardClick@ { item ->
                if (item.bookName == BookAccountManager.COLLAPSED_BOOK_GROUP) {
                    collapsedBooksExpanded = !collapsedBooksExpanded
                    loadData()
                    return@cardClick
                }
                // 点击卡片返回选中的账本
                val resultIntent = android.content.Intent()
                resultIntent.putExtra(EXTRA_CURRENT_BOOK, item.bookName)
                setResult(RESULT_OK, resultIntent)
                finish()
            },
            onOrderChanged = { newOrder ->
                // 拖拽结束后持久化新顺序
                BookAccountManager.reorderBookAccounts(this, newOrder)
            }
        )
        adapter.setYearMode(isYearMode)
        rvBookOverview.layoutManager = LinearLayoutManager(this)
        rvBookOverview.adapter = adapter
    }

    private fun setupDragDrop() {
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0
        ) {
            private var dragFrom = -1
            private var dragTo = -1

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.adapterPosition
                val to = target.adapterPosition
                if (dragFrom == -1) dragFrom = from
                dragTo = to
                adapter.onItemMove(from, to)
                return true
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                // 只有真正发生了移动才持久化
                if (dragFrom != -1 && dragTo != -1 && dragFrom != dragTo) {
                    adapter.onDragEnd()
                }
                dragFrom = -1
                dragTo = -1
                // 恢复卡片透明度
                viewHolder.itemView.alpha = 1f
                viewHolder.itemView.scaleX = 1f
                viewHolder.itemView.scaleY = 1f
            }

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    // 拖拽中：轻微放大 + 半透明，给出被"拎起"的视觉反馈
                    viewHolder?.itemView?.apply {
                        animate().scaleX(1.03f).scaleY(1.03f).alpha(0.92f).setDuration(120).start()
                    }
                }
            }

            override fun isLongPressDragEnabled(): Boolean = true
        }

        ItemTouchHelper(callback).attachToRecyclerView(rvBookOverview)
    }

    private fun setupPeriodControls() {
        btnPeriodPrev.setOnClickListener { stepPeriod(-1) }
        btnPeriodNext.setOnClickListener { stepPeriod(+1) }
        layoutCurrentPeriodTrigger.setOnClickListener { showPeriodPicker() }

        btnViewMonth.setOnClickListener {
            if (isYearMode) {
                isYearMode = false
                updateViewModeStyle()
                updatePeriodText()
                adapter.setYearMode(isYearMode)
                loadData()
            }
        }
        btnViewYear.setOnClickListener {
            if (!isYearMode) {
                isYearMode = true
                updateViewModeStyle()
                updatePeriodText()
                adapter.setYearMode(isYearMode)
                loadData()
            }
        }
        updatePeriodText()
        updateViewModeStyle()
    }

    override fun onResume() {
        super.onResume()
        if (skipNextOnResumeLoad) {
            skipNextOnResumeLoad = false
            return
        }
        loadData()
    }

    private fun showPeriodPicker() {
        if (isYearMode) {
            YearMonthPickerDialog.show(
                context = this,
                title = "选择年份",
                initialYear = selectedYear,
                initialMonth = selectedMonth,
                yearOnly = true
            ) { year, _ ->
                selectedYear = year
                updatePeriodText()
                loadData()
            }
        } else {
            YearMonthPickerDialog.show(
                context = this,
                title = "选择年月",
                initialYear = selectedYear,
                initialMonth = selectedMonth
            ) { year, month ->
                selectedYear = year
                selectedMonth = month
                updatePeriodText()
                loadData()
            }
        }
    }

    private fun stepPeriod(delta: Int) {
        if (isYearMode) {
            selectedYear += delta
        } else {
            selectedMonth += delta
            if (selectedMonth > 12) { selectedMonth = 1; selectedYear++ }
            if (selectedMonth < 1)  { selectedMonth = 12; selectedYear-- }
        }
        updatePeriodText()
        loadData()
    }

    private fun updatePeriodText() {
        tvCurrentPeriod.text = if (isYearMode) {
            "${selectedYear}年"
        } else {
            String.format(Locale.getDefault(), "%04d-%02d", selectedYear, selectedMonth)
        }
    }

    private fun updateViewModeStyle() {
        val activeColor = getColor(R.color.text_primary)
        val inactiveColor = getColor(R.color.text_secondary)
        if (!isYearMode) {
            btnViewMonth.setBackgroundResource(R.drawable.bg_segmented_pill_active)
            btnViewMonth.setTextColor(activeColor)
            btnViewMonth.setTypeface(null, android.graphics.Typeface.BOLD)
            btnViewYear.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            btnViewYear.setTextColor(inactiveColor)
            btnViewYear.setTypeface(null, android.graphics.Typeface.NORMAL)
        } else {
            btnViewYear.setBackgroundResource(R.drawable.bg_segmented_pill_active)
            btnViewYear.setTextColor(activeColor)
            btnViewYear.setTypeface(null, android.graphics.Typeface.BOLD)
            btnViewMonth.setBackgroundColor(android.graphics.Color.TRANSPARENT)
            btnViewMonth.setTextColor(inactiveColor)
            btnViewMonth.setTypeface(null, android.graphics.Typeface.NORMAL)
        }
    }

    private fun loadData() {
        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) { buildOverviewItems() }
            // 收纳组展开时列表同时包含「收纳组」聚合条和组内真实账本，汇总须排除聚合条防重复计数
            val summaryItems = if (collapsedBooksExpanded) {
                items.filter { it.bookName != BookAccountManager.COLLAPSED_BOOK_GROUP }
            } else {
                items
            }
            val totalExpense = summaryItems.sumOf { it.expense }
            val totalIncome = summaryItems.sumOf { it.income }
            val rawBalance = Math.round((totalIncome - totalExpense) * 100) / 100.0
            val totalBalance = if (kotlin.math.abs(rawBalance) < 0.005) 0.0 else rawBalance

            adapter.submitList(items)
            tvEmptyBookOverview.visibility =
                if (items.isEmpty()) android.view.View.VISIBLE else android.view.View.GONE

            tvTotalExpense.text = AmountFormatHelper.formatMoney(totalExpense)
            tvTotalIncome.text = AmountFormatHelper.formatMoney(totalIncome)
            tvTotalExpense.setTextColor(
                if (kotlin.math.abs(totalExpense) < 0.005) getColor(R.color.text_tertiary)
                else getColor(R.color.expense_color)
            )
            tvTotalIncome.setTextColor(
                if (kotlin.math.abs(totalIncome) < 0.005) getColor(R.color.text_tertiary)
                else getColor(R.color.income_color)
            )
            tvTotalBalance.text = AmountFormatHelper.formatMoney(totalBalance, includePlus = totalBalance > 0)
            tvTotalBalance.setTextColor(
                when {
                    totalBalance > 0 -> getColor(R.color.income_color)
                    totalBalance < 0 -> getColor(R.color.expense_color)
                    else -> amountColor(this@BookOverviewActivity, 0.0)
                }
            )
        }
    }

    private suspend fun buildOverviewItems(): List<BookOverviewItem> {
        val ctx = this
        val db = AppDatabase.getDatabase(ctx)
        val allBooks = BookAccountManager.getBookAccounts(ctx)
            .map { BookAccountManager.normalizeBookName(it) }
            .filter { it != BookAccountManager.ALL_BOOK }
        val collapsedBooks = BookAccountManager.getCollapsedBookAccounts(ctx, allBooks)
            .map { BookAccountManager.normalizeBookName(it) }
            .toSet()
        val books = BookAccountManager.getDisplayBookAccounts(
            context = ctx,
            books = allBooks,
            includeAllBook = false,
            collapsedGroupExpanded = collapsedBooksExpanded
        )
        val (startMs, endMs) = getPeriodRange()
        val allBills: List<Bill> = db.billDao().getBillsBetweenTimesList(startMs, endMs)

        return books.map { normalizedBook ->
            val targetBooks = if (normalizedBook == BookAccountManager.COLLAPSED_BOOK_GROUP) {
                collapsedBooks
            } else {
                setOf(normalizedBook)
            }
            val billsForBook = allBills.filter {
                targetBooks.any { book -> BookAccountManager.isBillInBook(it.bookName, book) }
            }
            val expense = billsForBook
                .sumOf { bill ->
                    val amount = if (bill.currency == "CNY") bill.amount else bill.amount * bill.exchangeRate
                    BillStatsContribution.from(bill, amount).expense
                }
            val income = billsForBook
                .sumOf { bill ->
                    val amount = if (bill.currency == "CNY") bill.amount else bill.amount * bill.exchangeRate
                    BillStatsContribution.from(bill, amount).income
                }

            BookOverviewItem(
                bookName = normalizedBook,
                themeColor = if (normalizedBook == BookAccountManager.COLLAPSED_BOOK_GROUP) {
                    android.graphics.Color.parseColor("#8E9CAF")
                } else {
                    BookAccountManager.getBookColor(ctx, normalizedBook)
                },
                bannerPath = if (normalizedBook == BookAccountManager.COLLAPSED_BOOK_GROUP) {
                    null
                } else {
                    BookAccountManager.getBookBannerPath(ctx, normalizedBook)
                },
                expense = expense,
                income = income,
                isCurrentBook = normalizedBook == BookAccountManager.normalizeBookName(currentBook)
            )
        }
    }

    private fun getPeriodRange(): Pair<Long, Long> {
        val cal = Calendar.getInstance()
        return if (isYearMode) {
            cal.set(selectedYear, Calendar.JANUARY, 1, 0, 0, 0)
            cal.set(Calendar.MILLISECOND, 0)
            val start = cal.timeInMillis
            cal.set(selectedYear, Calendar.DECEMBER, 31, 23, 59, 59)
            cal.set(Calendar.MILLISECOND, 999)
            start to cal.timeInMillis
        } else {
            cal.set(selectedYear, selectedMonth - 1, 1)
            val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)
            cal.set(selectedYear, selectedMonth - 1, 1, 0, 0, 0)
            cal.set(Calendar.MILLISECOND, 0)
            val start = cal.timeInMillis
            cal.set(selectedYear, selectedMonth - 1, daysInMonth, 23, 59, 59)
            cal.set(Calendar.MILLISECOND, 999)
            start to cal.timeInMillis
        }
    }
}

