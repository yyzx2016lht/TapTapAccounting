package com.taostudio.tapaccounting.ui.main.assets

import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.switchmaterial.SwitchMaterial
import com.taostudio.tapaccounting.AddAssetActivity
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.AssetBillBalanceDisplay
import com.taostudio.tapaccounting.logic.BillAssetImpactService
import com.taostudio.tapaccounting.logic.BillDeleteUndo
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.BillMutationService
import com.taostudio.tapaccounting.logic.CurrencyUtils
import com.taostudio.tapaccounting.logic.InvestmentInterestService
import com.taostudio.tapaccounting.logic.InvestmentLotDraftStorage
import com.taostudio.tapaccounting.logic.InvestmentLotEntryHelper
import com.taostudio.tapaccounting.logic.PaymentGroups
import com.taostudio.tapaccounting.ui.common.AddBillEntrySheetLauncher
import com.taostudio.tapaccounting.ui.common.BillRowAnimator
import com.taostudio.tapaccounting.ui.common.BillStatsMultiSelect
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.ui.common.MultiSelectMoreTip
import com.taostudio.tapaccounting.ui.common.MultiSelectMotion
import com.taostudio.tapaccounting.ui.dialog.ElegantDatePickerSheet
import com.taostudio.tapaccounting.ui.dialog.InvestmentLotManagerDialog
import com.taostudio.tapaccounting.ui.dialog.InvestmentLotPromptDialog
import com.taostudio.tapaccounting.ui.dialog.InvestmentLotSplitDialog
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Locale
import kotlin.math.max

private data class ManageOption(
    val title: String,
    val desc: String,
    val highRisk: Boolean = false,
    val onClick: () -> Unit
)

/**
 * 资产详情页的纯函数集合：金额/退款/归属判定与文案拼装。
 * 不持有 Context、View 或 Activity，可直接做 JVM 单测。
 */
internal object AssetDetailHelpers {

    fun formatMoney(amount: Double, currency: String): String =
        BillDisplayFormatter.formatMoney(amount, currency)

    fun billMatchesQuery(bill: Bill, keyword: String): Boolean {
        val query = keyword.lowercase(Locale.ROOT)
        val amountText = String.format(Locale.getDefault(), "%.2f", bill.amount).lowercase(Locale.ROOT)
        val category = bill.categoryName.lowercase(Locale.ROOT)
        val remark = bill.remark.lowercase(Locale.ROOT)
        val account = bill.accountName.lowercase(Locale.ROOT)
        val toAccount = bill.toAccountName.lowercase(Locale.ROOT)
        val bookName = bill.bookName.lowercase(Locale.ROOT)
        val currency = bill.currency.lowercase(Locale.ROOT)
        return amountText.contains(query) ||
            category.contains(query) ||
            remark.contains(query) ||
            account.contains(query) ||
            toAccount.contains(query) ||
            bookName.contains(query) ||
            currency.contains(query)
    }

    fun stripRefundPrefix(categoryName: String): String {
        return categoryName
            .removePrefix("退款·")
            .removePrefix("退款：")
            .trim()
    }

    fun baseOriginalAmount(bill: Bill): Double {
        return if (bill.originalAmount > 0.0) {
            max(bill.originalAmount, bill.amount)
        } else {
            bill.amount
        }
    }

    fun detailOwnerAssetId(bill: Bill, assetId: Long): Long {
        return when {
            bill.subType == Bill.SUBTYPE_REFUND -> bill.accountId ?: assetId
            bill.type == Bill.TYPE_TRANSFER -> when {
                bill.accountId == assetId || bill.toAccountId == assetId -> assetId
                bill.accountId != null -> bill.accountId
                else -> bill.toAccountId ?: assetId
            }
            else -> bill.accountId ?: assetId
        }
    }

    fun refundedAmountInBillCurrency(bill: Bill): Double {
        if (bill.type != Bill.TYPE_EXPENSE || bill.subType == Bill.SUBTYPE_REFUND) return 0.0
        return (baseOriginalAmount(bill) - bill.amount).coerceAtLeast(0.0)
    }

    fun refundStatusText(bill: Bill): String? {
        val refundedAmount = refundedAmountInBillCurrency(bill)
        if (refundedAmount <= 0.0) return null
        return if (refundedAmount >= baseOriginalAmount(bill) - 1e-9) {
            "已全额退款"
        } else {
            "已退款${formatMoney(refundedAmount, bill.currency)}"
        }
    }

    fun amountInAssetCurrency(
        bill: Bill,
        ownerAssetId: Long,
        isInflow: Boolean,
        assetCurrency: String?
    ): Double {
        val targetCurrency = assetCurrency ?: bill.currency
        return when {
            bill.type == Bill.TYPE_EXPENSE && bill.accountId == ownerAssetId -> {
                val baseExpenseAmount = baseOriginalAmount(bill)
                BillAssetImpactService.convertAmountBetweenCurrencies(baseExpenseAmount, bill.currency, targetCurrency)
            }

            bill.type == Bill.TYPE_TRANSFER && isInflow && bill.toAccountId == ownerAssetId -> {
                bill.amount * bill.exchangeRate
            }

            bill.type == Bill.TYPE_TRANSFER && !isInflow && bill.accountId == ownerAssetId -> {
                val sourceAmount = BillAssetImpactService.convertAmountBetweenCurrencies(bill.amount, bill.currency, targetCurrency)
                val feeInSource = if (bill.fee > 0.0) {
                    BillAssetImpactService.convertAmountBetweenCurrencies(bill.fee, bill.currency, targetCurrency)
                } else {
                    0.0
                }
                sourceAmount + feeInSource
            }

            else -> BillAssetImpactService.convertAmountBetweenCurrencies(bill.amount, bill.currency, targetCurrency)
        }
    }

