package com.taostudio.tapaccounting.ui.main.assets

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.RecyclerView
import androidx.lifecycle.lifecycleScope
import com.bumptech.glide.Glide
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.BillColors
import com.taostudio.tapaccounting.CategoryIconHelper
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillDeleteUndo
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.BillMutationService
import com.taostudio.tapaccounting.logic.CategoryIconUrlCache
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.ui.common.BillRowAnimator
import com.taostudio.tapaccounting.ui.common.BillUndoController
import com.taostudio.tapaccounting.ui.common.MultiSelectBarSummary
import com.taostudio.tapaccounting.ui.common.MultiSelectMotion
import com.taostudio.tapaccounting.ui.common.RowModeMotion
import com.taostudio.tapaccounting.ui.common.UiMotion.applyItemPressFeedback
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import java.util.Locale
import kotlin.math.roundToInt

internal class DateStripAdapter(
    private val onClick: (DateChipItem) -> Unit
) : RecyclerView.Adapter<DateStripAdapter.VH>() {

    private var items: List<DateChipItem> = emptyList()
    private var mode: PeriodMode = PeriodMode.YEAR
    private var year: Int = 0
    private var month: Int = 0

    fun submit(items: List<DateChipItem>, mode: PeriodMode, year: Int, month: Int) {
        this.items = items
        this.mode = mode
        this.year = year
        this.month = month
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_asset_stats_date_chip, parent, false)
        return VH(view)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        val selected = when (mode) {
            PeriodMode.YEAR -> item.type == DateChipType.YEAR && item.year == year
            PeriodMode.MONTH -> item.type == DateChipType.MONTH && item.year == year && item.month == month
        }
        holder.bind(item, selected)
    }

    override fun getItemCount(): Int = items.size

    inner class VH(v: View) : RecyclerView.ViewHolder(v) {
        private val tvChip: TextView = v.findViewById(R.id.tv_date_chip)

        fun bind(item: DateChipItem, selected: Boolean) {
            tvChip.text = if (item.type == DateChipType.YEAR) {
                tvChip.context.getString(R.string.year_format, item.year)
            } else {
                tvChip.context.getString(R.string.month_format, item.month)
            }
            tvChip.background = if (selected) {
                itemView.context.getDrawable(R.drawable.bg_stats_date_capsule)
            } else {
                ColorDrawable(Color.TRANSPARENT)
            }
            tvChip.setTextColor(
                if (selected) tvChip.context.getColor(R.color.ai_accent) else tvChip.context.getColor(R.color.text_secondary)
            )
            itemView.setOnClickListener { onClick(item) }
        }
    }
}

