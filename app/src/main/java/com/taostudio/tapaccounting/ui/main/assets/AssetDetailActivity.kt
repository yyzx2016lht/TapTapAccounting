package com.taostudio.tapaccounting.ui.main.assets

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.repository.AssetRepository
import com.taostudio.tapaccounting.logic.AssetBillBalanceHistory
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.common.UiMotion.FabScrollBehavior
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 资产详情页。
 *
 * 拆解说明（Wave 3 / Target 3.3）：
 * - 纯函数 → [AssetDetailHelpers]（`AssetDetailActionController.kt`）
 * - 菜单 / 多选 / 搜索 / 管理弹窗等交互 → 同文件内的 `AssetDetailActivity` 扩展函数
 * - 交易列表 → [AssetDetailTransactionAdapter]（`AssetDetailTransactionAdapter.kt`）
 * 本文件只保留生命周期、视图初始化、数据订阅与 FAB 显隐。
 */
class AssetDetailActivity : AppCompatActivity() {
    companion object {
        private data class AssetDetailCache(
            val asset: Asset?,
            val bills: List<Bill>,
            val updatedAtMs: Long
        )

        private val detailCacheByAssetId = mutableMapOf<Long, AssetDetailCache>()
    }

    internal lateinit var tvToolbarAssetName: TextView
    internal lateinit var rvTransactions: RecyclerView
    internal lateinit var tvBtnSearch: ImageView
    internal lateinit var layoutSearchBar: View
    internal lateinit var etBillSearch: EditText
    private lateinit var adapterInstance: AssetDetailTransactionAdapter
    internal val adapter: AssetDetailTransactionAdapter get() = adapterInstance
    internal lateinit var fabAddBill: FloatingActionButton
    internal lateinit var layoutMultiSelectActions: View
    internal lateinit var btnMsCancel: TextView
    internal lateinit var btnMsSelectAll: TextView
    internal lateinit var btnMsMove: TextView
    internal lateinit var btnMsDelete: TextView
    internal lateinit var btnMsMore: TextView
    internal lateinit var viewMsMoreDot: View
    internal lateinit var tvMsSummary: TextView
    internal var moreTipPopup: android.widget.PopupWindow? = null
    internal var moreMenuPopup: android.widget.PopupWindow? = null
    private lateinit var toolbar: androidx.appcompat.widget.Toolbar
    private lateinit var layoutToolbarActions: View
    internal lateinit var layoutBalancePanelTap: View
    internal lateinit var tvAssetBalance: TextView
    internal lateinit var layoutArchivedStatus: View
    internal lateinit var tvExcludeHint: TextView
    private lateinit var toolbarDoubleTapDetector: GestureDetector
    /** FAB 显隐规则与账单首页、资产页共用同一份（见 [FabScrollBehavior]）。 */
    private val fabScrollBehavior = FabScrollBehavior(
        hide = { hideAssetDetailFab() },
        show = { showAssetDetailFab() },
    )