    fun amountForAssetRow(bill: Bill, ownerAssetId: Long, assetCurrency: String?): Double {
        val isInflow = when {
            bill.subType == Bill.SUBTYPE_REFUND -> true
            bill.type == Bill.TYPE_INCOME -> true
            bill.type == Bill.TYPE_TRANSFER -> bill.toAccountId == ownerAssetId && bill.accountId != ownerAssetId
            else -> false
        }
        return amountInAssetCurrency(bill, ownerAssetId, isInflow, assetCurrency)
    }

    /** 一条账单对本资产造成的（流入, 流出），资产币种；月度小计、多选合计、扣款组合计共用。 */
    fun assetFlow(bill: Bill, assetId: Long, assetCurrency: String?): Pair<Double, Double> {
        // 兼容旧数据：accountId 为空（按名关联）时视为属于当前查询到的资产，仅拦截明确属于他资产的脏数据。
        val belongsToAssetOrLegacy = bill.accountId == null || bill.accountId == assetId
        return when {
            bill.subType == Bill.SUBTYPE_REFUND ->
                if (belongsToAssetOrLegacy) {
                    amountInAssetCurrency(bill, assetId, isInflow = true, assetCurrency) to 0.0
                } else {
                    0.0 to 0.0
                }
            bill.type == Bill.TYPE_EXPENSE ->
                if (belongsToAssetOrLegacy) {
                    0.0 to amountInAssetCurrency(bill, assetId, isInflow = false, assetCurrency)
                } else {
                    0.0 to 0.0
                }
            bill.type == Bill.TYPE_INCOME ->
                if (belongsToAssetOrLegacy) {
                    amountInAssetCurrency(bill, assetId, isInflow = true, assetCurrency) to 0.0
                } else {
                    0.0 to 0.0
                }
            bill.type == Bill.TYPE_TRANSFER -> {
                val isTransferOut = bill.accountId == assetId && bill.toAccountId != assetId
                val isTransferIn = bill.toAccountId == assetId && bill.accountId != assetId
                val inflow = if (isTransferIn) amountInAssetCurrency(bill, assetId, isInflow = true, assetCurrency) else 0.0
                val outflow = if (isTransferOut) amountInAssetCurrency(bill, assetId, isInflow = false, assetCurrency) else 0.0
                inflow to outflow
            }
            else -> 0.0 to 0.0
        }
    }

    fun buildAssetDetailFormula(bill: Bill, ownerAssetId: Long): String? {
        return when {
            bill.type == Bill.TYPE_EXPENSE && bill.accountId == ownerAssetId -> {
                val refundedAmount = refundedAmountInBillCurrency(bill)
                if (refundedAmount > 0.0) {
                    "退款${formatMoney(refundedAmount, bill.currency)}，实际支出${formatMoney(bill.amount, bill.currency)}"
                } else {
                    buildCrossCurrencyDetailFormula(bill, "CNY")
                }
            }

            else -> buildCrossCurrencyDetailFormula(bill, "CNY")
        }
    }

    fun mergeBlockReason(block: PaymentGroups.MergeBlock): Int = when (block) {
        PaymentGroups.MergeBlock.TOO_FEW -> R.string.payment_merge_too_few
        PaymentGroups.MergeBlock.NOT_INCOME_EXPENSE -> R.string.payment_merge_not_income_expense
        PaymentGroups.MergeBlock.OTHER_ASSET -> R.string.payment_merge_other_asset
    }

    /**
     * 多选底部合计。流入/流出按 [assetCurrency]（资产币种，可空 → 逐条退化到账单币种）换算，
     * 展示金额统一按 [formatCurrency] 格式化成文案。
     */
    fun buildSelectionSummary(
        selected: List<Bill>,
        assetId: Long,
        assetCurrency: String?,
        formatCurrency: String,
        assemble: (count: Int, outflowText: String, inflowText: String) -> String
    ): String {
        var inflow = 0.0
        var outflow = 0.0
        selected.forEach { bill ->
            val (billInflow, billOutflow) = assetFlow(bill, assetId, assetCurrency)
            inflow += billInflow
            outflow += billOutflow
        }
        return assemble(
            selected.size,
            formatMoney(outflow, formatCurrency),
            formatMoney(inflow, formatCurrency)
        )
    }

    private fun buildCrossCurrencyDetailFormula(bill: Bill, targetCurrency: String = "CNY"): String? =
        BillDisplayFormatter.buildCrossCurrencyDetailFormula(bill, targetCurrency)
}

private fun AssetDetailActivity.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

// ---------------------------------------------------------------------------
// 溢出菜单 / 多选提示气泡
// ---------------------------------------------------------------------------

internal fun AssetDetailActivity.onMoreClicked() {
    dismissMoreTipPermanently()
    showMoreMenu()
}