internal class AssetStatsBillAdapter(
    private val currencyProvider: () -> String,
    private val amountProvider: (Bill) -> Double,
    private val ownerAssetIdProvider: () -> Long,
    private val scope: CoroutineScope
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private val PAYLOAD_MODE_CHANGE = "PAYLOAD_MODE_CHANGE"
    private val PAYLOAD_SELECTION_CHANGE = "PAYLOAD_SELECTION_CHANGE"
    private val PAYLOAD_HEADER_SELECTION_CHANGE = "PAYLOAD_HEADER_SELECTION_CHANGE"

    private val typeHeader = 0
    private val typeBill = 1
    private val rows = mutableListOf<Any>()
    var isMultiSelectMode: Boolean = false
    val selectedBills = mutableSetOf<Bill>()
    var onBillItemClick: ((Bill) -> Unit)? = null
    var onSelectionChanged: ((Int) -> Unit)? = null

    private fun buildIconCacheKey(categoryName: String, type: Int): String =
        CategoryIconUrlCache.key(categoryName, type)

    private fun getCachedIconUrl(key: String): String? = CategoryIconUrlCache.get(key)

    private fun putCachedIconUrl(key: String, url: String) {
        CategoryIconUrlCache.put(key, url)
    }

    fun replaceRows(list: List<Any>) {
        rows.clear()
        rows.addAll(list)
        val availableIds = rows.mapNotNull { (it as? BillRow)?.bill?.id }.toSet()
        selectedBills.removeAll { it.id !in availableIds }
        if (getSelectableBills().isEmpty()) {
            isMultiSelectMode = false
        }
        onSelectionChanged?.invoke(selectedBills.size)
        notifyDataSetChanged()
    }

    fun appendRows(list: List<Any>) {
        if (list.isEmpty()) return
        val start = rows.size
        rows.addAll(list)
        notifyItemRangeInserted(start, list.size)
    }

    fun getSelectableBills(): List<Bill> = rows.mapNotNull { (it as? BillRow)?.bill }

    fun getSelectedBills(): List<Bill> = selectedBills.toList()

    fun selectAll() {
        isMultiSelectMode = true
        selectedBills.clear()
        selectedBills.addAll(getSelectableBills())
        onSelectionChanged?.invoke(selectedBills.size)
        notifyItemRangeChanged(0, itemCount, PAYLOAD_MODE_CHANGE)
    }

    fun deselectAll() {
        isMultiSelectMode = true
        selectedBills.clear()
        onSelectionChanged?.invoke(0)
        notifyItemRangeChanged(0, itemCount, PAYLOAD_MODE_CHANGE)
    }

    fun clearSelection() {
        selectedBills.clear()
        isMultiSelectMode = false
        onSelectionChanged?.invoke(0)
        notifyItemRangeChanged(0, itemCount, PAYLOAD_MODE_CHANGE)
    }

    private fun selectableBillsForSection(headerPosition: Int): List<Bill> {
        return rows.asSequence()
            .drop(headerPosition + 1)
            .takeWhile { it !is SectionHeaderRow }
            .mapNotNull { (it as? BillRow)?.bill }
            .toList()
    }

    private fun sectionSelectionState(headerPosition: Int): Pair<Boolean, Boolean> {
        val bills = selectableBillsForSection(headerPosition)
        if (bills.isEmpty()) return false to false
        val selectedCount = bills.count { selectedBills.contains(it) }
        return (selectedCount == bills.size) to (selectedCount in 1 until bills.size)
    }

    private fun updateSectionHeaderNear(position: Int) {
        val headerPosition = (position downTo 0).firstOrNull { rows.getOrNull(it) is SectionHeaderRow } ?: return
        notifyItemChanged(headerPosition, PAYLOAD_HEADER_SELECTION_CHANGE)
    }

    private fun setSectionSelection(headerPosition: Int, checked: Boolean) {
        val bills = selectableBillsForSection(headerPosition)
        if (bills.isEmpty()) return
        if (checked) {
            selectedBills.addAll(bills)
        } else {
            selectedBills.removeAll(bills.toSet())
        }
        isMultiSelectMode = true
        onSelectionChanged?.invoke(selectedBills.size)
        val nextHeader = ((headerPosition + 1) until rows.size)
            .firstOrNull { rows[it] is SectionHeaderRow }
            ?: rows.size
        notifyItemRangeChanged(headerPosition, nextHeader - headerPosition, PAYLOAD_SELECTION_CHANGE)
    }

    override fun getItemViewType(position: Int): Int {
        return if (rows[position] is SectionHeaderRow) typeHeader else typeBill
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == typeHeader) {
            HeaderVH(
                LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_asset_stats_section_header, parent, false)
            )
        } else {
            BillVH(
                LayoutInflater.from(parent.context)
                    .inflate(R.layout.item_home_transaction, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is SectionHeaderRow -> (holder as HeaderVH).bind(row, position)
            is BillRow -> {
                // 行动画（删除折叠 / 撤销展开）靠这个 tag 定位被操作的行。
                holder.itemView.setTag(R.id.tag_bill_row_id, row.bill.id)
                (holder as BillVH).bind(row.bill, position)
            }
        }
    }

    override fun onBindViewHolder(
        holder: RecyclerView.ViewHolder,
        position: Int,
        payloads: MutableList<Any>
    ) {
        if (payloads.isNotEmpty() && holder is BillVH) {
            val row = rows.getOrNull(position) as? BillRow
            if (row != null) {
                if (payloads.contains(PAYLOAD_MODE_CHANGE)) {
                    holder.updateMode(row.bill, animate = true)
                    return
                }
                if (payloads.contains(PAYLOAD_SELECTION_CHANGE)) {
                    holder.updateSelection(row.bill)
                    return
                }
            }
        }
        if (payloads.isNotEmpty() && holder is HeaderVH) {
            if (payloads.contains(PAYLOAD_MODE_CHANGE)) {
                holder.updateMode(position, animate = true)
                return
            }
            if (payloads.contains(PAYLOAD_SELECTION_CHANGE) || payloads.contains(PAYLOAD_HEADER_SELECTION_CHANGE)) {
                holder.updateSelection(position)
                return
            }
        }
        super.onBindViewHolder(holder, position, payloads)
    }

    override fun getItemCount(): Int = rows.size

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is BillVH) {
            Glide.with(holder.ivIcon.context).clear(holder.ivIcon)
        }
    }

    /** 行按压反馈与账单页一致（按下缩 0.98 / 变暗，松手弹回）。 */
    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        if (holder is BillVH) {
            holder.itemView.applyItemPressFeedback()
        }
    }

    inner class HeaderVH(v: View) : RecyclerView.ViewHolder(v) {
        private val cbSelect = v.findViewById<CheckBox>(R.id.cb_select_section)
        /** 勾选框占位：宽度随多选 0 ↔ 占位宽 动画，勾选框本身是覆盖层、不影响行高。 */
        private val spHeaderCheck = v.findViewById<View>(R.id.sp_header_check)
        private val tvTitle = v.findViewById<TextView>(R.id.tv_section_title)
        private val tvSummary = v.findViewById<TextView>(R.id.tv_section_summary)

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || !isMultiSelectMode) return@setOnClickListener
                val (allSelected, _) = sectionSelectionState(pos)
                setSectionSelection(pos, checked = !allSelected)
            }
        }

        fun bind(item: SectionHeaderRow, position: Int) {
            val symbol = CurrencyManager.getSymbol(currencyProvider())
            tvTitle.text = item.title
            tvSummary.text = tvSummary.context.getString(R.string.income_expense_summary_fmt, symbol, String.format(Locale.getDefault(), "%.2f", item.income), String.format(Locale.getDefault(), "%.2f", item.expense))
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

    inner class BillVH(v: View) : RecyclerView.ViewHolder(v) {
        val ivIcon = v.findViewById<ImageView>(R.id.iv_bill_category_icon)
        private val tvCategory = v.findViewById<TextView>(R.id.tv_bill_category)
        private val tvDetail = v.findViewById<TextView>(R.id.tv_bill_detail)
        private val tvAmount = v.findViewById<TextView>(R.id.tv_bill_amount)
        private val tvAsset = v.findViewById<TextView>(R.id.tv_bill_asset)
        private val tvTime = v.findViewById<TextView>(R.id.tv_bill_time)
        private val iconContainer = v.findViewById<View>(R.id.layout_icon_container)
        private val cbSelect = v.findViewById<CheckBox>(R.id.cb_bill_select)

        private fun setIconSizeDp(dp: Int) {
            val px = (itemView.resources.displayMetrics.density * dp).toInt()
            ivIcon.layoutParams = ivIcon.layoutParams.apply {
                width = px
                height = px
            }
        }

        private fun setIconContainerSizeDp(widthDp: Int, heightDp: Int = 44) {
            val widthPx = (itemView.resources.displayMetrics.density * widthDp).toInt()
            val heightPx = (itemView.resources.displayMetrics.density * heightDp).toInt()
            iconContainer.layoutParams = iconContainer.layoutParams.apply {
                width = widthPx
                height = heightPx
            }
        }

        fun updateMode(bill: Bill, animate: Boolean = false) {
            RowModeMotion.apply(
                checkBox = cbSelect,
                show = isMultiSelectMode,
                animate = animate,
                isModeActive = { isMultiSelectMode }
            )
            cbSelect.isChecked = selectedBills.contains(bill)
        }

        fun updateSelection(bill: Bill) {
            cbSelect.isChecked = selectedBills.contains(bill)
        }

        fun bind(bill: Bill, position: Int) {
            val ownerAssetId = ownerAssetIdProvider()
            val isTransfer = bill.type == Bill.TYPE_TRANSFER
            val isRepayment = isTransfer && bill.subType == Bill.SUBTYPE_REPAYMENT
            val isRefund = bill.subType == Bill.SUBTYPE_REFUND
            val showCategoryIcon = Prefs.isShowBillCategoryIcon(itemView.context)
            val showFullCategory = Prefs.isShowBillFullCategory(itemView.context)
            val remarkPriority = Prefs.isBillRemarkPriority(itemView.context)
            val symbol = CurrencyManager.getSymbol(currencyProvider())
            val amount = amountProvider(bill)
            val baseCategory = BillDisplayFormatter.stripRefundPrefix(bill.categoryName)

            val hasHeaderAbove = rows.getOrNull(position - 1) is SectionHeaderRow
            val isGroupStart = position == 0 || hasHeaderAbove
            val isGroupEnd = position == rows.lastIndex || rows.getOrNull(position + 1) is SectionHeaderRow
            itemView.setBackgroundResource(
                when {
                    isGroupStart && isGroupEnd ->
                        if (hasHeaderAbove) R.drawable.bg_bill_group_bottom else R.drawable.bg_bill_group_single
                    isGroupStart ->
                        if (hasHeaderAbove) R.drawable.bg_bill_group_middle else R.drawable.bg_bill_group_top
                    isGroupEnd -> R.drawable.bg_bill_group_bottom
                    else -> R.drawable.bg_bill_group_middle
                }
            )

            updateMode(bill)
            tvTime.visibility = View.GONE

            val categoryText = when {
                isRepayment -> itemView.context.getString(R.string.repayment_label)
                isTransfer -> itemView.context.getString(R.string.transfer_label)
                else -> BillDisplayFormatter.formatCategoryByPreference(bill.categoryName, showFullCategory).ifEmpty { itemView.context.getString(R.string.uncategorized) }
            }

            val transferFlow = if (isTransfer) {
                val from = bill.accountName.trim()
                val to = bill.toAccountName.trim()
                when {
                    from == to -> from
                    bill.accountId == ownerAssetId && to.isNotEmpty() -> "转至 $to"
                    bill.toAccountId == ownerAssetId && from.isNotEmpty() -> "来自 $from"
                    from.isEmpty() -> to
                    to.isEmpty() -> from
                    else -> "$from → $to"
                }
            } else {
                bill.accountName
            }
            val (primaryText, secondaryText) = BillDisplayFormatter.resolvePrimarySecondaryText(
                categoryText = categoryText,
                remarkText = bill.remark,
                suffixText = transferFlow,
                remarkPriority = remarkPriority
            )
            tvCategory.text = primaryText
            if (secondaryText.isNotEmpty()) {
                tvDetail.text = secondaryText
                tvDetail.visibility = View.VISIBLE
            } else {
                tvDetail.visibility = View.GONE
            }

            val currencyCode = currencyProvider()
            val absFormatted = BillDisplayFormatter.formatMoney(kotlin.math.abs(amount), currencyCode)
            tvAmount.text = when {
                isRefund -> absFormatted
                bill.type == Bill.TYPE_EXPENSE -> "-$absFormatted"
                bill.type == Bill.TYPE_INCOME -> "+$absFormatted"
                amount < 0 -> "-$absFormatted"
                else -> absFormatted
            }
            tvAmount.setTextColor(
                when {
                    bill.excludeFromStats -> itemView.context.getColor(R.color.text_tertiary)
                    isRefund -> itemView.context.getColor(R.color.text_tertiary)
                    bill.type == Bill.TYPE_EXPENSE -> BillColors.expense
                    bill.type == Bill.TYPE_INCOME -> BillColors.income
                    else -> itemView.context.getColor(R.color.text_secondary)
                }
            )
            tvCategory.setTextColor(if (isRefund) itemView.context.getColor(R.color.text_secondary) else itemView.context.getColor(R.color.text_primary))
            tvDetail.setTextColor(if (isRefund) itemView.context.getColor(R.color.text_tertiary) else itemView.context.getColor(R.color.text_tertiary))
            tvAsset.setTextColor(if (isRefund) itemView.context.getColor(R.color.text_tertiary) else itemView.context.getColor(R.color.text_tertiary))

            tvAsset.text = transferFlow

            if (!showCategoryIcon) {
                iconContainer.setBackgroundColor(Color.TRANSPARENT)
                setIconContainerSizeDp(10, 44)
                ivIcon.clearColorFilter()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    ivIcon.imageTintList = null
                }
                setIconSizeDp(6)
                ivIcon.setImageResource(
                    when (bill.type) {
                        Bill.TYPE_EXPENSE -> R.drawable.bg_bill_dot_expense
                        Bill.TYPE_INCOME -> R.drawable.bg_bill_dot_income
                        else -> R.drawable.bg_bill_dot_neutral
                    }
                )
            } else {
                iconContainer.setBackgroundResource(
                    when {
                        !isRefund && bill.type == Bill.TYPE_EXPENSE -> R.drawable.bg_circle_expense_soft
                        !isRefund && bill.type == Bill.TYPE_INCOME -> R.drawable.bg_circle_income_soft
                        else -> R.drawable.bg_circle_soft
                    }
                )
                setIconContainerSizeDp(44, 44)
                setIconSizeDp(21)
                val iconTint = when {
                    isRefund -> itemView.context.getColor(R.color.text_secondary)
                    bill.type == Bill.TYPE_EXPENSE -> BillColors.expense
                    bill.type == Bill.TYPE_INCOME -> BillColors.income
                    else -> itemView.context.getColor(R.color.text_tertiary)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    ivIcon.imageTintList = null
                }
                ivIcon.setColorFilter(iconTint)
                ivIcon.setImageDrawable(null)

                val iconLookupName = if (isRefund) baseCategory else bill.categoryName
                val iconLookupType = if (isRefund) Bill.TYPE_EXPENSE else bill.type
                val iconCacheKey = buildIconCacheKey(iconLookupName, iconLookupType)
                ivIcon.tag = iconCacheKey
                // 分类换图标后由共享缓存按 revision 整表作废（见 CategoryIconUrlCache.get），这里不用再手动比对
                val cachedIconUrl = getCachedIconUrl(iconCacheKey)
                if (cachedIconUrl != null) {
                    if (cachedIconUrl.isNotEmpty()) {
                        Glide.with(itemView.context)
                            .load(cachedIconUrl)
                            .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                            .into(ivIcon)
                    } else {
                        ivIcon.setImageDrawable(null)
                    }
                } else {
                    scope.launch(Dispatchers.IO) {
                        val iconUrl = CategoryIconHelper.findCategoryIcon(itemView.context, iconLookupName, iconLookupType)
                        putCachedIconUrl(iconCacheKey, iconUrl)
                        withContext(Dispatchers.Main) {
                            if (ivIcon.tag != iconCacheKey) return@withContext
                            if (iconUrl.isNotEmpty()) {
                                Glide.with(itemView.context)
                                    .load(iconUrl)
                                    .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                                    .into(ivIcon)
                            } else {
                                ivIcon.setImageDrawable(null)
                            }
                        }
                    }
                }
            }

            itemView.setOnClickListener {
                if (isMultiSelectMode) {
                    if (selectedBills.contains(bill)) {
                        selectedBills.remove(bill)
                    } else {
                        selectedBills.add(bill)
                    }
                    val pos = adapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        notifyItemChanged(pos, PAYLOAD_SELECTION_CHANGE)
                        updateSectionHeaderNear(pos)
                    }
                    onSelectionChanged?.invoke(selectedBills.size)
                } else {
                    onBillItemClick?.invoke(bill)
                }
            }

            itemView.setOnLongClickListener {
                if (!isMultiSelectMode) {
                    isMultiSelectMode = true
                    selectedBills.clear()
                    selectedBills.add(bill)
                    notifyItemRangeChanged(0, itemCount, PAYLOAD_MODE_CHANGE)
                } else {
                    selectedBills.add(bill)
                    val pos = adapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        notifyItemChanged(pos, PAYLOAD_SELECTION_CHANGE)
                        updateSectionHeaderNear(pos)
                    }
                }
                onSelectionChanged?.invoke(selectedBills.size)
                true
            }
        }
    }
}