    internal var assetId: Long = -1
    internal var currentAsset: Asset? = null
    internal var allAssetBills: List<Bill> = emptyList()
    internal var assetDetailRemarkText: String = ""
    internal var creditCycleSummaryText: String? = null
    internal var investmentSummaryText: String? = null
    internal var hasShownInvestmentLotPrompt = false
    /** Per-bill balance after tx, derived backward from current asset balance (not stored snapshots). */
    internal var balanceAfterByBillId: Map<Long, Double> = emptyMap()
    internal var searchQuery: String = ""
    internal val db by lazy { AppDatabase.getDatabase(this) }
    internal val assetRepository by lazy { AssetRepository(db.assetDao(), db.billDao(), db) }
    private val dfDetailTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())
    private val dfDetailTimeShort = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val billDetailSheetController by lazy(LazyThreadSafetyMode.NONE) {
        AssetBillDetailSheetController(
            activity = this,
            db = db,
            scope = lifecycleScope,
            getCurrentAssetCurrency = { currentAsset?.currency },
            getDefaultAssetId = { assetId },
            amountForAssetRow = ::amountForAssetRow,
            detailOwnerAssetId = ::detailOwnerAssetId,
            refundedAmountInBillCurrency = ::refundedAmountInBillCurrency,
            baseOriginalAmount = ::baseOriginalAmount,
            buildAssetDetailFormula = ::buildAssetDetailFormula,
            getRecyclerView = { rvTransactions }
        )
    }

    data class MonthHeaderRow(
        val monthLabel: String,
        val inflow: Double,
        val outflow: Double
    )

    object DetailActionHeaderRow

    data class BillRow(val bill: Bill, val inGroup: Boolean = false)

    data class GroupRow(val groupId: String, val bills: List<Bill>)

    override fun onResume() {
        super.onResume()
        BillUndoController.consumePending(findViewById(android.R.id.content)) {
            // Room Flow 自动刷新资产与交易列表
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_asset_detail)

        assetId = intent.getLongExtra("ASSET_ID", -1)
        if (assetId == -1L) {
            finish()
            return
        }

        initViews()
        setupBackPressForMultiSelect()
        observeData()
    }

    private fun initViews() {
        tvToolbarAssetName = findViewById(R.id.tv_toolbar_asset_name)
        rvTransactions = findViewById(R.id.rv_transactions)
        tvBtnSearch = findViewById(R.id.tv_btn_search)
        layoutSearchBar = findViewById(R.id.layout_asset_search_bar)
        etBillSearch = findViewById(R.id.et_asset_bill_search)
        layoutMultiSelectActions = findViewById(R.id.layout_multi_select_actions)
        btnMsCancel = findViewById(R.id.btn_ms_cancel)
        btnMsSelectAll = findViewById(R.id.btn_ms_select_all)
        btnMsMove = findViewById(R.id.btn_ms_move)
        btnMsDelete = findViewById(R.id.btn_ms_delete)
        btnMsMore = findViewById(R.id.btn_ms_more)
        viewMsMoreDot = findViewById(R.id.view_ms_more_dot)
        tvMsSummary = findViewById(R.id.tv_ms_summary)

        toolbar = findViewById(R.id.toolbar)
        layoutToolbarActions = findViewById(R.id.layout_toolbar_actions)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.title = ""
        setupToolbarDoubleTapToHome()
        updateSearchButtonState(false)
        tvBtnSearch.setOnClickListener { toggleSearchPanel() }
        findViewById<View>(R.id.tv_btn_stats).setOnClickListener {
            startActivity(Intent(this, AssetStatsActivity::class.java).putExtra("ASSET_ID", assetId))
        }
        etBillSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                searchQuery = s?.toString().orEmpty()
                applyBillSearch()
            }
        })

        findViewById<View>(R.id.tv_btn_manage).setOnClickListener {
            showAssetManageDialog()
        }

        layoutBalancePanelTap = findViewById(R.id.layout_balance_panel_tap)
        tvAssetBalance = findViewById(R.id.tv_asset_balance)
        layoutBalancePanelTap.setOnClickListener { showBillBalanceDisplaySheet() }

        layoutArchivedStatus = findViewById(R.id.layout_archived_status)
        tvExcludeHint = findViewById(R.id.tv_exclude_hint)
        findViewById<View>(R.id.tv_action_unarchive).setOnClickListener { setCurrentAssetArchived(false) }

        rvTransactions.layoutManager = LinearLayoutManager(this)
        adapterInstance = AssetDetailTransactionAdapter(this).apply {
            onBillItemClick = { bill -> billDetailSheetController.showBillDetailSheet(bill, detailOwnerAssetId(bill)) }
            onSelectionChanged = { count -> updateDetailMultiSelectUi(count) }
        }
        rvTransactions.adapter = adapter
        rvTransactions.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                super.onScrolled(recyclerView, dx, dy)
                applyFabScrollBehavior(dy)
            }
        })

        fabAddBill = findViewById(R.id.fab_add_bill)
        EdgeToEdgeInsets.applyBottomNavInsets(rvTransactions)
        EdgeToEdgeInsets.applyBottomNavMargin(fabAddBill)
        fabAddBill.setOnClickListener {
            showAddBillForAsset()
        }
        fabAddBill.post { showAssetDetailFab() }
        setupMultiSelectActions()
    }

    private fun setupBackPressForMultiSelect() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (adapter.isMultiSelectMode) {
                    adapter.clearSelection()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun setupToolbarDoubleTapToHome() {
        toolbarDoubleTapDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                rvTransactions.post { rvTransactions.smoothScrollToPosition(0) }
                return true
            }
        })
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (::toolbarDoubleTapDetector.isInitialized &&
            isEventInsideView(ev, toolbar) &&
            (!::layoutToolbarActions.isInitialized || !isEventInsideView(ev, layoutToolbarActions))
        ) {
            val localX = ev.rawX - toolbar.screenX()
            val localY = ev.rawY - toolbar.screenY()
            if (!toolbar.isTouchInsideChild(localX, localY)) {
                toolbarDoubleTapDetector.onTouchEvent(ev)
            }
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

    private fun View.screenX(): Int {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return loc[0]
    }

    private fun View.screenY(): Int {
        val loc = IntArray(2)
        getLocationOnScreen(loc)
        return loc[1]
    }

    private fun View.isTouchInsideChild(x: Float, y: Float): Boolean {
        val group = this as? ViewGroup ?: return false
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child.visibility != View.VISIBLE) continue
            if (x >= child.left && x <= child.right && y >= child.top && y <= child.bottom) {
                if (child.isClickable) return true
                if (child is ViewGroup && child.isTouchInsideChild(x - child.left, y - child.top)) {
                    return true
                }
            }
        }
        return false
    }

    override fun onStop() {
        hideMoreTipPopup()
        dismissMoreMenu()
        super.onStop()
    }

    private fun observeData() {
        detailCacheByAssetId[assetId]?.let { cached ->
            currentAsset = cached.asset ?: currentAsset
            if (cached.asset != null) {
                updateAssetUI(cached.asset)
            }
            allAssetBills = cached.bills
            recomputeBalanceAfterMap()
            applyBillSearch()
        }

        lifecycleScope.launch {
            db.assetDao().observeAssetById(assetId).filterNotNull().collectLatest { asset ->
                currentAsset = asset
                updateAssetUI(asset)
                detailCacheByAssetId[assetId] = AssetDetailCache(
                    asset = asset,
                    bills = allAssetBills,
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }

        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                db.billDao().backfillAssetLinksByName()
            }
            val assetName = currentAsset?.name.orEmpty()
            db.billDao().getBillsByAssetIdOrName(assetId, assetName).collectLatest { bills ->
                allAssetBills = bills
                recomputeBalanceAfterMap()
                applyBillSearch()
                detailCacheByAssetId[assetId] = AssetDetailCache(
                    asset = currentAsset,
                    bills = bills,
                    updatedAtMs = System.currentTimeMillis()
                )
            }
        }
    }

    internal fun recomputeBalanceAfterMap() {
        val asset = currentAsset ?: return
        balanceAfterByBillId = AssetBillBalanceHistory.computeBalanceAfterByBillId(
            bills = allAssetBills,
            assetId = assetId,
            assetName = asset.name,
            assetCurrency = asset.currency,
            currentBalance = asset.balance
        )
        if (isAdapterReady()) {
            adapter.setBalanceAfterByBillId(balanceAfterByBillId)
        }
    }

    internal fun isAdapterReady(): Boolean = ::adapterInstance.isInitialized

    internal fun showAssetDetailFab() {
        fabScrollBehavior.markVisible()
        fabAddBill.show()
    }

    internal fun hideAssetDetailFab() {
        fabScrollBehavior.markHidden()
        fabAddBill.hide()
    }

    private fun applyFabScrollBehavior(dy: Int) {
        fabScrollBehavior.onScroll(dy, atTop = !rvTransactions.canScrollVertically(-1))
    }

    // 供 `billDetailSheetController` 直接取函数引用；实现全部在 [AssetDetailHelpers]。
    internal fun amountForAssetRow(bill: Bill, ownerAssetId: Long): Double =
        AssetDetailHelpers.amountForAssetRow(bill, ownerAssetId, currentAsset?.currency)

    internal fun detailOwnerAssetId(bill: Bill): Long =
        AssetDetailHelpers.detailOwnerAssetId(bill, assetId)

    internal fun refundedAmountInBillCurrency(bill: Bill): Double =
        AssetDetailHelpers.refundedAmountInBillCurrency(bill)

    internal fun baseOriginalAmount(bill: Bill): Double = AssetDetailHelpers.baseOriginalAmount(bill)

    internal fun buildAssetDetailFormula(bill: Bill, ownerAssetId: Long): String? =
        AssetDetailHelpers.buildAssetDetailFormula(bill, ownerAssetId)
}