internal fun AssetDetailActivity.showMoreTipIfNeeded() {
    val show = MultiSelectMoreTip.shouldShow(this)
    viewMsMoreDot.visibility = if (show) View.VISIBLE else View.GONE
    if (!show) {
        hideMoreTipPopup()
        return
    }
    MultiSelectMoreTip.onEnteredMultiSelect(this)
    btnMsMore.post {
        if (!adapter.isMultiSelectMode || isFinishing || isDestroyed) return@post
        showMoreTipPopup()
    }
}

internal fun AssetDetailActivity.showMoreTipPopup() {
    hideMoreTipPopup()
    val tip = TextView(this).apply {
        text = getString(R.string.multi_select_more_tip)
        setTextColor(Color.WHITE)
        textSize = 13f
        setBackgroundResource(R.drawable.bg_ms_more_tip)
        setPadding(dp(10), dp(7), dp(10), dp(7))
    }
    tip.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
    val popup = PopupWindow(tip, tip.measuredWidth, tip.measuredHeight, false).apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        isOutsideTouchable = false
        isTouchable = false
        elevation = dp(6).toFloat()
    }
    moreTipPopup = popup
    val xOff = (btnMsMore.width - tip.measuredWidth) / 2
    val yOff = -(btnMsMore.height + tip.measuredHeight + dp(6))
    try {
        if (btnMsMore.isAttachedToWindow) {
            popup.showAsDropDown(btnMsMore, xOff, yOff)
        }
    } catch (_: android.view.WindowManager.BadTokenException) {
        hideMoreTipPopup()
    } catch (_: IllegalStateException) {
        hideMoreTipPopup()
    }
}

internal fun AssetDetailActivity.hideMoreTipPopup() {
    moreTipPopup?.dismiss()
    moreTipPopup = null
}

internal fun AssetDetailActivity.dismissMoreTipPermanently() {
    MultiSelectMoreTip.dismiss(this)
    viewMsMoreDot.visibility = View.GONE
    hideMoreTipPopup()
}

internal fun AssetDetailActivity.dismissMoreMenu() {
    moreMenuPopup?.dismiss()
    moreMenuPopup = null
}

internal fun AssetDetailActivity.showMoreMenu() {
    dismissMoreMenu()
    hideMoreTipPopup()
    val selected = adapter.getSelectedBills()
    val themeContext = ContextThemeWrapper(this, R.style.Theme_TapAccounting)
    val content = LayoutInflater.from(themeContext).inflate(R.layout.popup_asset_ms_more, null, false)

    val groupAction = PaymentGroups.resolveAction(selected)
    val mergeBlock = if (groupAction == PaymentGroups.Action.SPLIT) {
        null
    } else {
        PaymentGroups.mergeBlock(selected, assetId)
    }
    val mergeEnabled = selected.isNotEmpty() &&
        (groupAction == PaymentGroups.Action.SPLIT || mergeBlock == null)
    val tvMergeTitle = content.findViewById<TextView>(R.id.tv_ms_merge_title)
    val tvMergeHint = content.findViewById<TextView>(R.id.tv_ms_merge_hint)
    tvMergeTitle.setText(
        if (groupAction == PaymentGroups.Action.SPLIT) R.string.payment_split else R.string.payment_merge
    )
    tvMergeHint.setText(
        when {
            groupAction == PaymentGroups.Action.SPLIT -> R.string.payment_split_hint
            mergeBlock != null -> AssetDetailHelpers.mergeBlockReason(mergeBlock)
            else -> R.string.payment_merge_hint
        }
    )
    tvMergeTitle.alpha = if (mergeEnabled) 1f else 0.45f
    tvMergeHint.alpha = if (mergeEnabled) 1f else 0.45f
    content.findViewById<View>(R.id.item_ms_merge).setOnClickListener {
        dismissMoreMenu()
        applyPaymentGroupAction()
    }

    val excludeInclude = selected.isNotEmpty() &&
        BillStatsMultiSelect.resolveAction(selected) == BillStatsMultiSelect.Action.INCLUDE
    val tvExcludeTitle = content.findViewById<TextView>(R.id.tv_ms_exclude_title)
    val tvExcludeHint = content.findViewById<TextView>(R.id.tv_ms_exclude_hint)
    tvExcludeTitle.setText(if (excludeInclude) R.string.include else R.string.exclude)
    tvExcludeHint.setText(
        when {
            selected.isEmpty() -> R.string.multi_select_pick_bills_first
            excludeInclude -> R.string.include_stats_hint
            else -> R.string.exclude_stats_hint
        }
    )
    tvExcludeTitle.alpha = if (selected.isNotEmpty()) 1f else 0.45f
    tvExcludeHint.alpha = if (selected.isNotEmpty()) 1f else 0.45f
    content.findViewById<View>(R.id.item_ms_exclude).setOnClickListener {
        dismissMoreMenu()
        if (selected.isEmpty()) {
            Toast.makeText(this, R.string.multi_select_pick_bills_first, Toast.LENGTH_SHORT).show()
            return@setOnClickListener
        }
        BillStatsMultiSelect.apply(
            context = this,
            scope = lifecycleScope,
            bills = selected
        ) {
            adapter.deselectAll()
            applyBillSearch()
        }
    }

    content.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
    val popup = PopupWindow(content, content.measuredWidth, content.measuredHeight, true).apply {
        setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        isOutsideTouchable = true
        elevation = dp(8).toFloat()
        setOnDismissListener { moreMenuPopup = null }
    }
    moreMenuPopup = popup
    val xOff = (btnMsMore.width - content.measuredWidth) / 2
    val yOff = -(btnMsMore.height + content.measuredHeight + dp(8))
    try {
        if (btnMsMore.isAttachedToWindow) {
            popup.showAsDropDown(btnMsMore, xOff, yOff)
        }
    } catch (_: android.view.WindowManager.BadTokenException) {
        dismissMoreMenu()
    } catch (_: IllegalStateException) {
        dismissMoreMenu()
    }
}