internal fun AssetStatsActivity.renderBillSectionsProgressively(filterKey: String, bills: List<Bill>) {
    billListProgressJob?.cancel()
    resetBillPaginationState(filterKey)
    if (bills.isEmpty()) {
        billAdapter.replaceRows(emptyList())
        return
    }
    val token = ++billRenderToken
    billListProgressJob = lifecycleScope.launch {
        val plan = when {
            bills.size >= 600 -> BillRenderPlan(
                initialBillCount = 12,
                stepBillCount = 40,
                chunkDelayMs = 92L,
                firstRenderDelayMs = ASSET_STATS_PIE_ANIM_DURATION_MS.toLong() + 180L
            )
            bills.size >= 300 -> BillRenderPlan(
                initialBillCount = 18,
                stepBillCount = 70,
                chunkDelayMs = 76L,
                firstRenderDelayMs = ASSET_STATS_PIE_ANIM_DURATION_MS.toLong() + 120L
            )
            bills.size >= 150 -> BillRenderPlan(
                initialBillCount = 16,
                stepBillCount = 48,
                chunkDelayMs = 78L,
                firstRenderDelayMs = ASSET_STATS_PIE_ANIM_DURATION_MS.toLong() + 100L
            )
            else -> BillRenderPlan(
                initialBillCount = ASSET_STATS_INITIAL_BILL_LIST_SIZE,
                stepBillCount = ASSET_STATS_BILL_LIST_STEP_SIZE,
                chunkDelayMs = 48L,
                firstRenderDelayMs = 40L
            )
        }
        val allRows = billRowsCache[filterKey] ?: withContext(Dispatchers.Default) {
            AssetStatsCalculator.buildBillRows(
                bills,
                periodMode,
                assetId,
                currentAsset?.currency,
                dfMonthKey,
                dfMonthTitle,
                dfDayTitle,
                dfWeekday
            )
        }.also { built ->
            billRowsCache[filterKey] = built
        }
        if (!isActive || token != billRenderToken) return@launch
        if (allRows.isEmpty()) {
            billAdapter.replaceRows(emptyList())
            return@launch
        }
        val chunkEnds = AssetStatsCalculator.calculateRowChunkEnds(
            rows = allRows,
            initialBillCount = plan.initialBillCount,
            stepBillCount = plan.stepBillCount
        )
        if (chunkEnds.isEmpty()) {
            billAdapter.replaceRows(allRows)
            return@launch
        }

        delay(plan.firstRenderDelayMs)
        if (!isActive || token != billRenderToken) return@launch
        val firstEnd = chunkEnds.first()
        billAdapter.replaceRows(allRows.subList(0, firstEnd).toList())
        pagedBillRows = allRows
        pagedBillChunkEnds = chunkEnds
        pagedNextChunkIndex = 1
        pagedFilterKey = filterKey
        pagedAppendInFlight = false
        // If first page does not fill one screen, eagerly append once to avoid dead-end.
        nsvContent.post { ensureBillListCanScrollOrFullyLoaded() }
    }
}

