package com.taostudio.tapaccounting.ui.main.assets

import android.content.Context
import android.graphics.Color
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.lifecycle.lifecycleScope
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.taostudio.tapaccounting.BillColors
import com.taostudio.tapaccounting.CategoryIconHelper
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.AssetBillBalanceDisplay
import com.taostudio.tapaccounting.logic.AssetBillBalanceHistory
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.CategoryIconUrlCache
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.logic.PaymentGroups
import com.taostudio.tapaccounting.ui.common.RowModeMotion
import com.taostudio.tapaccounting.ui.common.UiMotion.applyItemPressFeedback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * 资产详情页交易列表适配器。原为 [AssetDetailActivity] 的内部类，拆出后通过
 * 只读桥接访问 Activity 状态，行结构与绑定逻辑保持逐字不变。
 */
internal class AssetDetailTransactionAdapter(
    private val activity: AssetDetailActivity
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    // --- Activity 状态桥接（只读，保持原实现体不变） ---
    private val currentAsset: Asset? get() = activity.currentAsset
    private val allAssetBills: List<Bill> get() = activity.allAssetBills
    private val assetId: Long get() = activity.assetId
    private val assetDetailRemarkText: String get() = activity.assetDetailRemarkText
    private val creditCycleSummaryText: String? get() = activity.creditCycleSummaryText
    private val investmentSummaryText: String? get() = activity.investmentSummaryText
    private val lifecycleScope: CoroutineScope get() = activity.lifecycleScope
    private val appContext: Context get() = activity.applicationContext
    private val isFinishing: Boolean get() = activity.isFinishing
    private val isDestroyed: Boolean get() = activity.isDestroyed

    private fun getString(id: Int, vararg args: Any): String = activity.getString(id, *args)

    private fun assetFlow(bill: Bill): Pair<Double, Double> =
        AssetDetailHelpers.assetFlow(bill, assetId, currentAsset?.currency)

    private fun amountForAssetRow(bill: Bill, ownerAssetId: Long): Double =
        AssetDetailHelpers.amountForAssetRow(bill, ownerAssetId, currentAsset?.currency)

    private fun refundedAmountInBillCurrency(bill: Bill): Double =
        AssetDetailHelpers.refundedAmountInBillCurrency(bill)

    private fun refundStatusText(bill: Bill): String? = AssetDetailHelpers.refundStatusText(bill)

    private fun stripRefundPrefix(categoryName: String): String =
        AssetDetailHelpers.stripRefundPrefix(categoryName)

    private fun formatMoney(amount: Double, currency: String): String =
        AssetDetailHelpers.formatMoney(amount, currency)

    private val PAYLOAD_MODE_CHANGE = "PAYLOAD_MODE_CHANGE"
    private val PAYLOAD_SELECTION_CHANGE = "PAYLOAD_SELECTION_CHANGE"
    private val PAYLOAD_BALANCE_DISPLAY_CHANGE = "PAYLOAD_BALANCE_DISPLAY_CHANGE"
    private val PAYLOAD_HEADER_SELECTION_CHANGE = "PAYLOAD_HEADER_SELECTION_CHANGE"
    private val PAYLOAD_DETAIL_HEADER_CHANGE = "PAYLOAD_DETAIL_HEADER_CHANGE"
    private val typeDetailActionHeader = 0
    private val typeMonthHeader = 1
    private val typeBillItem = 2
    private val typeGroupItem = 3
    private val expandedGroupIds = mutableSetOf<String>()
    private var lastSubmittedBills: List<Bill> = emptyList()

    private val rows = mutableListOf<Any>()
    private val monthKeyFormat = SimpleDateFormat("yyyy-MM", Locale.getDefault())
    private val monthLabelFormat = SimpleDateFormat("yyyy.MM月", Locale.getDefault())
    private val currentYearMonthLabelFormat = SimpleDateFormat("MM月", Locale.getDefault())
    private val yearFormat = SimpleDateFormat("yyyy", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("MM-dd", Locale.getDefault())
    var isMultiSelectMode: Boolean = false
    val selectedBills = mutableSetOf<Bill>()
    var onBillItemClick: ((Bill) -> Unit)? = null
    var onSelectionChanged: ((Int) -> Unit)? = null
    private var balanceAfterByBillId: Map<Long, Double> = emptyMap()

    fun setBalanceAfterByBillId(map: Map<Long, Double>) {
        if (balanceAfterByBillId == map) return
        balanceAfterByBillId = map
        notifyBillBalanceDisplayChanged()
    }

    fun notifyBillBalanceDisplayChanged() {
        if (rows.isEmpty()) return
        notifyItemRangeChanged(0, itemCount, PAYLOAD_BALANCE_DISPLAY_CHANGE)
    }

    fun notifyDetailHeaderChanged() {
        val position = rows.indexOfFirst { it is AssetDetailActivity.DetailActionHeaderRow }
        if (position >= 0) notifyItemChanged(position, PAYLOAD_DETAIL_HEADER_CHANGE)
    }

    /**
     * 预解析这一批账单的分类图标并写入共享缓存，行绑定时直接命中。
     * 与账单页、资产统计页同一做法：冷缓存期间行短暂留空，而不是「占位图→真实图标」地闪一下。
     */
    private fun preloadCategoryIconUrls(bills: List<Bill>) {
        val lookups = linkedMapOf<String, Pair<String, Int>>()
        bills.forEach { bill ->
            val isRefund = bill.subType == Bill.SUBTYPE_REFUND
            val name = if (isRefund) stripRefundPrefix(bill.categoryName) else bill.categoryName
            val type = if (isRefund) Bill.TYPE_EXPENSE else bill.type
            val key = CategoryIconUrlCache.key(name, type)
            if (!lookups.containsKey(key)) lookups[key] = name to type
        }
        if (lookups.isEmpty()) return
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                lookups.forEach { (key, lookup) ->
                    if (CategoryIconUrlCache.get(key) != null) return@forEach
                    CategoryIconUrlCache.put(
                        key,
                        CategoryIconHelper.findCategoryIcon(appContext, lookup.first, lookup.second)
                    )
                }
            }
        }
    }

    /**
     * Diff 行：`rows` 元素 + 绑定时实际用到的全部外部状态。
     * 内容比对包含：行数据（月头汇总/账单/分组）、选中与半选态、展开态（分组 ▴/▾）、
     * 余额行文案、显示签名（多选模式/资产币种/余额表版本），保证局部刷新不丢数据。
     */
    private data class AssetRow(
        val row: Any,
        val selected: Boolean,
        val partiallySelected: Boolean,
        val expanded: Boolean,
        val balanceLabel: String?,
        val displaySig: String
    )

    private data class AssetFlags(val signature: String)

    private fun currentAssetFlags(): AssetFlags {
        val sig = listOf(
            isMultiSelectMode,
            currentAsset?.currency,
            currentAsset?.name,
            balanceAfterByBillId.hashCode(),
            expandedGroupIds.hashCode()
        ).joinToString("|")
        return AssetFlags(sig)
    }

    private fun buildAssetRows(
        source: List<Any>,
        flags: AssetFlags,
        selected: Set<Bill>
    ): List<AssetRow> {
        val selectedIds = selected.mapTo(hashSetOf()) { it.id }
        return source.map { row ->
            when (row) {
                is AssetDetailActivity.BillRow -> AssetRow(
                    row = row,
                    selected = row.bill.id in selectedIds,
                    partiallySelected = false,
                    expanded = false,
                    balanceLabel = balanceLabelFor(row.bill),
                    displaySig = flags.signature
                )
                is AssetDetailActivity.GroupRow -> {
                    val allSelected = row.bills.all { it.id in selectedIds }
                    val anySelected = row.bills.any { it.id in selectedIds }
                    AssetRow(
                        row = row,
                        selected = allSelected,
                        partiallySelected = !allSelected && anySelected,
                        expanded = row.groupId in expandedGroupIds,
                        balanceLabel = groupBalanceLabelFor(row),
                        displaySig = flags.signature
                    )
                }
                is AssetDetailActivity.MonthHeaderRow -> {
                    val headerPosition = source.indexOf(row)
                    val (allSelected, partially) = if (headerPosition >= 0) {
                        sectionSelectionState(headerPosition, source, selected)
                    } else false to false
                    AssetRow(
                        row = row,
                        selected = allSelected,
                        partiallySelected = partially,
                        expanded = false,
                        balanceLabel = null,
                        displaySig = flags.signature
                    )
                }
                else -> AssetRow(
                    row = row,
                    selected = false,
                    partiallySelected = false,
                    expanded = false,
                    balanceLabel = null,
                    displaySig = flags.signature
                )
            }
        }
    }

    private inner class AssetDiffCallback(
        private val oldRows: List<AssetRow>,
        private val newRows: List<AssetRow>
    ) : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldRows.size
        override fun getNewListSize(): Int = newRows.size

        override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
            val old = oldRows[oldPos].row
            val new = newRows[newPos].row
            return when {
                old is AssetDetailActivity.DetailActionHeaderRow &&
                    new is AssetDetailActivity.DetailActionHeaderRow -> true
                old is AssetDetailActivity.MonthHeaderRow &&
                    new is AssetDetailActivity.MonthHeaderRow -> old.monthLabel == new.monthLabel
                old is AssetDetailActivity.BillRow &&
                    new is AssetDetailActivity.BillRow -> old.bill.id == new.bill.id
                old is AssetDetailActivity.GroupRow &&
                    new is AssetDetailActivity.GroupRow -> old.groupId == new.groupId
                else -> false
            }
        }

        override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
            oldRows[oldPos] == newRows[newPos]

        override fun getChangePayload(oldPos: Int, newPos: Int): Any? {
            val old = oldRows[oldPos]
            val new = newRows[newPos]
            if (old.row != new.row || old.displaySig != new.displaySig ||
                old.balanceLabel != new.balanceLabel || old.expanded != new.expanded
            ) return null
            if (old.selected != new.selected || old.partiallySelected != new.partiallySelected) {
                return PAYLOAD_SELECTION_CHANGE
            }
            return null
        }
    }

    fun submitList(newList: List<Bill>) {
        preloadCategoryIconUrls(newList)
        // Diff 基线：当前行 + 当前选中 + 当前显示签名。
        val oldRows = buildAssetRows(rows, currentAssetFlags(), selectedBills.toSet())
        val newBuilt = buildRowsFromBills(newList)
        rows.clear()
        rows.addAll(newBuilt)
        lastSubmittedBills = newList
        val availableIds = getSelectableBills().map { it.id }.toSet()
        selectedBills.removeAll { it.id !in availableIds }
        if (getSelectableBills().isEmpty()) {
            isMultiSelectMode = false
        }
        onSelectionChanged?.invoke(selectedBills.size)
        // Diff 精准下发：分组展开/折叠、月头汇总变化都走局部更新，不再整表闪烁。
        val newRows = buildAssetRows(rows, currentAssetFlags(), selectedBills.toSet())
        DiffUtil.calculateDiff(AssetDiffCallback(oldRows, newRows)).dispatchUpdatesTo(this)
    }

    private fun buildRowsFromBills(newList: List<Bill>): List<Any> {
        val built = mutableListOf<Any>()
        built.add(AssetDetailActivity.DetailActionHeaderRow)
        if (newList.isNotEmpty()) {
            val sorted = newList.sortedWith(compareByDescending<Bill> { it.time }.thenByDescending { it.id })
            val grouped = sorted.groupBy { monthKeyFormat.format(Date(it.time)) }

            grouped.forEach { (_, monthBills) ->
                var monthlyInflow = 0.0
                var monthlyOutflow = 0.0

                monthBills.forEach { bill ->
                    val (inflow, outflow) = assetFlow(bill)
                    monthlyInflow += inflow
                    monthlyOutflow += outflow
                }

                val monthLabel = formatMonthHeaderLabel(Date(monthBills.first().time))
                built.add(AssetDetailActivity.MonthHeaderRow(monthLabel, monthlyInflow, monthlyOutflow))
                PaymentGroups.arrange(monthBills).forEach { item ->
                    when (item) {
                        is PaymentGroups.Item.Single -> built.add(AssetDetailActivity.BillRow(item.bill))
                        is PaymentGroups.Item.Group -> {
                            built.add(AssetDetailActivity.GroupRow(item.groupId, item.bills))
                            if (item.groupId in expandedGroupIds) {
                                item.bills.forEach { built.add(AssetDetailActivity.BillRow(it, inGroup = true)) }
                            }
                        }
                    }
                }
            }
        }
        return built
    }

    private fun formatMonthHeaderLabel(monthDate: Date): String {
        return if (yearFormat.format(monthDate) == yearFormat.format(Date())) {
            currentYearMonthLabelFormat.format(monthDate)
        } else {
            monthLabelFormat.format(monthDate)
        }
    }

    fun getSelectableBills(): List<Bill> = billsInRows(rows)

    private fun billsInRows(source: Iterable<Any>): List<Bill> = source.flatMap { row ->
        when (row) {
            is AssetDetailActivity.BillRow -> listOf(row.bill)
            is AssetDetailActivity.GroupRow -> row.bills
            else -> emptyList()
        }
    }.distinctBy { it.id }

    private fun toggleGroupExpanded(groupId: String) {
        if (!expandedGroupIds.add(groupId)) expandedGroupIds.remove(groupId)
        submitList(lastSubmittedBills)
    }

    private fun notifySelectionChanged() {
        notifyItemRangeChanged(0, itemCount, PAYLOAD_SELECTION_CHANGE)
        onSelectionChanged?.invoke(selectedBills.size)
    }

    private fun isListItem(row: Any?): Boolean =
        row is AssetDetailActivity.BillRow || row is AssetDetailActivity.GroupRow

    private fun bindRowBackground(itemView: View, position: Int) {
        val hasMonthHeaderAbove = rows.getOrNull(position - 1) is AssetDetailActivity.MonthHeaderRow
        val isGroupStart = !isListItem(rows.getOrNull(position - 1))
        val isGroupEnd = !isListItem(rows.getOrNull(position + 1))
        itemView.setBackgroundResource(
            when {
                isGroupStart && isGroupEnd ->
                    if (hasMonthHeaderAbove) R.drawable.bg_bill_group_bottom else R.drawable.bg_bill_group_single
                isGroupStart ->
                    if (hasMonthHeaderAbove) R.drawable.bg_bill_group_middle else R.drawable.bg_bill_group_top
                isGroupEnd -> R.drawable.bg_bill_group_bottom
                else -> R.drawable.bg_bill_group_middle
            }
        )
    }

    fun getSelectedBills(): List<Bill> = selectedBills.toList()

    fun clearSelection() {
        selectedBills.clear()
        isMultiSelectMode = false
        onSelectionChanged?.invoke(0)
        notifyItemRangeChanged(0, itemCount, PAYLOAD_MODE_CHANGE)
    }

    fun deselectAll() {
        isMultiSelectMode = true
        selectedBills.clear()
        onSelectionChanged?.invoke(0)
        notifyItemRangeChanged(0, itemCount, PAYLOAD_MODE_CHANGE)
    }

    fun selectAll() {
        isMultiSelectMode = true
        selectedBills.clear()
        selectedBills.addAll(getSelectableBills())
        onSelectionChanged?.invoke(selectedBills.size)
        notifyItemRangeChanged(0, itemCount, PAYLOAD_MODE_CHANGE)
    }

    /** 与 [BillViewHolder.updateBalanceAfter] 同口径：退款状态 + 余额行文案，供 Diff 内容比对。 */
    private fun balanceLabelFor(bill: Bill): String? {
        val asset = currentAsset
        val refundStatus = refundStatusText(bill)
        val balanceLabel = if (
            asset != null && AssetBillBalanceDisplay.shouldShowBalanceForBill(
                asset,
                bill.time,
                allAssetBills,
                assetId,
                asset.name
            )
        ) {
            balanceAfterByBillId[bill.id]?.let { balanceAfter ->
                AssetBillBalanceHistory.formatBalanceAfterLabel(balanceAfter, asset.currency)
            }
        } else {
            null
        }
        val labels = listOfNotNull(refundStatus, balanceLabel)
        return labels.joinToString(" · ").ifEmpty { null }
    }

    /** 与 [GroupViewHolder.updateBalanceAfter] 同口径：组内最晚入账那条之后的余额。 */
    private fun groupBalanceLabelFor(row: AssetDetailActivity.GroupRow): String? {
        val asset = currentAsset
        val latest = row.bills.firstOrNull() ?: return null
        return if (
            asset != null && AssetBillBalanceDisplay.shouldShowBalanceForBill(
                asset,
                latest.time,
                allAssetBills,
                assetId,
                asset.name
            )
        ) {
            balanceAfterByBillId[latest.id]?.let {
                AssetBillBalanceHistory.formatBalanceAfterLabel(it, asset.currency)
            }
        } else {
            null
        }
    }

    private fun selectableBillsForSection(
        headerPosition: Int,
        source: List<Any> = rows,
        selected: Set<Bill> = selectedBills
    ): List<Bill> {
        return billsInRows(
            source.asSequence()
                .drop(headerPosition + 1)
                .takeWhile { it !is AssetDetailActivity.MonthHeaderRow }
                .asIterable()
        )
    }

    private fun sectionSelectionState(
        headerPosition: Int,
        source: List<Any> = rows,
        selected: Set<Bill> = selectedBills
    ): Pair<Boolean, Boolean> {
        val bills = selectableBillsForSection(headerPosition, source, selected)
        if (bills.isEmpty()) return false to false
        val selectedIds = selected.mapTo(hashSetOf()) { it.id }
        val selectedCount = bills.count { it.id in selectedIds }
        return (selectedCount == bills.size) to (selectedCount in 1 until bills.size)
    }

    private fun setSectionSelection(headerPosition: Int, checked: Boolean) {
        val bills = selectableBillsForSection(headerPosition)
        if (bills.isEmpty()) return
        if (checked) {
            val existingIds = selectedBills.mapTo(hashSetOf()) { it.id }
            bills.filter { it.id !in existingIds }.forEach { selectedBills.add(it) }
        } else {
            val removeIds = bills.mapTo(hashSetOf()) { it.id }
            selectedBills.removeAll { it.id in removeIds }
        }
        isMultiSelectMode = true
        onSelectionChanged?.invoke(selectedBills.size)
        val nextHeader = ((headerPosition + 1) until rows.size)
            .firstOrNull { rows[it] is AssetDetailActivity.MonthHeaderRow }
            ?: rows.size
        notifyItemRangeChanged(headerPosition, nextHeader - headerPosition, PAYLOAD_SELECTION_CHANGE)
    }

    override fun getItemViewType(position: Int): Int {
        return when (rows[position]) {
            is AssetDetailActivity.DetailActionHeaderRow -> typeDetailActionHeader
            is AssetDetailActivity.MonthHeaderRow -> typeMonthHeader
            is AssetDetailActivity.BillRow -> typeBillItem
            is AssetDetailActivity.GroupRow -> typeGroupItem
            else -> typeBillItem
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            typeDetailActionHeader -> DetailActionHeaderViewHolder(
                inflater.inflate(R.layout.item_asset_detail_actions, parent, false)
            )
            typeMonthHeader -> MonthHeaderViewHolder(
                inflater.inflate(R.layout.item_asset_month_header, parent, false)
            )
            typeGroupItem -> GroupViewHolder(inflater.inflate(R.layout.item_home_transaction, parent, false))
            else -> BillViewHolder(inflater.inflate(R.layout.item_home_transaction, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is AssetDetailActivity.DetailActionHeaderRow -> (holder as DetailActionHeaderViewHolder).bind()
            is AssetDetailActivity.MonthHeaderRow -> (holder as MonthHeaderViewHolder).bind(row, position)
            is AssetDetailActivity.BillRow -> {
                // 行动画（删除折叠 / 撤销展开）靠这个 tag 定位被操作的行。
                holder.itemView.setTag(R.id.tag_bill_row_id, row.bill.id)
                (holder as BillViewHolder).bind(row, position)
            }
            is AssetDetailActivity.GroupRow -> (holder as GroupViewHolder).bind(row, position)
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isNotEmpty() && holder is BillViewHolder) {
            val row = rows.getOrNull(position) as? AssetDetailActivity.BillRow
            if (row != null) {
                if (payloads.contains(PAYLOAD_MODE_CHANGE)) {
                    holder.updateMode(row.bill, animate = true)
                    return
                }
                if (payloads.contains(PAYLOAD_SELECTION_CHANGE)) {
                    holder.updateSelection(row.bill)
                    return
                }
                if (payloads.contains(PAYLOAD_BALANCE_DISPLAY_CHANGE)) {
                    holder.updateBalanceAfter(row.bill)
                    return
                }
            }
        }
        if (payloads.isNotEmpty() && holder is GroupViewHolder) {
            val row = rows.getOrNull(position) as? AssetDetailActivity.GroupRow
            if (row != null) {
                if (payloads.contains(PAYLOAD_MODE_CHANGE) || payloads.contains(PAYLOAD_SELECTION_CHANGE)) {
                    holder.updateMode(row, animate = true)
                    return
                }
                if (payloads.contains(PAYLOAD_BALANCE_DISPLAY_CHANGE)) {
                    holder.updateBalanceAfter(row)
                    return
                }
            }
        }
        if (payloads.isNotEmpty() && holder is MonthHeaderViewHolder) {
            if (payloads.contains(PAYLOAD_MODE_CHANGE)) {
                holder.updateMode(position, animate = true)
                return
            }
            if (payloads.contains(PAYLOAD_SELECTION_CHANGE) || payloads.contains(PAYLOAD_HEADER_SELECTION_CHANGE)) {
                holder.updateSelection(position)
                return
            }
        }
        if (payloads.isNotEmpty() && holder is DetailActionHeaderViewHolder) {
            if (payloads.contains(PAYLOAD_DETAIL_HEADER_CHANGE) || payloads.contains(PAYLOAD_MODE_CHANGE)) {
                holder.bind()
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun getItemCount(): Int = rows.size

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        if (holder is BillViewHolder) {
            holder.cancelIconLoad()
            holder.resetRowMotion()
        }
        super.onViewRecycled(holder)
    }

    /**
     * 行按压反馈与账单页一致：手指按下时整行缩到 0.98、变暗，松手弹回。
     * 只在行 attach 时挂一次监听（与 HomeAdapter 相同做法），不在 bind 里重复设置。
     */
    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is BillViewHolder || holder is GroupViewHolder) {
            holder.itemView.applyItemPressFeedback()
        }
    }

    inner class DetailActionHeaderViewHolder(v: View) : RecyclerView.ViewHolder(v) {
        private val tvCreditCycleSummary = v.findViewById<TextView>(R.id.tv_credit_cycle_summary)
        private val tvAssetRemark = v.findViewById<TextView>(R.id.tv_asset_remark)
        private val tvInvestmentSummary = v.findViewById<TextView>(R.id.tv_investment_summary)
        private val tvInvestmentManage = v.findViewById<TextView>(R.id.tv_investment_manage)

        fun bind() {
            tvCreditCycleSummary.text = creditCycleSummaryText.orEmpty()
            tvCreditCycleSummary.visibility =
                if (creditCycleSummaryText.isNullOrBlank()) View.GONE else View.VISIBLE

            tvAssetRemark.text = assetDetailRemarkText
            tvAssetRemark.visibility = if (assetDetailRemarkText.isBlank()) View.GONE else View.VISIBLE

            val isInvestment = currentAsset?.assetCategory == Asset.CATEGORY_INVESTMENT
            tvInvestmentSummary.text = investmentSummaryText.orEmpty()
            tvInvestmentSummary.visibility =
                if (isInvestment && !investmentSummaryText.isNullOrBlank()) View.VISIBLE else View.GONE
            tvInvestmentManage.visibility = if (isInvestment) View.VISIBLE else View.GONE
            tvInvestmentManage.setOnClickListener { activity.openInvestmentLotManager() }

            val hasContent = !creditCycleSummaryText.isNullOrBlank() ||
                assetDetailRemarkText.isNotBlank() || isInvestment
            val lp = itemView.layoutParams as RecyclerView.LayoutParams
            if (hasContent) {
                itemView.visibility = View.VISIBLE
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                lp.topMargin = itemView.resources.getDimensionPixelSize(R.dimen.space_8)
            } else {
                itemView.visibility = View.GONE
                lp.height = 0
                lp.topMargin = 0
            }
            itemView.layoutParams = lp
        }
    }

    inner class MonthHeaderViewHolder(v: View) : RecyclerView.ViewHolder(v) {
        private val cbSelect = v.findViewById<CheckBox>(R.id.cb_select_section)
        /** 勾选框占位：宽度随多选 0 ↔ 占位宽 动画，勾选框本身是覆盖层、不影响行高。 */
        private val spHeaderCheck = v.findViewById<View>(R.id.sp_header_check)
        private val tvMonth = v.findViewById<TextView>(R.id.tv_month_title)
        private val tvSummary = v.findViewById<TextView>(R.id.tv_month_summary)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || !isMultiSelectMode) return@setOnClickListener
                val (allSelected, _) = sectionSelectionState(pos)
                setSectionSelection(pos, checked = !allSelected)
            }
        }

        fun bind(header: AssetDetailActivity.MonthHeaderRow, position: Int) {
            val currency = currentAsset?.currency ?: "CNY"
            tvMonth.text = header.monthLabel
            tvSummary.text = "流入:${formatMoney(header.inflow, currency)}\n流出:${formatMoney(header.outflow, currency)}"
            updateMode(position)
        }

        fun updateMode(position: Int, animate: Boolean = false) {
            RowModeMotion.apply(
                checkBox = cbSelect,
                show = isMultiSelectMode,
                animate = animate,
                isModeActive = { isMultiSelectMode },
                spacer = spHeaderCheck
            )
            updateSelection(position)
        }

        fun updateSelection(position: Int) {
            val (allSelected, partiallySelected) = sectionSelectionState(position)
            cbSelect.isChecked = allSelected
            cbSelect.alpha = if (partiallySelected) 0.55f else 1f
        }
    }

    inner class BillViewHolder(v: View) : RecyclerView.ViewHolder(v) {
        private val tvCategory = v.findViewById<TextView>(R.id.tv_bill_category)
        private val tvDetail = v.findViewById<TextView>(R.id.tv_bill_detail)
        private val tvAmount = v.findViewById<TextView>(R.id.tv_bill_amount)
        private val tvAsset = v.findViewById<TextView>(R.id.tv_bill_asset)
        private val tvTime = v.findViewById<TextView>(R.id.tv_bill_time)
        private val ivIcon = v.findViewById<ImageView>(R.id.iv_bill_category_icon)
        private val iconContainer = v.findViewById<View>(R.id.layout_icon_container)
        private val cbSelect = v.findViewById<CheckBox>(R.id.cb_bill_select)
        private var iconLoadJob: Job? = null
        private var boundBillId: Long = -1L

        /** 当前 ImageView 上已经绑定的图标 URL；即将绑定的与之相同就跳过，避免重绑闪烁。 */
        private var boundIconUrl: String? = null

        fun cancelIconLoad() {
            iconLoadJob?.cancel()
            iconLoadJob = null
            boundIconUrl = null
            if (!isFinishing && !isDestroyed) {
                Glide.with(activity).clear(ivIcon)
            }
        }

        /** 切换本行分类图标；调用前已确认 URL 与当前绑定不同（相同一律不调用）。 */
        private fun applyCategoryIcon(iconUrl: String) {
            ivIcon.setImageDrawable(null)
            if (iconUrl.isNotEmpty() && !isFinishing && !isDestroyed) {
                Glide.with(activity)
                    .load(iconUrl)
                    .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                    .into(ivIcon)
            }
        }

        fun updateMode(bill: Bill, animate: Boolean = false) {
            // 与账单首页共用同一套宽度形变过渡：勾选框展开/收起时行内容平滑让位，
            // 不再依赖 DefaultItemAnimator 因行高变化而被动触发（行高固定后它不会再触发）。
            RowModeMotion.apply(
                checkBox = cbSelect,
                show = isMultiSelectMode,
                animate = animate,
                isModeActive = { isMultiSelectMode }
            )
            cbSelect.isChecked = selectedBills.any { it.id == bill.id }
        }

        fun updateSelection(bill: Bill) {
            cbSelect.isChecked = selectedBills.any { it.id == bill.id }
        }

        /** 回收时清理勾选框宽度/透明度等动画残留，避免复用给其他位置时带着半途状态。 */
        fun resetRowMotion() = RowModeMotion.reset(itemView, cbSelect)

        fun updateBalanceAfter(bill: Bill) {
            val label = balanceLabelFor(bill)
            if (label == null) {
                tvAsset.visibility = View.GONE
                return
            }
            tvAsset.text = label
            tvAsset.visibility = View.VISIBLE
        }

        fun bind(row: AssetDetailActivity.BillRow, position: Int) {
            val bill = row.bill
            boundBillId = bill.id
            // 只取消未完成的加载、不清图：命中缓存且图标没变时保持原样（重绑不闪一下）
            iconLoadJob?.cancel()
            iconLoadJob = null
            val isTransfer = bill.type == Bill.TYPE_TRANSFER
            val isRepayment = isTransfer && bill.subType == Bill.SUBTYPE_REPAYMENT
            val isRefund = bill.subType == Bill.SUBTYPE_REFUND
            val showCategoryIcon = Prefs.isShowBillCategoryIcon(itemView.context)
            val showFullCategory = Prefs.isShowBillFullCategory(itemView.context)
            val remarkPriority = Prefs.isBillRemarkPriority(itemView.context)
            val baseCategory = stripRefundPrefix(bill.categoryName)
            val displayCurrency = currentAsset?.currency ?: bill.currency
            val symbol = CurrencyManager.getSymbol(displayCurrency)
            val displayAmount = amountForAssetRow(bill, assetId)

            bindRowBackground(itemView, position)
            val density = itemView.resources.displayMetrics.density
            itemView.setPaddingRelative(
                ((if (row.inGroup) 38 else 14) * density).toInt(),
                itemView.paddingTop,
                itemView.paddingEnd,
                itemView.paddingBottom
            )
            iconContainer.setBackgroundResource(
                when {
                    !isRefund && bill.type == Bill.TYPE_EXPENSE -> R.drawable.bg_circle_expense_soft
                    !isRefund && bill.type == Bill.TYPE_INCOME -> R.drawable.bg_circle_income_soft
                    else -> R.drawable.bg_circle_soft
                }
            )
            updateMode(bill)

            val categoryText = when {
                isRepayment -> "还款"
                isTransfer -> "转账"
                else -> BillDisplayFormatter.formatCategoryByPreference(bill.categoryName, showFullCategory).ifEmpty { "未分类" }
            }
            val (primaryText, secondaryText) = BillDisplayFormatter.resolvePrimarySecondaryText(
                categoryText = categoryText,
                remarkText = bill.remark,
                suffixText = dateFormat.format(Date(bill.time)),
                remarkPriority = remarkPriority
            )
            tvCategory.text = primaryText
            tvCategory.setTextColor(if (isRefund) ContextCompat.getColor(itemView.context, R.color.text_tertiary) else ContextCompat.getColor(itemView.context, R.color.text_primary))

            val refundAmount = refundedAmountInBillCurrency(bill)
            tvAmount.text = if (!isRefund && bill.type == Bill.TYPE_EXPENSE && refundAmount > 0.0) {
                "-${BillDisplayFormatter.formatMoney(AssetBillBalanceHistory.amountAtTransactionTime(bill), bill.currency)}"
            } else {
                val amountPrefix = when {
                    isRefund -> ""
                    bill.type == Bill.TYPE_EXPENSE -> "-"
                    bill.type == Bill.TYPE_INCOME -> "+"
                    else -> ""
                }
                "$amountPrefix${formatMoney(abs(displayAmount), bill.currency)}"
            }
            tvAmount.setTextColor(
                when {
                    bill.excludeFromStats -> ContextCompat.getColor(itemView.context, R.color.text_tertiary)
                    isRefund -> ContextCompat.getColor(itemView.context, R.color.text_tertiary)
                    bill.type == Bill.TYPE_EXPENSE -> BillColors.expense
                    bill.type == Bill.TYPE_INCOME -> BillColors.income
                    else -> ContextCompat.getColor(itemView.context, R.color.text_secondary)
                }
            )

            tvTime.visibility = View.GONE
            tvDetail.text = secondaryText.ifBlank { dateFormat.format(Date(bill.time)) }
            tvDetail.visibility = View.VISIBLE
            tvDetail.setTextColor(if (isRefund) ContextCompat.getColor(itemView.context, R.color.text_tertiary) else ContextCompat.getColor(itemView.context, R.color.text_secondary))
            tvAsset.setTextColor(if (isRefund) ContextCompat.getColor(itemView.context, R.color.text_tertiary) else ContextCompat.getColor(itemView.context, R.color.text_secondary))

            updateBalanceAfter(bill)

            if (!showCategoryIcon) {
                iconContainer.setBackgroundColor(Color.TRANSPARENT)
                iconContainer.layoutParams = iconContainer.layoutParams.apply {
                    val widthPx = (itemView.resources.displayMetrics.density * 10).toInt()
                    val heightPx = (itemView.resources.displayMetrics.density * 44).toInt()
                    width = widthPx
                    height = heightPx
                }
                ivIcon.clearColorFilter()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    ivIcon.imageTintList = null
                }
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
                // 点模式与图标模式互切时强制重载
                boundIconUrl = null
            } else {
                iconContainer.layoutParams = iconContainer.layoutParams.apply {
                    val widthPx = (itemView.resources.displayMetrics.density * 44).toInt()
                    val heightPx = (itemView.resources.displayMetrics.density * 44).toInt()
                    width = widthPx
                    height = heightPx
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    ivIcon.imageTintList = null
                }
                val iconTint = when {
                    isRefund -> ContextCompat.getColor(itemView.context, R.color.text_tertiary)
                    bill.type == Bill.TYPE_EXPENSE -> BillColors.expense
                    bill.type == Bill.TYPE_INCOME -> BillColors.income
                    else -> ContextCompat.getColor(itemView.context, R.color.text_tertiary)
                }
                ivIcon.setColorFilter(iconTint)
                ivIcon.layoutParams = ivIcon.layoutParams.apply {
                    val px = (ivIcon.resources.displayMetrics.density * 21).toInt()
                    width = px
                    height = px
                }

                val iconName = if (isRefund) baseCategory else bill.categoryName
                val iconType = if (isRefund) Bill.TYPE_EXPENSE else bill.type
                val iconCacheKey = CategoryIconUrlCache.key(iconName, iconType)
                val cachedIconUrl = CategoryIconUrlCache.get(iconCacheKey)
                if (cachedIconUrl != null) {
                    // 命中缓存：与当前已绑定一致就完全不碰 ImageView（二次提交、切多选等重绑不闪）
                    if (cachedIconUrl != boundIconUrl) {
                        boundIconUrl = cachedIconUrl
                        applyCategoryIcon(cachedIconUrl)
                    }
                } else {
                    // 冷缓存：先留空等真实图标（不用启动图占位），解析完成后写进共享缓存
                    boundIconUrl = null
                    ivIcon.setImageDrawable(null)
                    iconLoadJob = lifecycleScope.launch {
                        val iconUrl = withContext(Dispatchers.IO) {
                            CategoryIconHelper.findCategoryIcon(appContext, iconName, iconType)
                        }
                        CategoryIconUrlCache.put(iconCacheKey, iconUrl)
                        if (
                            boundBillId == bill.id &&
                            bindingAdapterPosition != RecyclerView.NO_POSITION &&
                            !isFinishing &&
                            !isDestroyed
                        ) {
                            boundIconUrl = iconUrl
                            applyCategoryIcon(iconUrl)
                        }
                    }
                }
            }

            itemView.setOnClickListener {
                if (isMultiSelectMode) {
                    val existing = selectedBills.firstOrNull { it.id == bill.id }
                    if (existing != null) {
                        selectedBills.remove(existing)
                    } else {
                        selectedBills.add(bill)
                    }
                    notifySelectionChanged()
                } else {
                    onBillItemClick?.invoke(bill)
                }
            }
            itemView.setOnLongClickListener {
                enterOrExtendSelection(listOf(bill))
                true
            }
        }
    }

    private fun enterOrExtendSelection(bills: List<Bill>) {
        if (!isMultiSelectMode) {
            isMultiSelectMode = true
            selectedBills.clear()
            selectedBills.addAll(bills)
            notifyItemRangeChanged(0, itemCount, PAYLOAD_MODE_CHANGE)
            onSelectionChanged?.invoke(selectedBills.size)
        } else {
            val existingIds = selectedBills.mapTo(hashSetOf()) { it.id }
            bills.filter { it.id !in existingIds }.forEach { selectedBills.add(it) }
            notifySelectionChanged()
        }
    }

    inner class GroupViewHolder(v: View) : RecyclerView.ViewHolder(v) {
        private val tvCategory = v.findViewById<TextView>(R.id.tv_bill_category)
        private val tvDetail = v.findViewById<TextView>(R.id.tv_bill_detail)
        private val tvAmount = v.findViewById<TextView>(R.id.tv_bill_amount)
        private val tvAsset = v.findViewById<TextView>(R.id.tv_bill_asset)
        private val ivIcon = v.findViewById<ImageView>(R.id.iv_bill_category_icon)
        private val iconContainer = v.findViewById<View>(R.id.layout_icon_container)
        private val cbSelect = v.findViewById<CheckBox>(R.id.cb_bill_select)

        fun updateMode(row: AssetDetailActivity.GroupRow, animate: Boolean = false) {
            RowModeMotion.apply(
                checkBox = cbSelect,
                show = isMultiSelectMode,
                animate = animate,
                isModeActive = { isMultiSelectMode }
            )
            val selectedIds = selectedBills.mapTo(hashSetOf()) { it.id }
            cbSelect.isChecked = row.bills.all { it.id in selectedIds }
        }

        /** 对账看的是这一笔扣款后的余额，即组内最晚入账那一条之后的余额。 */
        fun updateBalanceAfter(row: AssetDetailActivity.GroupRow) {
            val label = groupBalanceLabelFor(row)
            tvAsset.text = label.orEmpty()
            tvAsset.visibility = if (label == null) View.GONE else View.VISIBLE
        }

        fun bind(row: AssetDetailActivity.GroupRow, position: Int) {
            bindRowBackground(itemView, position)
            val density = itemView.resources.displayMetrics.density
            itemView.setPaddingRelative(
                (14 * density).toInt(),
                itemView.paddingTop,
                itemView.paddingEnd,
                itemView.paddingBottom
            )
            var inflow = 0.0
            var outflow = 0.0
            row.bills.forEach { bill ->
                val (billInflow, billOutflow) = assetFlow(bill)
                inflow += billInflow
                outflow += billOutflow
            }
            val net = inflow - outflow
            val isOutflow = net < 0
            val currency = currentAsset?.currency ?: row.bills.first().currency
            tvAmount.text = (if (isOutflow) "-" else "+") +
                formatMoney(abs(net), currency)
            tvAmount.setTextColor(if (isOutflow) BillColors.expense else BillColors.income)

            val categories = row.bills
                .map { BillDisplayFormatter.formatCategoryByPreference(it.categoryName, false) }
                .filter { it.isNotBlank() }
                .distinct()
            tvCategory.text = categories.take(3).joinToString("、") + if (categories.size > 3) "等" else ""
            tvCategory.setTextColor(ContextCompat.getColor(itemView.context, R.color.text_primary))

            val expanded = row.groupId in expandedGroupIds
            tvDetail.text = getString(
                R.string.payment_group_detail_fmt,
                row.bills.size,
                dateFormat.format(Date(row.bills.first().time))
            ) + if (expanded) " ▴" else " ▾"
            tvDetail.visibility = View.VISIBLE

            iconContainer.setBackgroundResource(
                if (isOutflow) R.drawable.bg_circle_expense_soft else R.drawable.bg_circle_income_soft
            )
            iconContainer.layoutParams = iconContainer.layoutParams.apply {
                width = (44 * density).toInt()
                height = (44 * density).toInt()
            }
            ivIcon.layoutParams = ivIcon.layoutParams.apply {
                width = (21 * density).toInt()
                height = (21 * density).toInt()
            }
            ivIcon.setImageResource(R.drawable.ic_insight_receipt)
            ivIcon.setColorFilter(if (isOutflow) BillColors.expense else BillColors.income)

            updateMode(row)
            updateBalanceAfter(row)

            itemView.setOnClickListener {
                if (isMultiSelectMode) {
                    val selectedIds = selectedBills.mapTo(hashSetOf()) { it.id }
                    if (row.bills.all { it.id in selectedIds }) {
                        selectedBills.removeAll { it.id in row.bills.mapTo(hashSetOf()) { b -> b.id } }
                    } else {
                        val existing = selectedBills.mapTo(hashSetOf()) { it.id }
                        row.bills.filter { it.id !in existing }.forEach { selectedBills.add(it) }
                    }
                    notifySelectionChanged()
                } else {
                    toggleGroupExpanded(row.groupId)
                }
            }
            itemView.setOnLongClickListener {
                enterOrExtendSelection(row.bills)
                true
            }
        }
    }
}
