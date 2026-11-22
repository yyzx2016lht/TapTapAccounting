package com.taostudio.tapaccounting.ui.main.home

import android.view.View
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.taostudio.tapaccounting.MainActivity
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.ui.common.BillStatsMultiSelect
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.common.MultiSelectBarSummary
import com.taostudio.tapaccounting.ui.common.MultiSelectMotion

internal class HomeUiListController(
    private val fragment: Fragment,
    private val rvTransactions: RecyclerView,
    private val layoutEmptyView: View,
    private val layoutMultiSelectActions: View,
    private val tvMsSummary: TextView,
    private val btnMsDelete: View,
    private val btnMsExcludeStats: View,
    private val swipeRefreshLayout: SwipeRefreshLayout,
    private val cvChartContainer: View,
    private val layoutStickyTopBar: View,
    private val ivBookSwitcher: View,
    private val tvMonthSelector: View,
    private val ivCalendarView: View,
    private val ivSearchBill: View,
    private val layoutHeaderSummary: View,
    private val getHomeAppBar: () -> com.google.android.material.appbar.AppBarLayout?,
    private val getAppBarVerticalOffset: () -> Int,
    private val isBookDrawerOpen: () -> Boolean,
    private val getIsMultiSelectModeActive: () -> Boolean,
    private val setIsMultiSelectModeActive: (Boolean) -> Unit,
    private val getHomeAdapter: () -> HomeAdapter,
    private val setHomeAdapter: (HomeAdapter) -> Unit,
    private val homeViewModel: HomeViewModel,
    private val onShowBillDetailSheet: (com.taostudio.tapaccounting.data.local.entity.Bill) -> Unit,
    private val onRefreshAccountCurrencyCache: () -> Unit,
) {
    fun setupRecyclerView() {
        val homeAdapter = homeViewModel.adapter
        setHomeAdapter(homeAdapter)

        EdgeToEdgeInsets.applyBottomNavInsets(
            rvTransactions,
            extraBottomPx = (92f * fragment.resources.displayMetrics.density).toInt()
        )

        val lm = LinearLayoutManager(fragment.context)
        lm.initialPrefetchItemCount = 12
        lm.recycleChildrenOnDetach = false
        rvTransactions.setHasFixedSize(false)
        rvTransactions.layoutManager = lm
        rvTransactions.adapter = homeAdapter
        rvTransactions.setItemViewCacheSize(36)
        (fragment.activity as? MainActivity)?.homeRecycledViewPool?.let {
            rvTransactions.setRecycledViewPool(it)
        }
        // 与资产详情同款整表刷新（notifyDataSetChanged），关掉 ItemAnimator：
        // DiffUtil 增删动画在首页 AppBar/CoordinatorLayout 下会闪退，整表刷新不需要它。
        rvTransactions.itemAnimator = null

        homeAdapter.onBillItemClick = { bill ->
            onShowBillDetailSheet(bill)
        }

        homeAdapter.onSelectionChanged = { count ->
            val main = fragment.activity as? MainActivity
            if (homeAdapter.isMultiSelectMode) {
                setIsMultiSelectModeActive(true)
                // 先收起底栏悬浮导航，再滑入操作栏
                main?.setHomeMultiSelectChrome(true)
                MultiSelectMotion.animateIn(layoutMultiSelectActions)
                tvMsSummary.text = MultiSelectBarSummary.build(
                    fragment.requireContext(),
                    homeAdapter.selectedBills.toList()
                )
                (btnMsDelete as TextView).text = fragment.getString(R.string.delete_label)
                BillStatsMultiSelect.refreshButton(
                    btnMsExcludeStats as TextView,
                    homeAdapter.selectedBills.toList()
                )
            } else {
                setIsMultiSelectModeActive(false)
                MultiSelectMotion.animateOut(layoutMultiSelectActions)
                main?.setHomeMultiSelectChrome(false)
                updateHomeFabVisibilityByDrawerState()
            }
        }

        rvTransactions.clearOnScrollListeners()
        homeAdapter.chartView = cvChartContainer
        homeAdapter.emptyView = layoutEmptyView
        onRefreshAccountCurrencyCache()

        swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            val firstVisible = (rvTransactions.layoutManager as? LinearLayoutManager)
                ?.findFirstCompletelyVisibleItemPosition() ?: RecyclerView.NO_POSITION
            if (firstVisible != 0) return@setOnChildScrollUpCallback true
            if (getAppBarVerticalOffset() != 0) return@setOnChildScrollUpCallback true
            false
        }
    }

    fun setupTopBarDoubleTapToTop() {
        val detector = android.view.GestureDetector(fragment.requireContext(), object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: android.view.MotionEvent): Boolean = true

            override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
                getHomeAppBar()?.setExpanded(true, true)
                (rvTransactions.layoutManager as? LinearLayoutManager)
                    ?.scrollToPositionWithOffset(0, 0)
                rvTransactions.post { rvTransactions.smoothScrollToPosition(0) }
                return true
            }
        })

        layoutStickyTopBar.setOnTouchListener { _, event ->
            val bookPill = ivBookSwitcher.parent as? View
            if (isTouchInsideView(event, ivBookSwitcher) ||
                (bookPill != null && isTouchInsideView(event, bookPill)) ||
                isTouchInsideView(event, tvMonthSelector) ||
                isTouchInsideView(event, ivCalendarView) ||
                isTouchInsideView(event, ivSearchBill)
            ) {
                return@setOnTouchListener false
            }
            detector.onTouchEvent(event)
        }
    }

    fun updateHomeFabVisibilityByDrawerState() {
        val main = fragment.activity as? MainActivity ?: return
        main.updateFloatingBottomBarVisibilityByDrawerState()
    }

    fun applyHomeFabDrawerProgress(slideOffset: Float) {
        val main = fragment.activity as? MainActivity ?: return
        if (!fragment.isAdded || !fragment.isVisible || getIsMultiSelectModeActive()) {
            main.updateFloatingBottomBarVisibilityByDrawerState()
            return
        }
        main.setFloatingBottomBarDrawerProgress(slideOffset)
    }

    fun applyStatusBarForHome() {
        if (!fragment.isAdded) return
        val window = fragment.requireActivity().window
        EdgeToEdgeInsets.applySurfaceStatusBar(window, decorFitsSystemWindows = false)
        ViewCompat.requestApplyInsets(layoutMultiSelectActions)
        EdgeToEdgeInsets.applyStatusBarTopPadding(layoutStickyTopBar)
    }

    fun restoreDefaultStatusBarForOtherTabs() {
        if (!fragment.isAdded) return
        EdgeToEdgeInsets.applySurfaceStatusBar(fragment.requireActivity().window, decorFitsSystemWindows = false)
    }

    fun applyHomeCollapseByScroll(offsetPx: Int) {
        // keep compatibility with old call sites
    }

    private fun getStatusBarHeight(): Int {
        val resId = fragment.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (resId > 0) fragment.resources.getDimensionPixelSize(resId) else 0
    }

    private fun isTouchInsideView(event: android.view.MotionEvent, target: View): Boolean {
        val loc = IntArray(2)
        target.getLocationOnScreen(loc)
        val left = loc[0].toFloat()
        val top = loc[1].toFloat()
        val right = left + target.width
        val bottom = top + target.height
        return event.rawX in left..right && event.rawY in top..bottom
    }
}