internal fun AssetStatsActivity.resetBillPaginationState(filterKey: String) {
    ++billRenderToken
    pagedBillRows = emptyList()
    pagedBillChunkEnds = emptyList()
    pagedNextChunkIndex = 0
    pagedFilterKey = filterKey
    pagedAppendInFlight = false
}

internal fun AssetStatsActivity.tryAppendNextBillChunkByScroll() {
    if (pagedBillChunkEnds.isEmpty()) return
    if (pagedNextChunkIndex >= pagedBillChunkEnds.size) return
    if (pagedAppendInFlight) return
    if (!nsvContent.canScrollVertically(1)) return
    val child = nsvContent.getChildAt(0) ?: return
    val preloadPx = (80f * resources.displayMetrics.density).roundToInt()
    val reachedBottom =
        (nsvContent.scrollY + nsvContent.height) >= (child.height - preloadPx)
    if (!reachedBottom) return
    appendNextBillChunk()
}

internal fun AssetStatsActivity.appendNextBillChunk() {
    if (pagedAppendInFlight) return
    if (pagedNextChunkIndex >= pagedBillChunkEnds.size) return
    val end = pagedBillChunkEnds[pagedNextChunkIndex]
    val start = pagedBillChunkEnds[pagedNextChunkIndex - 1]
    if (start >= end || end > pagedBillRows.size) {
        pagedNextChunkIndex = pagedBillChunkEnds.size
        return
    }
    pagedAppendInFlight = true
    billAdapter.appendRows(pagedBillRows.subList(start, end))
    pagedNextChunkIndex += 1
    pagedAppendInFlight = false
    nsvContent.post { ensureBillListCanScrollOrFullyLoaded() }
}