// ---------------------------------------------------------------------------
// 多选 / 付款组合
// ---------------------------------------------------------------------------

internal fun AssetDetailActivity.setupMultiSelectActions() {
    val activity = this
    btnMsCancel.setOnClickListener { adapter.clearSelection() }
    btnMsSelectAll.setOnClickListener {
        val allCount = adapter.getSelectableBills().size
        if (allCount > 0 && adapter.selectedBills.size >= allCount) {
            adapter.deselectAll()
        } else {
            adapter.selectAll()
        }
    }
    btnMsDelete.setOnClickListener {
        val targets = adapter.getSelectedBills()
        if (targets.isEmpty()) return@setOnClickListener
        BillRowAnimator.deleteThen(rvTransactions, targets.map { it.id }) {
            lifecycleScope.launch(Dispatchers.IO) {
                val rows = BillDeleteUndo.delete(db, targets) ?: return@launch
                withContext(Dispatchers.Main) {
                    // 删除完成：退出多选（底栏滑出），撤销条等底栏走完再出来。
                    adapter.clearSelection()
                    BillUndoController.showAfterSelectionExit(
                        anchor = findViewById(android.R.id.content),
                        message = getString(R.string.deleted_bills_fmt, targets.size),
                        rows = rows,
                        onRestored = {
                            // 资产详情靠 Room Flow 自动刷新，这里只需要播让位动画。
                            BillRowAnimator.restoreThen(
                                rvTransactions,
                                rows.map { it.originalBillId }
                            ) { }
                        }
                    )
                }
            }
        }
    }
    btnMsMove.setOnClickListener {
        val sourceAsset = currentAsset ?: return@setOnClickListener
        val targets = adapter.getSelectedBills()
        if (targets.isEmpty()) return@setOnClickListener
        OverlayDialogs.showGridAssetPicker(
            this,
            sourceAsset.name,
            "选择目标资产",
            allowClear = false
        ) { selectedName ->
            if (selectedName == sourceAsset.name) {
                Toast.makeText(this, "已在当前资产中", Toast.LENGTH_SHORT).show()
                return@showGridAssetPicker
            }
            lifecycleScope.launch {
                var moved: Int? = null
                var failure: Exception? = null
                try {
                    moved = withContext(Dispatchers.IO) {
                        val targetAsset = db.assetDao().getAssetByName(selectedName)
                        if (targetAsset == null) {
                            null
                        } else {
                            // 走写入漏斗：回滚旧资产余额影响、改挂资产、再应用到目标资产
                            BillMutationService.moveBillsToAsset(db, targets, sourceAsset, targetAsset)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e
                }
                adapter.clearSelection()
                val error = failure
                val movedCount = moved
                when {
                    error != null -> Toast.makeText(
                        activity,
                        error.message ?: "移动失败",
                        Toast.LENGTH_SHORT
                    ).show()

                    movedCount == null -> Toast.makeText(
                        activity,
                        R.string.asset_not_found,
                        Toast.LENGTH_SHORT
                    ).show()

                    else -> {
                        if (movedCount > 0) applyBillSearch()
                        Toast.makeText(
                            activity,
                            "已移动 $movedCount 条账单",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }
    btnMsMore.setOnClickListener { onMoreClicked() }
    updateDetailMultiSelectUi(0)
}

internal fun AssetDetailActivity.applyPaymentGroupAction() {
    val activity = this
    val targets = adapter.getSelectedBills()
    val action = PaymentGroups.resolveAction(targets)
    if (action == PaymentGroups.Action.MERGE) {
        val block = PaymentGroups.mergeBlock(targets, assetId)
        if (block != null) {
            Toast.makeText(this, AssetDetailHelpers.mergeBlockReason(block), Toast.LENGTH_SHORT).show()
            return
        }
    }
    val groupId = if (action == PaymentGroups.Action.MERGE) PaymentGroups.newGroupId() else null
    lifecycleScope.launch {
        val saved = withContext(Dispatchers.IO) {
            try {
                BillMutationService.setPaymentGroupBatch(db, targets, groupId)
                true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                false
            }
        }
        if (!saved) {
            Toast.makeText(activity, R.string.payment_group_not_owner, Toast.LENGTH_SHORT).show()
            return@launch
        }
        adapter.clearSelection()
        val message = if (groupId != null) R.string.toast_payment_merged_fmt else R.string.toast_payment_split_fmt
        Toast.makeText(activity, getString(message, targets.size), Toast.LENGTH_SHORT).show()
    }
}

private fun AssetDetailActivity.buildSelectionSummary(selected: List<Bill>): String {
    val currency = currentAsset?.currency ?: selected.firstOrNull()?.currency ?: "CNY"
    return AssetDetailHelpers.buildSelectionSummary(
        selected = selected,
        assetId = assetId,
        assetCurrency = currentAsset?.currency,
        formatCurrency = currency
    ) { count, outflowText, inflowText ->
        getString(R.string.asset_selection_summary_fmt, count, outflowText, inflowText)
    }
}

internal fun AssetDetailActivity.updateDetailMultiSelectUi(selectedCount: Int) {
    val active = adapter.isMultiSelectMode
    val becameActive = active && layoutMultiSelectActions.visibility != View.VISIBLE
    if (active) MultiSelectMotion.animateIn(layoutMultiSelectActions)
    else MultiSelectMotion.animateOut(layoutMultiSelectActions)
    val hasSelection = selectedCount > 0
    btnMsDelete.text = getString(R.string.delete_label)
    btnMsDelete.isEnabled = hasSelection
    btnMsMove.isEnabled = hasSelection
    btnMsDelete.alpha = if (hasSelection) 1f else 0.45f
    btnMsMove.alpha = if (hasSelection) 1f else 0.45f
    tvMsSummary.text = buildSelectionSummary(adapter.getSelectedBills())
    if (active) {
        hideAssetDetailFab()
        if (becameActive) {
            showMoreTipIfNeeded()
        } else {
            viewMsMoreDot.visibility =
                if (MultiSelectMoreTip.shouldShow(this)) View.VISIBLE else View.GONE
        }
    } else {
        showAssetDetailFab()
        hideMoreTipPopup()
        dismissMoreMenu()
        viewMsMoreDot.visibility = View.GONE
    }
}

// ---------------------------------------------------------------------------
// 搜索
// ---------------------------------------------------------------------------

internal fun AssetDetailActivity.toggleSearchPanel() {
    val showing = layoutSearchBar.visibility == View.VISIBLE
    if (!showing) {
        layoutSearchBar.visibility = View.VISIBLE
        updateSearchButtonState(true)
        etBillSearch.requestFocus()
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(etBillSearch, InputMethodManager.SHOW_IMPLICIT)
        return
    }

    layoutSearchBar.visibility = View.GONE
    updateSearchButtonState(false)
    etBillSearch.setText("")
    searchQuery = ""
    applyBillSearch()
    val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? InputMethodManager
    imm?.hideSoftInputFromWindow(etBillSearch.windowToken, 0)
}

internal fun AssetDetailActivity.updateSearchButtonState(active: Boolean) {
    tvBtnSearch.setColorFilter(
        ContextCompat.getColor(
            this,
            if (active) R.color.brand_primary else R.color.text_primary
        )
    )
}

internal fun AssetDetailActivity.applyBillSearch() {
    val keyword = searchQuery.trim()
    if (keyword.isEmpty()) {
        adapter.submitList(allAssetBills)
        return
    }
    adapter.submitList(allAssetBills.filter { AssetDetailHelpers.billMatchesQuery(it, keyword) })
}

// ---------------------------------------------------------------------------
// 资产头部 / 理财批次 / 管理弹窗 / 余额显示 / 新增 / 删除
// ---------------------------------------------------------------------------

internal fun AssetDetailActivity.updateAssetUI(asset: Asset) {
    tvToolbarAssetName.text = asset.name
    recomputeBalanceAfterMap()
    val balanceText = CurrencyUtils.formatAmount(asset.balance, asset.currency)
    val noteParts = mutableListOf<String>()
    if (asset.assetCategory == Asset.CATEGORY_INVESTMENT && asset.annualInterestRate != 0.0) {
        noteParts += "新批次默认年利率 ${AmountFormatHelper.formatRate(asset.annualInterestRate)}%"
    }
    if (asset.remark.isNotBlank()) noteParts += asset.remark.trim()
    creditCycleSummaryText = null

    // 收纳会临时把 includeInNetAsset 置 false；取消收纳时从 includeInNetBeforeArchive 恢复
    layoutArchivedStatus.visibility = if (asset.isArchived) View.VISIBLE else View.GONE
    tvExcludeHint.visibility = if (!asset.isArchived && !asset.includeInNetAsset) View.VISIBLE else View.GONE

    // 理财资产自动弹窗补录本金批次
    checkAndPromptInvestmentLotDraft(asset)
    loadInvestmentSummary(asset)

    // P1-6: 信用卡周期快照
    if (asset.assetCategory == Asset.CATEGORY_CREDIT_CARD) {
        val cycleService = com.taostudio.tapaccounting.logic.CreditCardCycleService()
        lifecycleScope.launch {
            val bills = withContext(Dispatchers.IO) {
                db.billDao().getBillsByAssetIdOrNameList(asset.id, asset.name)
            }
            val snapshot = cycleService.calculateSnapshot(asset, bills)
            val stmt = asset.statementDay.takeIf { it > 0 } ?: cycleService.getStatementDay(asset).takeIf { it > 0 }
            val due = asset.dueDay.takeIf { it > 0 } ?: cycleService.getDueDay(asset).takeIf { it > 0 }
            if (stmt != null || due != null || snapshot != null) {
                val summaryParts = mutableListOf<String>()
                if (stmt != null) summaryParts += getString(R.string.credit_statement_day_value, "${stmt}号")
                if (due != null) summaryParts += getString(R.string.credit_due_day_value, "${due}号")
                if (snapshot != null) {
                    summaryParts += getString(R.string.credit_due_amount_fmt, snapshot.amountDue)
                    snapshot.daysToDue?.let { summaryParts += getString(R.string.credit_days_to_due_fmt, it) }
                }
                creditCycleSummaryText = summaryParts.joinToString(" · ")
            } else {
                creditCycleSummaryText = getString(R.string.credit_cycle_not_configured)
            }
            if (snapshot != null) {
                if (snapshot.unbilledSpend > 0) {
                    noteParts += "未出账 ¥${String.format("%.0f", snapshot.unbilledSpend)}"
                }
                if (snapshot.availableLimit != null) {
                    noteParts += "剩余额度 ¥${String.format("%.0f", snapshot.availableLimit)}"
                }
            }
            val remarkText = noteParts.joinToString(" · ")
            tvAssetBalance.text = balanceText
            assetDetailRemarkText = remarkText
            if (isAdapterReady()) adapter.notifyDetailHeaderChanged()
            return@launch
        }
        return // 异步处理，提前返回
    }

    val remarkText = noteParts.joinToString(" · ")
    tvAssetBalance.text = balanceText
    assetDetailRemarkText = remarkText
    if (isAdapterReady()) adapter.notifyDetailHeaderChanged()
}

internal fun AssetDetailActivity.checkAndPromptInvestmentLotDraft(asset: Asset) {
    val activity = this
    if (hasShownInvestmentLotPrompt) return
    if (asset.assetCategory != Asset.CATEGORY_INVESTMENT || asset.balance <= 0.0) return
    hasShownInvestmentLotPrompt = true
    lifecycleScope.launch {
        val needPrompt = withContext(Dispatchers.IO) {
            val hasDraft = InvestmentLotDraftStorage.hasDraft(activity, asset.id)
            val hasOpenLots = db.investmentLotDao().getOpenLotsByAssetId(asset.id).isNotEmpty()
            hasDraft || !hasOpenLots
        }
        if (!needPrompt) return@launch
        val hasDraft = InvestmentLotDraftStorage.hasDraft(activity, asset.id)
        InvestmentLotPromptDialog.show(
            activity = activity,
            hasDraft = hasDraft,
            onGo = { openInvestmentLotEntryDialog(asset, hasDraft) }
        )
    }
}

internal fun AssetDetailActivity.openInvestmentLotEntryDialog(asset: Asset, hasDraft: Boolean) {
    val activity = this
    val initialDrafts = if (hasDraft) {
        InvestmentLotDraftStorage.load(this, asset.id)
    } else {
        emptyList()
    }
    InvestmentLotSplitDialog.show(
        activity = this,
        title = getString(R.string.investment_lot_prompt_title),
        message = getString(R.string.investment_principal_hint),
        totalAmount = asset.balance,
        currency = asset.currency,
        annualInterestRate = asset.annualInterestRate,
        initialDrafts = initialDrafts,
        onLater = { drafts ->
            InvestmentLotEntryHelper.saveDrafts(this, asset.id, drafts)
        },
        onConfirm = { lots ->
            lifecycleScope.launch(Dispatchers.IO) {
                InvestmentLotEntryHelper.persistConfirmedLots(activity, db, asset, lots)
                withContext(Dispatchers.Main) {
                    Toast.makeText(
                        activity,
                        getString(R.string.investment_lot_saved),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    )
}

internal fun AssetDetailActivity.loadInvestmentSummary(asset: Asset) {
    if (asset.assetCategory != Asset.CATEGORY_INVESTMENT) {
        investmentSummaryText = null
        if (isAdapterReady()) adapter.notifyDetailHeaderChanged()
        return
    }
    lifecycleScope.launch {
        val lots = withContext(Dispatchers.IO) {
            db.investmentLotDao().getOpenLotsByAssetId(asset.id)
        }
        val tracked = lots.sumOf { it.remainingPrincipal }
        val accruing = lots.count {
            it.status == com.taostudio.tapaccounting.data.local.entity.InvestmentLot.STATUS_ACTIVE &&
                it.annualInterestRate != 0.0
        }
        val paused = lots.count {
            it.status == com.taostudio.tapaccounting.data.local.entity.InvestmentLot.STATUS_PAUSED
        }
        investmentSummaryText = if (lots.isEmpty()) {
            getString(R.string.investment_manage_empty)
        } else {
            buildString {
                append("已跟踪 ${CurrencyUtils.formatAmount(tracked, asset.currency)} · ${lots.size} 笔批次")
                if (accruing > 0) append(" · $accruing 笔自动结息")
                if (paused > 0) append(" · $paused 笔暂停")
            }
        }
        if (isAdapterReady()) adapter.notifyDetailHeaderChanged()
    }
}

internal fun AssetDetailActivity.openInvestmentLotManager() {
    val activity = this
    val asset = currentAsset ?: return
    if (asset.assetCategory != Asset.CATEGORY_INVESTMENT) return
    lifecycleScope.launch {
        val lots = withContext(Dispatchers.IO) {
            db.investmentLotDao().getLotsByAssetId(asset.id)
        }
        InvestmentLotManagerDialog.show(
            activity = activity,
            asset = asset,
            lots = lots,
            onEdit = { lot, rate, cycle, active ->
                lifecycleScope.launch(Dispatchers.IO) {
                    InvestmentInterestService.updateLotSchedule(
                        db = db,
                        lotId = lot.id,
                        annualInterestRate = rate,
                        settlementCycle = cycle,
                        active = active
                    )
                    withContext(Dispatchers.Main) {
                        Toast.makeText(
                            activity,
                            "收益设置已更新",
                            Toast.LENGTH_SHORT
                        ).show()
                        currentAsset?.let(::loadInvestmentSummary)
                    }
                }
            },
            onAddMissing = {
                lifecycleScope.launch {
                    val latestLots = withContext(Dispatchers.IO) {
                        db.investmentLotDao().getOpenLotsByAssetId(asset.id)
                    }
                    val missing = BillAssetImpactService.roundMoneyForCurrency(
                        (asset.balance - latestLots.sumOf { it.remainingPrincipal }).coerceAtLeast(0.0),
                        asset.currency
                    )
                    if (missing <= 0.0) return@launch
                    InvestmentLotSplitDialog.show(
                        activity = activity,
                        title = getString(R.string.investment_lot_prompt_title),
                        message = "为尚未跟踪的余额补录本金批次。",
                        totalAmount = missing,
                        currency = asset.currency,
                        annualInterestRate = asset.annualInterestRate,
                        onLater = { },
                        onConfirm = { drafts ->
                            lifecycleScope.launch(Dispatchers.IO) {
                                InvestmentLotEntryHelper.persistConfirmedLots(
                                    activity,
                                    db,
                                    asset,
                                    drafts
                                )
                                withContext(Dispatchers.Main) {
                                    Toast.makeText(
                                        activity,
                                        getString(R.string.investment_lot_saved),
                                        Toast.LENGTH_SHORT
                                    ).show()
                                    loadInvestmentSummary(asset)
                                }
                            }
                        }
                    )
                }
            }
        )
    }
}

internal fun AssetDetailActivity.setCurrentAssetArchived(archived: Boolean, offerUndo: Boolean = true) {
    val asset = currentAsset ?: return
    if (asset.isArchived == archived) return
    lifecycleScope.launch {
        withContext(Dispatchers.IO) { db.assetDao().updateArchived(asset.id, archived) }
        val message = getString(
            if (archived) R.string.asset_archived_toast else R.string.asset_unarchived_toast,
            asset.name
        )
        val snackbar = Snackbar.make(rvTransactions, message, Snackbar.LENGTH_LONG)
        if (offerUndo) {
            snackbar.setAction(R.string.undo) { setCurrentAssetArchived(!archived, offerUndo = false) }
        }
        snackbar.show()
    }
}

internal fun AssetDetailActivity.showAssetManageDialog() {
    val asset = currentAsset ?: return

    val options = listOf(
        ManageOption(
            title = "编辑资产",
            desc = "修改名称、图标、余额、币种或统计设置",
            onClick = {
                val intent = Intent(this, AddAssetActivity::class.java)
                intent.putExtra("ASSET_ID", assetId)
                startActivity(intent)
            }
        ),
        if (asset.isArchived) {
            ManageOption(
                title = getString(R.string.asset_action_unarchive),
                desc = getString(R.string.asset_action_unarchive_desc),
                onClick = { confirmArchiveChange(asset, archive = false) }
            )
        } else {
            ManageOption(
                title = getString(R.string.asset_action_archive),
                desc = getString(R.string.asset_action_archive_desc),
                onClick = { confirmArchiveChange(asset, archive = true) }
            )
        },
        ManageOption(
            title = getString(R.string.asset_action_delete),
            desc = getString(R.string.asset_action_delete_desc),
            highRisk = true,
            onClick = { showDeleteConfirmDialog() }
        )
    )

    val panel = LayoutInflater.from(this).inflate(R.layout.dialog_book_delete_options, null, false)
    panel.findViewById<TextView>(R.id.tv_delete_book_title).text =
        getString(R.string.asset_manage_title, asset.name)
    panel.findViewById<TextView>(R.id.tv_delete_book_desc).text = getString(
        if (asset.isArchived) R.string.asset_manage_desc_archived else R.string.asset_manage_desc
    )
    val optionsContainer = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
    val dialog = AlertDialog.Builder(ContextThemeWrapper(this, R.style.Theme_TapAccounting))
        .setView(panel)
        .create()
    options.forEach { opt ->
        val item = LayoutInflater.from(this).inflate(R.layout.item_book_delete_option, optionsContainer, false)
        item.findViewById<TextView>(R.id.tv_delete_option_title).text = opt.title
        item.findViewById<TextView>(R.id.tv_delete_option_desc).text = opt.desc
        item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility =
            if (opt.highRisk) View.VISIBLE else View.GONE
        item.setOnClickListener {
            dialog.dismiss()
            opt.onClick()
        }
        optionsContainer.addView(item)
    }
    panel.findViewById<TextView>(R.id.btn_delete_book_cancel).setOnClickListener { dialog.dismiss() }

    OverlayDialogs.showPageCenterDialog(
        dialog,
        this,
        widthRatio = 0.86f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}

internal fun AssetDetailActivity.applyBillBalanceDisplayLocally(show: Boolean, fromTimeMillis: Long) {
    val asset = currentAsset ?: return
    currentAsset = asset.copy(
        showBillBalanceAfter = show,
        billBalanceFromTime = fromTimeMillis
    )
    if (isAdapterReady()) {
        adapter.notifyBillBalanceDisplayChanged()
    }
}

internal fun AssetDetailActivity.showBillBalanceDisplaySheet() {
    val asset = currentAsset ?: return
    val dialog = BottomSheetDialog(this)
    val view = LayoutInflater.from(this).inflate(R.layout.bottom_sheet_asset_balance_display, null)
    dialog.setContentView(view)

    val switchShow = view.findViewById<SwitchMaterial>(R.id.switch_show_bill_balance)
    val layoutFromDate = view.findViewById<View>(R.id.layout_balance_from_date)
    val tvFromDate = view.findViewById<TextView>(R.id.tv_balance_from_date)
    val tvResetCreate = view.findViewById<TextView>(R.id.tv_reset_balance_from_create)

    var showBalance = asset.showBillBalanceAfter
    var fromTime = asset.billBalanceFromTime.takeIf { it > 0L }
        ?: AssetBillBalanceDisplay.assetCreationDayStart(asset, allAssetBills, assetId, asset.name)

    fun commitDisplaySettings() {
        applyBillBalanceDisplayLocally(showBalance, fromTime)
        persistBillBalanceDisplay(showBalance, fromTime)
    }

    fun refreshUi() {
        switchShow.setOnCheckedChangeListener(null)
        switchShow.isChecked = showBalance
        switchShow.setOnCheckedChangeListener { _, checked ->
            showBalance = checked
            refreshUi()
            commitDisplaySettings()
        }
        layoutFromDate.alpha = if (showBalance) 1f else 0.45f
        layoutFromDate.isEnabled = showBalance
        tvResetCreate.isEnabled = showBalance
        tvFromDate.text = AssetBillBalanceDisplay.formatFromDateLabel(fromTime)
    }

    layoutFromDate.setOnClickListener {
        if (!showBalance) return@setOnClickListener
        ElegantDatePickerSheet.show(
            context = this,
            initialTimeMillis = fromTime,
            maxTimeMillis = System.currentTimeMillis()
        ) { selected ->
            fromTime = selected
            refreshUi()
            commitDisplaySettings()
        }
    }

    tvResetCreate.setOnClickListener {
        if (!showBalance) return@setOnClickListener
        fromTime = AssetBillBalanceDisplay.assetCreationDayStart(asset, allAssetBills, assetId, asset.name)
        refreshUi()
        commitDisplaySettings()
    }

    refreshUi()
    dialog.dismissWithAnimation = true
    dialog.setOnShowListener { shown ->
        val sheet = (shown as? BottomSheetDialog)
            ?.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)
            ?: return@setOnShowListener
        BottomSheetBehavior.from(sheet).apply {
            skipCollapsed = true
            state = BottomSheetBehavior.STATE_EXPANDED
        }
    }
    dialog.show()
}

internal fun AssetDetailActivity.persistBillBalanceDisplay(show: Boolean, fromTimeMillis: Long) {
    val asset = currentAsset ?: return
    lifecycleScope.launch(Dispatchers.IO) {
        db.assetDao().updateBillBalanceDisplay(
            assetId = asset.id,
            showBillBalanceAfter = show,
            billBalanceFromTime = fromTimeMillis
        )
    }
}

internal fun AssetDetailActivity.showAddBillForAsset() {
    val asset = currentAsset ?: return
    val prefill = JSONObject().apply {
        put("asset_name", asset.name)
    }
    AddBillEntrySheetLauncher.show(
        activity = this,
        prefillData = prefill,
        onShow = { hideAssetDetailFab() },
        onDismiss = { showAssetDetailFab() }
    )
}

internal fun AssetDetailActivity.confirmArchiveChange(asset: Asset, archive: Boolean) {
    val themeContext = ContextThemeWrapper(this, R.style.Theme_TapAccounting)
    val actionTitle = getString(
        if (archive) R.string.asset_action_archive else R.string.asset_action_unarchive
    )
    // 与编辑页「计入总资产」同义：收纳后不计入总资产、流水仍保留，可随时恢复。
    val actionMessage = getString(
        if (archive) R.string.asset_action_archive_desc else R.string.asset_action_unarchive_desc
    )
    val dialog = AlertDialog.Builder(themeContext)
        .setTitle(actionTitle)
        .setMessage(actionMessage)
        .setPositiveButton(actionTitle) { _, _ ->
            setCurrentAssetArchived(archive)
        }
        .setNegativeButton(getString(R.string.cancel), null)
        .create()
    OverlayDialogs.showPageCenterDialog(
        dialog,
        this,
        widthRatio = 0.88f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}

internal fun AssetDetailActivity.showDeleteConfirmDialog() {
    val themeContext = ContextThemeWrapper(this, R.style.Theme_TapAccounting)
    val dialog = AlertDialog.Builder(themeContext)
        .setTitle("\u5220\u9664\u8D26\u6237")
        .setMessage("\u786E\u5B9A\u5220\u9664\u8BE5\u8D26\u6237\u5417\uFF1F\u76F8\u5173\u7684\u8D26\u5355\u5C06\u5931\u53BB\u8D26\u6237\u5173\u8054\u3002")
        .setPositiveButton("\u5220\u9664") { _, _ ->
            lifecycleScope.launch {
                currentAsset?.let { assetRepository.deleteAssetWithCleanup(it) }
                finish()
            }
        }
        .setNegativeButton("\u53D6\u6D88", null)
        .create()
    OverlayDialogs.showPageCenterDialog(
        dialog,
        this,
        widthRatio = 0.88f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}