internal fun AssetStatsActivity.ensureBillListCanScrollOrFullyLoaded() {
    if (pagedAppendInFlight) return
    if (pagedNextChunkIndex >= pagedBillChunkEnds.size) return
    if (nsvContent.canScrollVertically(1)) return
    appendNextBillChunk()
}

internal fun AssetStatsActivity.setupMultiSelectActions() {
    val activity = this
    btnMsCancel.setOnClickListener { billAdapter.clearSelection() }
    btnMsSelectAll.setOnClickListener {
        val selectableCount = billAdapter.getSelectableBills().size
        if (selectableCount > 0 && billAdapter.selectedBills.size >= selectableCount) {
            billAdapter.deselectAll()
        } else {
            billAdapter.selectAll()
        }
    }
    btnMsDelete.setOnClickListener {
        val targets = billAdapter.getSelectedBills()
        if (targets.isEmpty()) return@setOnClickListener
        BillRowAnimator.deleteThen(rvBillList, targets.map { it.id }) {
            lifecycleScope.launch(Dispatchers.IO) {
                val rows = BillDeleteUndo.delete(db, targets) ?: return@launch
                withContext(Dispatchers.Main) {
                    // 删除完成：退出多选（底栏滑出），撤销条等底栏走完再出来。
                    billAdapter.clearSelection()
                    refreshAssetAndBillsPreservingSelection()
                    BillUndoController.showAfterSelectionExit(
                        anchor = findViewById(android.R.id.content),
                        message = getString(R.string.deleted_bills_fmt, targets.size),
                        rows = rows,
                        onRestored = {
                            BillRowAnimator.restoreThen(
                                rvBillList,
                                rows.map { it.originalBillId }
                            ) { refreshAssetAndBillsPreservingSelection() }
                        }
                    )
                }
            }
        }
    }
    btnMsMove.setOnClickListener {
        val sourceAsset = currentAsset ?: return@setOnClickListener
        val targets = billAdapter.getSelectedBills()
        if (targets.isEmpty()) return@setOnClickListener
        OverlayDialogs.showGridAssetPicker(
            this,
            sourceAsset.name,
            getString(R.string.select_target_asset),
            allowClear = false
        ) { selectedName ->
            if (selectedName == sourceAsset.name) {
                Toast.makeText(this, getString(R.string.already_in_asset), Toast.LENGTH_SHORT).show()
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
                billAdapter.clearSelection()
                val error = failure
                val movedCount = moved
                when {
                    error != null -> Toast.makeText(
                        activity,
                        error.message ?: "移动失败",
                        Toast.LENGTH_LONG
                    ).show()

                    movedCount == null -> Toast.makeText(
                        activity,
                        getString(R.string.asset_not_found),
                        Toast.LENGTH_SHORT
                    ).show()

                    else -> {
                        if (movedCount > 0) {
                            refreshAssetAndBillsPreservingSelection()
                        }
                        Toast.makeText(
                            activity,
                            getString(R.string.moved_bills_fmt, movedCount),
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            }
        }
    }
    btnMsExcludeStats.setOnClickListener {
        val targets = billAdapter.getSelectedBills()
        if (targets.isEmpty()) return@setOnClickListener
        com.taostudio.tapaccounting.ui.common.BillStatsMultiSelect.apply(
            context = this,
            scope = lifecycleScope,
            bills = targets
        ) {
            // 保留多选模式，只清空勾选，方便连续处理多批。
            billAdapter.deselectAll()
            refreshAssetAndBillsPreservingSelection()
        }
    }
    updateStatsMultiSelectUi(0)
}

internal fun AssetStatsActivity.updateStatsMultiSelectUi(selectedCount: Int) {
    val active = billAdapter.isMultiSelectMode
    if (active) MultiSelectMotion.animateIn(layoutMultiSelectActions)
    else MultiSelectMotion.animateOut(layoutMultiSelectActions)
    tvMsSummary.text = MultiSelectBarSummary.build(this, billAdapter.selectedBills.toList())
    val hasSelection = selectedCount > 0
    btnMsDelete.text = getString(R.string.delete_label)
    btnMsDelete.isEnabled = hasSelection
    btnMsMove.isEnabled = hasSelection
    com.taostudio.tapaccounting.ui.common.BillStatsMultiSelect.refreshButton(
        btnMsExcludeStats,
        billAdapter.selectedBills.toList()
    )
    btnMsDelete.alpha = if (hasSelection) 1f else 0.45f
    btnMsMove.alpha = if (hasSelection) 1f else 0.45f
}
