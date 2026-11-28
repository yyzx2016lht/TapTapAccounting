package com.taostudio.tapaccounting.ui.main.home

import com.taostudio.tapaccounting.BillColors
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.text.SpannableStringBuilder
import android.os.Build
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.CategoryIconHelper
import com.taostudio.tapaccounting.CategoryIcons
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.TapApplication
import com.taostudio.tapaccounting.TextIconRenderer
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.CategoryIconPalette
import com.taostudio.tapaccounting.logic.CategoryIconUrlCache
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.BillStatsContribution
import com.taostudio.tapaccounting.logic.CurrencyManager
import com.taostudio.tapaccounting.ui.common.RowModeMotion
import com.taostudio.tapaccounting.viewscope.SharedBookMemberContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class HomeAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    data class DisplayBill(
        val bill: Bill,
        val isDeprecated: Boolean = false
    )

    // 图标查询放在 IO 线程，避免主线程阻塞。
    private val adapterScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    // 列表分组构建放 Default 线程，提交走 DiffUtil 精准刷新（身份/内容/分组边/选中态全比对），
    // 不再整表 notifyDataSetChanged。itemAnimator 为空 + payload 局部更新，多选/模式切换不闪。
    private val buildScope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private var submitJob: Job? = null
    private var submitGeneration: Long = 0L
    private val itemTimeFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    /** 列表数据已落到 Adapter 后回调（账本切换 reveal / 首次 stagger）。 */
    var onListDispatched: (() -> Unit)? = null
    /** 搜索页关键词高亮（空字符串不生效）。 */
    var highlightKeyword: String = ""

    companion object {
        const val TYPE_CHART = 2
        const val TYPE_EMPTY = 3
        const val TYPE_HEADER = 0
        const val TYPE_ITEM = 1
        const val PAYLOAD_MODE_CHANGE = "PAYLOAD_MODE_CHANGE"
        const val PAYLOAD_SELECTION_CHANGE = "PAYLOAD_SELECTION_CHANGE"
        const val PAYLOAD_HEADER_SELECTION_CHANGE = "PAYLOAD_HEADER_SELECTION_CHANGE"
        private const val COLOR_TEXT_REFUND = "#8E98A3"
        private const val COLOR_TEXT_DETAIL_REFUND = "#A1A8AF"
        private const val COLOR_TEXT_NORMAL = "#333333"
        private const val COLOR_TEXT_DETAIL_NORMAL = "#999999"
        private const val COLOR_AMOUNT_REFUND = "#9AA1AA"
        private const val COLOR_AMOUNT_OTHER = "#757575"
        private const val COLOR_ICON_OTHER = "#9E9E9E"
    }

    private val textColorRefund = Color.parseColor(COLOR_TEXT_REFUND)
    private val textColorDetailRefund = Color.parseColor(COLOR_TEXT_DETAIL_REFUND)
    private val textColorNormal = Color.parseColor(COLOR_TEXT_NORMAL)
    private val textColorDetailNormal = Color.parseColor(COLOR_TEXT_DETAIL_NORMAL)
    private val amountColorExpense = BillColors.expense
    private val amountColorIncome = BillColors.income
    private val amountColorRefund = Color.parseColor(COLOR_AMOUNT_REFUND)
    private val amountColorOther = Color.parseColor(COLOR_AMOUNT_OTHER)
    private val iconColorOther = Color.parseColor(COLOR_ICON_OTHER)

    enum class GroupMode { DAY, MONTH, NONE }

    sealed class ListItem {
        // 用于承载首页图表占位项。
        object Chart : ListItem()

        // 空账单提示紧跟趋势卡展示。
        object Empty : ListItem()

        data class Header(
            val dateStr: String,
            val weekdayStr: String,
            val income: Double,
            val expense: Double,
            val rawDateKey: String
        ) : ListItem()

        data class Item(val displayBill: DisplayBill) : ListItem()
    }

    val items = mutableListOf<ListItem>()
    private val rawBills = mutableListOf<DisplayBill>()

    // 外部注入的图表视图，作为列表的第 0 项展示。
    var chartView: android.view.View? = null
    var emptyView: android.view.View? = null
    // 控制是否在列表顶部显示图表项。
    var showChart: Boolean = false
    var showEmptyState: Boolean = false
    /** 搜索页分组模式：按天 / 按月 / 不分组（不分组时只出账单行）。 */
    var groupMode: GroupMode = GroupMode.DAY
    /** false = 按时间升序（钱迹汇总右上角排序钮切换）。 */
    var sortDescending: Boolean = true
    private var lastSubmittedShowChart: Boolean = false
    private var lastSubmittedShowEmptyState: Boolean = false
    private var lastSubmittedGroupMode: GroupMode = GroupMode.DAY
    private var lastSubmittedSortDescending: Boolean = true
    private var lastSubmittedDisplaySettingsKey: String = ""
    private var attachedRecyclerView: RecyclerView? = null
    private val displayPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_CATEGORY_ICON_COLOR_MODE ||
            key == "bill_show_category_icon_v1" ||
            key == "bill_show_full_category_v1" ||
            key == "bill_remark_priority_v1"
        ) {
            attachedRecyclerView?.post {
                if (attachedRecyclerView != null) {
                    // 显示偏好变了：行内容（图标显隐/配色/备注优先级）全变，无结构变化，
                    // 用无 payload 的 range 重绑（ViewHolder 复用，不闪）。
                    notifyItemRangeChanged(0, itemCount)
                }
            }
        }
    }

    var isMultiSelectMode: Boolean = false
    val selectedBills = mutableSetOf<Bill>()

    var onBillItemClick: ((Bill) -> Unit)? = null
    var onSelectionChanged: ((Int) -> Unit)? = null
    var detailSuffixProvider: ((Bill) -> String?)? = null
    private var memberContexts: Map<String, SharedBookMemberContext> = emptyMap()
    private var showMemberLabels: Boolean = true
    private var showBookNamesWithMembers: Boolean = false

    fun setViewContext(
        contextsByBookName: Map<String, SharedBookMemberContext>,
        showMembers: Boolean,
        showBookNames: Boolean
    ) {
        val normalized = contextsByBookName.mapKeys { BookAccountManager.normalizeBookName(it.key) }
        if (
            memberContexts == normalized &&
            showMemberLabels == showMembers &&
            showBookNamesWithMembers == showBookNames
        ) return
        memberContexts = normalized
        showMemberLabels = showMembers
        showBookNamesWithMembers = showBookNames
        notifyItemRangeChanged(0, itemCount)
    }
    private fun isRefundBill(bill: Bill): Boolean = bill.subType == Bill.SUBTYPE_REFUND

    /** 共享账本里别人创建的账单不可编辑/删除，也不可多选。 */
    fun isOwnedByLocal(bill: Bill): Boolean = isOwnedByLocal(bill, memberContexts)

    private fun isOwnedByLocal(bill: Bill, members: Map<String, SharedBookMemberContext>): Boolean {
        if (!bill.isShared) return true
        val ctx = members[BookAccountManager.normalizeBookName(bill.bookName)] ?: return true
        return bill.memberId != null && bill.memberId == ctx.localMemberId
    }

    private fun isSelectable(bill: Bill, isDeprecated: Boolean): Boolean =
        !isDeprecated && isOwnedByLocal(bill)

    private fun isSelectable(bill: Bill, isDeprecated: Boolean, members: Map<String, SharedBookMemberContext>): Boolean =
        !isDeprecated && isOwnedByLocal(bill, members)

    private fun refundAmountOfExpenseBill(bill: Bill): Double {
        return BillDisplayFormatter.refundAmountOfExpenseBill(bill)
    }

    private fun stripRefundPrefix(categoryName: String): String {
        return BillDisplayFormatter.stripRefundPrefix(categoryName)
    }

    private fun buildIconCacheKey(categoryName: String, type: Int): String =
        CategoryIconUrlCache.key(categoryName, type)

    private fun getCachedIconUrl(key: String): String? = CategoryIconUrlCache.get(key)

    private fun putCachedIconUrl(key: String, url: String) {
        CategoryIconUrlCache.put(key, url)
    }

    /**
     * 预热「分类名+类型 → 图标 URL」缓存。
     *
     * 绑定阶段命中缓存后只需要发一次 Glide 请求；不预热的话，刚进入列表时
     * 每行都要先异步查库解析再加载，整列图标会有一段可见的加载空窗。
     * 解析规则与 [ItemViewHolder.bind] 一致（含共享账单的快照兜底）。
     */
    private fun preloadIconUrls(bills: List<DisplayBill>) {
        if (bills.isEmpty()) return
        adapterScope.launch {
            val revision = CategoryIcons.revision
            val seen = mutableSetOf<String>()
            for (displayBill in bills) {
                if (revision != CategoryIcons.revision) return@launch  // 预热期间分类变了：结果已过期
                val bill = displayBill.bill
                val isRefund = isRefundBill(bill)
                val lookupName = if (isRefund) stripRefundPrefix(bill.categoryName) else bill.categoryName
                val lookupType = if (isRefund) Bill.TYPE_EXPENSE else bill.type
                val key = buildIconCacheKey(lookupName, lookupType)
                if (!seen.add(key)) continue
                if (getCachedIconUrl(key) != null) continue
                var iconUrl = CategoryIconHelper.findCategoryIcon(TapApplication.app(), lookupName, lookupType)
                val snapshot = bill.cateIcon
                if (!snapshot.isNullOrBlank() &&
                    !CategoryIcons.isAutoAssigned(snapshot) &&
                    (iconUrl.isEmpty() || TextIconRenderer.isTextIcon(iconUrl))
                ) {
                    iconUrl = snapshot
                }
                putCachedIconUrl(key, iconUrl)
            }
        }
    }

    /**
     * Diff 行：`ListItem` + 绑定时实际用到的全部外部状态。
     * 内容比对包含：账单/分组头数据、选中与半选态、分组背景边（邻居变化时必须重绑）、
     * 显示签名（图标模式/备注优先级/关键词/成员显隐/图标 revision）。
     */
    private data class HomeRow(
        val item: ListItem,
        val selected: Boolean,
        val partiallySelected: Boolean,
        val groupStart: Boolean,
        val groupEnd: Boolean,
        val headerAbove: Boolean,
        val displaySig: String
    )

    private data class HomeFlags(val signature: String)

    private fun currentFlags(displaySettingsKey: String): HomeFlags {
        val sig = listOf(
            isMultiSelectMode,
            displaySettingsKey,
            highlightKeyword,
            CategoryIcons.revision,
            showMemberLabels,
            showBookNamesWithMembers,
            memberContexts.hashCode()
        ).joinToString("|")
        return HomeFlags(sig)
    }

    private fun buildRows(
        source: List<ListItem>,
        flags: HomeFlags,
        selected: Set<Bill>,
        members: Map<String, SharedBookMemberContext>? = null
    ): List<HomeRow> {
        val selectedIds = selected.mapTo(hashSetOf()) { it.id }
        val membersSnapshot = members ?: memberContexts
        return source.mapIndexed { index, item ->
            // 与 ItemViewHolder.bind 里的背景判定一字对齐，邻居增删时边行自动重绑。
            val hasHeaderAbove = source.getOrNull(index - 1) is ListItem.Header
            val groupStart = index == 0 || hasHeaderAbove
            val groupEnd = index == source.lastIndex || source.getOrNull(index + 1) is ListItem.Header
            when (item) {
                is ListItem.Item -> HomeRow(
                    item = item,
                    selected = item.displayBill.bill.id in selectedIds,
                    partiallySelected = false,
                    groupStart = groupStart,
                    groupEnd = groupEnd,
                    headerAbove = hasHeaderAbove,
                    displaySig = flags.signature
                )
                is ListItem.Header -> {
                    val (allSelected, partially) = headerSelectionState(index, source, selected, membersSnapshot)
                    HomeRow(
                        item = item,
                        selected = allSelected,
                        partiallySelected = partially,
                        groupStart = groupStart,
                        groupEnd = groupEnd,
                        headerAbove = hasHeaderAbove,
                        displaySig = flags.signature
                    )
                }
                else -> HomeRow(
                    item = item,
                    selected = false,
                    partiallySelected = false,
                    groupStart = groupStart,
                    groupEnd = groupEnd,
                    headerAbove = hasHeaderAbove,
                    displaySig = flags.signature
                )
            }
        }
    }

    private class HomeDiffCallback(
        private val oldRows: List<HomeRow>,
        private val newRows: List<HomeRow>
    ) : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldRows.size
        override fun getNewListSize(): Int = newRows.size

        override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean {
            val old = oldRows[oldPos].item
            val new = newRows[newPos].item
            return when {
                old is ListItem.Chart && new is ListItem.Chart -> true
                old is ListItem.Empty && new is ListItem.Empty -> true
                old is ListItem.Header && new is ListItem.Header -> old.rawDateKey == new.rawDateKey
                old is ListItem.Item && new is ListItem.Item ->
                    old.displayBill.bill.id == new.displayBill.bill.id &&
                        old.displayBill.isDeprecated == new.displayBill.isDeprecated
                else -> false
            }
        }

        override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
            oldRows[oldPos] == newRows[newPos]

        override fun getChangePayload(oldPos: Int, newPos: Int): Any? {
            val old = oldRows[oldPos]
            val new = newRows[newPos]
            if (old.item != new.item || old.displaySig != new.displaySig) return null
            if (old.selected != new.selected || old.partiallySelected != new.partiallySelected) {
                return if (new.item is ListItem.Header) PAYLOAD_HEADER_SELECTION_CHANGE
                else PAYLOAD_SELECTION_CHANGE
            }
            // 分组边变化（邻居增删）必须全量重绑这一行，取不到 payload。
            if (old.groupStart != new.groupStart || old.groupEnd != new.groupEnd ||
                old.headerAbove != new.headerAbove
            ) return null
            return null
        }
    }

    fun submitList(newBills: List<Bill>, deprecatedBills: List<Bill> = emptyList()) {
        val activeIds = newBills.map { it.id }.toSet()
        val combinedBills = buildList {
            addAll(newBills.map { DisplayBill(it, isDeprecated = false) })
            addAll(
                deprecatedBills
                    .filter { it.id !in activeIds }
                    .map { DisplayBill(it, isDeprecated = true) }
            )
        }.let { list ->
            if (sortDescending) list.sortedByDescending { it.bill.time }
            else list.sortedBy { it.bill.time }
        }
        val displaySettingsKey = currentDisplaySettingsKey(TapApplication.app())
        // 数据和展示状态都没变时，直接跳过，避免无效刷新。
        if (rawBills == combinedBills &&
            lastSubmittedShowChart == showChart &&
            lastSubmittedShowEmptyState == showEmptyState &&
            lastSubmittedGroupMode == groupMode &&
            lastSubmittedSortDescending == sortDescending &&
            lastSubmittedDisplaySettingsKey == displaySettingsKey
        ) {
            Log.d("HomePerf", "submitList: skip (list unchanged)")
            onListDispatched?.invoke()
            return
        }

        // 预热图标缓存：绑定阶段直接命中，避免刚进入时整列图标逐个异步解析
        preloadIconUrls(combinedBills)

        submitJob?.cancel()
        val generation = ++submitGeneration
        // 固定当前提交的图表开关，避免异步阶段读取到后续变化。
        val includeChart = showChart
        val includeEmptyState = showEmptyState
        // Diff 基线在主线程快照：当前列表 + 当前选中 + 当前显示签名 + 成员上下文。
        // 选中与成员必须在主线程一次性拷贝，后台只用不可变快照，避免与点击/多选并发读写。
        val selectedSnapshot = selectedBills.toSet()
        val membersSnapshot = memberContexts
        val oldRows = buildRows(items, currentFlags(displaySettingsKey), selectedSnapshot, membersSnapshot)
        val submitFlags = currentFlags(displaySettingsKey)

        submitJob = buildScope.launch {
            val newItems = buildHomeListItems(
                combinedBills = combinedBills,
                includeChart = includeChart,
                includeEmptyState = includeEmptyState
            )
            // 选中剪枝先算好再进 Diff：被删账单的选中态变化随结构变更一起下发，按 id 判等避免对象刷新掉勾。
            val combinedIds = combinedBills.asSequence()
                .filter { !it.isDeprecated }
                .mapTo(hashSetOf()) { it.bill.id }
            val prunedSelected = selectedSnapshot.filter { it.id in combinedIds }.toSet()
            val newRows = buildRows(newItems, submitFlags, prunedSelected, membersSnapshot)
            // 大列表的比对放后台算，主线程只做 dispatch，避免掉帧。
            val diffResult = DiffUtil.calculateDiff(HomeDiffCallback(oldRows, newRows))

            // Diff 精准下发：插入/删除/移动走动画，内容变化走重绑；
            // itemAnimator 为空 + BillRowAnimator 的 FLIP 只依赖布局监听，两者都兼容。
            withContext(Dispatchers.Main) {
                if (generation != submitGeneration) {
                    Log.d("HomePerf", "submitList: drop stale generation=$generation latest=$submitGeneration")
                    return@withContext
                }
                val t0 = System.currentTimeMillis()
                rawBills.clear()
                rawBills.addAll(combinedBills)
                lastSubmittedShowChart = includeChart
                lastSubmittedShowEmptyState = includeEmptyState
                lastSubmittedGroupMode = groupMode
                lastSubmittedSortDescending = sortDescending
                lastSubmittedDisplaySettingsKey = displaySettingsKey
                items.clear()
                items.addAll(newItems)

                selectedBills.clear()
                selectedBills.addAll(prunedSelected)

                diffResult.dispatchUpdatesTo(this@HomeAdapter)
                Log.d(
                    "HomePerf",
                    "dispatchUpdates: oldSize=${oldRows.size} newSize=${newItems.size}  [${System.currentTimeMillis() - t0}ms on main]"
                )
                onListDispatched?.invoke()
            }
        }
    }

    private fun buildHomeListItems(
        combinedBills: List<DisplayBill>,
        includeChart: Boolean,
        includeEmptyState: Boolean
    ): List<ListItem> {
        val isMonth = groupMode == GroupMode.MONTH
        val dfKey = SimpleDateFormat(if (isMonth) "yyyy-MM" else "yyyy-MM-dd", Locale.getDefault())
        val dfDisplay = SimpleDateFormat(if (isMonth) "yyyy年MM月" else "MM.dd", Locale.getDefault())
        val dfWeekday = SimpleDateFormat("E", Locale.CHINESE)
        val newItems = mutableListOf<ListItem>()
        // 趋势卡在前，空账单提示在后；二者可同时存在。
        resolveHomeLeadingItems(
            showChart = includeChart,
            showEmptyState = includeEmptyState
        ).forEach { item ->
            newItems.add(
                when (item) {
                    HomeLeadingItem.TREND_CARD -> ListItem.Chart
                    HomeLeadingItem.EMPTY_STATE -> ListItem.Empty
                }
            )
        }
        if (combinedBills.isEmpty()) return newItems
        if (groupMode == GroupMode.NONE) {
            combinedBills.forEach { displayBill -> newItems.add(ListItem.Item(displayBill)) }
            return newItems
        }

        val grouped = combinedBills.groupBy { dfKey.format(Date(it.bill.time)) }
        for ((dateKey, billsInDay) in grouped) {
            var dailyIncome = 0.0
            var dailyExpense = 0.0
            billsInDay.forEach {
                if (it.isDeprecated) return@forEach
                // 不计入统计的账单仍显示在列表里，但不参与日分组头的收/支合计。
                if (!BillStatsContribution.countsInStats(it.bill)) return@forEach
                val amountCny = it.bill.amount * it.bill.exchangeRate
                if (isRefundBill(it.bill)) {
                    dailyIncome += amountCny
                } else if (it.bill.type == Bill.TYPE_EXPENSE) {
                    dailyExpense += amountCny
                } else if (it.bill.type == Bill.TYPE_INCOME) {
                    dailyIncome += amountCny
                }
            }
            val sampleDate = Date(billsInDay.first().bill.time)
            newItems.add(
                ListItem.Header(
                    dateStr = dfDisplay.format(sampleDate),
                    weekdayStr = if (isMonth) "" else dfWeekday.format(sampleDate),
                    income = dailyIncome,
                    expense = dailyExpense,
                    rawDateKey = dateKey
                )
            )
            billsInDay.forEach { displayBill -> newItems.add(ListItem.Item(displayBill)) }
        }
        return newItems
    }

    /**
     * 长按进入多选：先把账单并入选中，再统一刷一次界面，最后才回调。
     * 与资产详情页的进入顺序一致（先选中 → 再通知），不再出现「已选 0 笔」触发一次、
     * 「已选 1 笔」再触发一次把底部操作栏动画打断重启的情况。
     */
    private fun enterMultiSelect(bills: List<Bill>) {
        isMultiSelectMode = true
        selectedBills.clear()
        selectedBills.addAll(bills)
        notifyItemRangeChanged(0, items.size, PAYLOAD_MODE_CHANGE)
        onSelectionChanged?.invoke(selectedBills.size)
    }

    fun clearSelection() {
        selectedBills.clear()
        isMultiSelectMode = false
        notifyItemRangeChanged(0, items.size, PAYLOAD_MODE_CHANGE)
        onSelectionChanged?.invoke(0)
    }

    /** 勾选框/行内容的联动动画统一实现在 [RowModeMotion]（资产详情页共用同一套）。 */
    private fun applyRowMode(
        checkBox: CheckBox,
        show: Boolean,
        animate: Boolean,
        shownAlpha: Float = 1f,
        spacer: View? = null,
        afterShown: (() -> Unit)? = null
    ) = RowModeMotion.apply(
        checkBox = checkBox,
        show = show,
        animate = animate,
        isModeActive = { isMultiSelectMode },
        shownAlpha = shownAlpha,
        spacer = spacer,
        afterShown = afterShown
    )

    private fun resetRowMotion(row: View, checkBox: CheckBox, spacer: View? = null) =
        RowModeMotion.reset(row, checkBox, spacer)

    fun deselectAll() {
        selectedBills.clear()
        isMultiSelectMode = true
        onSelectionChanged?.invoke(0)
        notifyItemRangeChanged(0, items.size, PAYLOAD_MODE_CHANGE)
    }

    fun selectAll() {
        isMultiSelectMode = true
        selectedBills.clear()
        selectedBills.addAll(
            rawBills.filterNot { it.isDeprecated }
                .map { it.bill }
                .filter { isOwnedByLocal(it) }
        )
        onSelectionChanged?.invoke(selectedBills.size)
        notifyItemRangeChanged(0, items.size, PAYLOAD_MODE_CHANGE)
    }

    fun getSelectedBills(): List<Bill> = selectedBills.toList()

    private fun selectableBillsForHeader(
        headerPosition: Int,
        source: List<ListItem> = items,
        selected: Set<Bill> = selectedBills,
        members: Map<String, SharedBookMemberContext>? = null
    ): List<Bill> {
        val membersSnapshot = members ?: memberContexts
        return source.asSequence()
            .drop(headerPosition + 1)
            .takeWhile { it !is ListItem.Header }
            .mapNotNull { item ->
                val displayBill = (item as? ListItem.Item)?.displayBill ?: return@mapNotNull null
                if (displayBill.isDeprecated) null
                else displayBill.bill.takeIf { isOwnedByLocal(it, membersSnapshot) }
            }
            .toList()
    }

    private fun headerSelectionState(
        headerPosition: Int,
        source: List<ListItem> = items,
        selected: Set<Bill> = selectedBills,
        members: Map<String, SharedBookMemberContext>? = null
    ): Pair<Boolean, Boolean> {
        val bills = selectableBillsForHeader(headerPosition, source, selected, members)
        if (bills.isEmpty()) return false to false
        val selectedIds = selected.mapTo(hashSetOf()) { it.id }
        val selectedCount = bills.count { it.id in selectedIds }
        return (selectedCount == bills.size) to (selectedCount in 1 until bills.size)
    }

    private fun updateHeaderSelectionNear(position: Int) {
        val headerPosition = (position downTo 0).firstOrNull { items.getOrNull(it) is ListItem.Header } ?: return
        notifyItemChanged(headerPosition, PAYLOAD_HEADER_SELECTION_CHANGE)
    }

    private fun setDaySelection(headerPosition: Int, checked: Boolean) {
        val bills = selectableBillsForHeader(headerPosition)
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
        val nextHeader = ((headerPosition + 1) until items.size).firstOrNull { items[it] is ListItem.Header } ?: items.size
        notifyItemRangeChanged(headerPosition, nextHeader - headerPosition, PAYLOAD_SELECTION_CHANGE)
        if (!isMultiSelectMode) notifyItemRangeChanged(0, items.size, PAYLOAD_MODE_CHANGE)
    }

    override fun getItemViewType(position: Int): Int {
        return when (items[position]) {
            is ListItem.Chart -> TYPE_CHART
            is ListItem.Empty -> TYPE_EMPTY
            is ListItem.Header -> TYPE_HEADER
            is ListItem.Item -> TYPE_ITEM
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_CHART -> {
                // 图表项使用独立容器，便于承载外部传入的 view。
                val container = android.widget.FrameLayout(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT
                    )
                }
                ChartViewHolder(container)
            }
            TYPE_EMPTY -> {
                val container = android.widget.FrameLayout(parent.context).apply {
                    layoutParams = RecyclerView.LayoutParams(
                        RecyclerView.LayoutParams.MATCH_PARENT,
                        RecyclerView.LayoutParams.WRAP_CONTENT
                    )
                }
                EmptyViewHolder(container)
            }
            TYPE_HEADER -> HeaderViewHolder(inflater.inflate(R.layout.item_bill_header, parent, false))
            else -> ItemViewHolder(inflater.inflate(R.layout.item_home_transaction, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            super.onBindViewHolder(holder, position, payloads)
        } else {
            val item = items[position]
            if (holder is ItemViewHolder && item is ListItem.Item) {
                val bill = item.displayBill.bill
                val isSelected = selectedBills.any { it.id == bill.id }
                when {
                    payloads.contains(PAYLOAD_MODE_CHANGE) -> holder.updateMode(isSelected, animate = true)
                    payloads.contains(PAYLOAD_SELECTION_CHANGE) -> holder.updateSelection(isSelected)
                }
            } else if (holder is HeaderViewHolder && item is ListItem.Header) {
                when {
                    payloads.contains(PAYLOAD_MODE_CHANGE) -> holder.updateMode(position, animate = true)
                    payloads.contains(PAYLOAD_SELECTION_CHANGE) || payloads.contains(PAYLOAD_HEADER_SELECTION_CHANGE) -> holder.updateSelection(position)
                }
            }
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is ListItem.Chart -> (holder as ChartViewHolder).bind(chartView)
            is ListItem.Empty -> (holder as EmptyViewHolder).bind(emptyView)
            is ListItem.Header -> (holder as HeaderViewHolder).bind(item, position)
            is ListItem.Item -> {
                // 行动画（删除折叠 / 撤销展开）靠这个 tag 定位被操作的行。
                holder.itemView.setTag(R.id.tag_bill_row_id, item.displayBill.bill.id)
                (holder as ItemViewHolder).bind(item.displayBill, position)
            }
        }
    }

    override fun getItemCount(): Int = items.size

    override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
        super.onViewRecycled(holder)
        if (holder is ItemViewHolder) {
            // 回收时取消图标任务并清除图片，避免错位和资源泄漏。
            holder.iconJob?.cancel()
            holder.iconJob = null
            Glide.with(holder.ivIcon.context).clear(holder.ivIcon)
            holder.boundIconUrl = null
            // 入场动画 / 多选勾选动画直接往行及其子视图上写 translation/alpha/scale，
            // RecyclerView 回收时不会重置它们。行若在半路被回收再复用给别的位置，
            // 上一次的偏移会跟着走，所以回收点统一清干净（含勾选框与行内容位移）。
            holder.resetRowMotionOnRecycle()
        } else if (holder is HeaderViewHolder) {
            holder.resetRowMotionOnRecycle()
        }
    }

    override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
        super.onViewAttachedToWindow(holder)
        // 首页账单行改用原生圆角 Ripple 反馈（见 item_home_transaction.xml 的 foreground）：
        // 不再在 ACTION_DOWN 时缩放整行，快速滑动或 ACTION_CANCEL 丢失都不会留下缩小态。
    }

    // 只负责承载外部传入的图表 view，不参与图表内部状态管理。
    inner class ChartViewHolder(val container: android.widget.FrameLayout) : RecyclerView.ViewHolder(container) {
        fun bind(view: android.view.View?) {
            container.removeAllViews()
            if (view != null) {
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                container.addView(view)
            }
        }
    }

    inner class EmptyViewHolder(val container: android.widget.FrameLayout) : RecyclerView.ViewHolder(container) {
        fun bind(view: android.view.View?) {
            container.removeAllViews()
            if (view != null) {
                (view.parent as? android.view.ViewGroup)?.removeView(view)
                container.addView(view)
            }
        }
    }

    private fun currentDisplaySettingsKey(ctx: Context): String {
        return "${Prefs.isShowBillCategoryIcon(ctx)}|${Prefs.isShowBillFullCategory(ctx)}|${Prefs.isBillRemarkPriority(ctx)}|${Prefs.getCategoryIconColorMode(ctx)}"
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
        recyclerView.context.applicationContext
            .getSharedPreferences("flip_prefs", Context.MODE_PRIVATE)
            .registerOnSharedPreferenceChangeListener(displayPrefsListener)
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        recyclerView.context.applicationContext
            .getSharedPreferences("flip_prefs", Context.MODE_PRIVATE)
            .unregisterOnSharedPreferenceChangeListener(displayPrefsListener)
        if (attachedRecyclerView === recyclerView) {
            attachedRecyclerView = null
        }
        submitJob?.cancel()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    private fun resolveGroupBackground(
        isGroupStart: Boolean,
        isGroupEnd: Boolean,
        hasHeaderAbove: Boolean
    ): Int {
        if (hasHeaderAbove) {
            return if (isGroupEnd) R.drawable.bg_bill_group_bottom else R.drawable.bg_bill_group_middle
        }
        return when {
            isGroupStart && isGroupEnd -> R.drawable.bg_bill_group_single
            isGroupStart -> R.drawable.bg_bill_group_top
            isGroupEnd -> R.drawable.bg_bill_group_bottom
            else -> R.drawable.bg_bill_group_middle
        }
    }

    inner class HeaderViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val cbSelectDay: CheckBox = itemView.findViewById(R.id.cb_select_day)
        /** 勾选框占位：宽度随多选 0 ↔ 38dp 动画，带动日期文字平移；勾选框本身是覆盖层，不影响行高。 */
        private val spHeaderCheck: View = itemView.findViewById(R.id.sp_header_check)
        private val tvDate: TextView = itemView.findViewById(R.id.tv_header_date)
        private val tvSummary: TextView? = itemView.findViewById(
            itemView.context.resources.getIdentifier("tv_header_summary", "id", itemView.context.packageName)
        )

        init {
            itemView.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos == RecyclerView.NO_POSITION || !isMultiSelectMode) return@setOnClickListener
                val (allSelected, _) = headerSelectionState(pos)
                setDaySelection(pos, checked = !allSelected)
            }
        }

        fun bind(header: ListItem.Header, position: Int) {
            tvDate.text = "${header.dateStr} ${header.weekdayStr}".trim()

            val summaryBuilder = StringBuilder()
            if (header.income > 0) {
                summaryBuilder.append("\u6536 \u00A5${AmountFormatHelper.formatAmount(header.income)} ")
            }
            if (header.expense > 0) {
                summaryBuilder.append("\u652F \u00A5${AmountFormatHelper.formatAmount(header.expense)}")
            }
            tvSummary?.text = summaryBuilder.toString().trim()
            if (tvSummary?.text?.isEmpty() == true) {
                tvSummary.visibility = View.GONE
            } else {
                tvSummary?.visibility = View.VISIBLE
            }
            updateMode(position, animate = false)
        }

        fun updateMode(position: Int, animate: Boolean) {
            applyRowMode(
                checkBox = cbSelectDay,
                show = isMultiSelectMode,
                animate = animate,
                spacer = spHeaderCheck,
                afterShown = { updateSelection(position) }
            )
            if (!animate || !isMultiSelectMode) {
                updateSelection(position)
            }
        }

        fun updateSelection(position: Int) {
            val (allSelected, partiallySelected) = headerSelectionState(position)
            cbSelectDay.isChecked = allSelected
            cbSelectDay.alpha = if (partiallySelected) 0.55f else 1f
        }

        fun resetRowMotionOnRecycle() {
            resetRowMotion(itemView, cbSelectDay, spHeaderCheck)
        }
    }

    inner class ItemViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvCategory: TextView = itemView.findViewById(R.id.tv_bill_category)
        private val tvAmount: TextView = itemView.findViewById(R.id.tv_bill_amount)
        private val tvMember: TextView = itemView.findViewById(R.id.tv_bill_member)
        private val tvAsset: TextView = itemView.findViewById(R.id.tv_bill_asset)
        private val tvExcludeStats: TextView = itemView.findViewById(R.id.tv_bill_exclude_stats)
        private val tvTime: TextView = itemView.findViewById(R.id.tv_bill_time)
        private val tvDetail: TextView = itemView.findViewById(R.id.tv_bill_detail)
        private val checkBox: CheckBox = itemView.findViewById(R.id.cb_bill_select)
        val ivIcon: ImageView = itemView.findViewById(R.id.iv_bill_category_icon)
        private val iconContainer: View? = itemView.findViewById(
            itemView.context.resources.getIdentifier("layout_icon_container", "id", itemView.context.packageName)
        )

        // 当前 ViewHolder 的图标加载任务，复用/回收时可取消。
        var iconJob: Job? = null
        // 当前已绑定的图标 URL；重绑时 URL 不变就跳过清空/重载，避免多选切换等场景闪一下。
        var boundIconUrl: String? = null
        private var boundBill: Bill? = null
        private var boundDeprecated: Boolean = false
        private var boundSelectable: Boolean = true

        init {
            checkBox.isClickable = false
            checkBox.isFocusable = false

            itemView.setOnClickListener {
                val bill = boundBill ?: return@setOnClickListener
                if (boundDeprecated) return@setOnClickListener
                if (isMultiSelectMode) {
                    if (!boundSelectable) return@setOnClickListener
                    val existing = selectedBills.firstOrNull { it.id == bill.id }
                    if (existing != null) {
                        selectedBills.remove(existing)
                    } else {
                        selectedBills.add(bill)
                    }
                    val pos = adapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        notifyItemChanged(pos, PAYLOAD_SELECTION_CHANGE)
                        updateHeaderSelectionNear(pos)
                    }
                    onSelectionChanged?.invoke(selectedBills.size)
                } else {
                    onBillItemClick?.invoke(bill)
                }
            }

            itemView.setOnLongClickListener {
                val bill = boundBill ?: return@setOnLongClickListener true
                if (boundDeprecated) return@setOnLongClickListener true
                if (!isMultiSelectMode) {
                    if (!boundSelectable) return@setOnLongClickListener true
                    enterMultiSelect(listOf(bill))
                }
                true
            }
        }

        fun updateMode(isSelected: Boolean, animate: Boolean) {
            itemView.animate().cancel()
            itemView.scaleX = 1f
            itemView.scaleY = 1f
            itemView.translationY = 0f
            if (isMultiSelectMode) {
                checkBox.isEnabled = boundSelectable
                checkBox.isChecked = boundSelectable && isSelected
                applyRowMode(
                    checkBox = checkBox,
                    show = true,
                    animate = animate,
                    shownAlpha = if (boundSelectable) 1f else 0.45f
                )
                iconContainer?.visibility = View.VISIBLE
            } else {
                checkBox.isEnabled = true
                checkBox.isChecked = false
                applyRowMode(
                    checkBox = checkBox,
                    show = false,
                    animate = animate
                )
                iconContainer?.visibility = View.VISIBLE
            }
        }

        private fun highlightText(ctx: android.content.Context, text: String): CharSequence {
            val kw = highlightKeyword.trim()
            if (kw.isEmpty()) return text
            val idx = text.indexOf(kw, ignoreCase = true)
            if (idx < 0) return text
            val spannable = android.text.SpannableString(text)
            val bgColor = ctx.getColor(R.color.ai_accent_soft)
            val fgColor = ctx.getColor(R.color.ai_accent)
            var start = idx
            while (start >= 0 && start < text.length) {
                val end = (start + kw.length).coerceAtMost(text.length)
                spannable.setSpan(
                    android.text.style.BackgroundColorSpan(bgColor),
                    start,
                    end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                spannable.setSpan(
                    android.text.style.ForegroundColorSpan(fgColor),
                    start,
                    end,
                    android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
                start = text.indexOf(kw, startIndex = end, ignoreCase = true)
            }
            return spannable
        }

        fun updateSelection(isSelected: Boolean) {
            checkBox.isChecked = boundSelectable && isSelected
        }

        fun resetRowMotionOnRecycle() {
            resetRowMotion(itemView, checkBox)
        }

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
            iconContainer?.layoutParams = iconContainer?.layoutParams?.apply {
                width = widthPx
                height = heightPx
            }
        }

        fun bind(displayBill: DisplayBill, position: Int) {
            val bill = displayBill.bill
            val isDeprecated = displayBill.isDeprecated
            boundBill = bill
            boundDeprecated = isDeprecated
            boundSelectable = isSelectable(bill, isDeprecated)
            val isTransfer = bill.type == Bill.TYPE_TRANSFER
            val isRepayment = isTransfer && bill.subType == Bill.SUBTYPE_REPAYMENT
            val isRefund = isRefundBill(bill)
            val showCategoryIcon = Prefs.isShowBillCategoryIcon(itemView.context)
            val showFullCategory = Prefs.isShowBillFullCategory(itemView.context)
            val remarkPriority = Prefs.isBillRemarkPriority(itemView.context)
            val symbol = CurrencyManager.getSymbol(bill.currency)
            val refundAmount = refundAmountOfExpenseBill(bill)
            val baseCategoryName = stripRefundPrefix(bill.categoryName)
            val hasHeaderAbove = items.getOrNull(position - 1) is ListItem.Header
            val isGroupStart = position == 0 || hasHeaderAbove
            val isGroupEnd = position == items.lastIndex || items.getOrNull(position + 1) is ListItem.Header

            itemView.setBackgroundResource(
                resolveGroupBackground(
                    isGroupStart = isGroupStart,
                    isGroupEnd = isGroupEnd,
                    hasHeaderAbove = hasHeaderAbove
                )
            )
            val ctx = itemView.context
            val normalTextColor = ctx.getColor(R.color.text_primary)
            val detailTextColor = ctx.getColor(R.color.text_secondary)
            val mutedTextColor = ctx.getColor(R.color.text_tertiary)
            tvCategory.setTextColor(
                when {
                    isDeprecated -> textColorRefund
                    isRefund -> textColorRefund
                    else -> normalTextColor
                }
            )
            tvDetail.setTextColor(
                when {
                    isDeprecated -> textColorRefund
                    isRefund -> textColorDetailRefund
                    else -> detailTextColor
                }
            )
            tvAsset.setTextColor(
                when {
                    isDeprecated -> textColorRefund
                    isRefund -> textColorDetailRefund
                    else -> mutedTextColor
                }
            )

            val categoryText = when {
                isRepayment -> "\u8FD8\u6B3E"
                isTransfer -> "\u8F6C\u8D26"
                else -> BillDisplayFormatter.formatCategoryByPreference(bill.categoryName, showFullCategory).ifEmpty { "\u672A\u5206\u7C7B" }
            }

            tvAmount.text = if (!isRefund && bill.type == Bill.TYPE_EXPENSE && refundAmount > 0.0) {
                BillDisplayFormatter.buildRefundedExpenseAmountText(
                    netAmount = bill.amount,
                    originalAmount = BillDisplayFormatter.originalAmountOfExpenseBill(bill),
                    currency = bill.currency
                )
            } else {
                val sign = when {
                    isRefund -> ""
                    bill.type == Bill.TYPE_EXPENSE -> "-"
                    bill.type == Bill.TYPE_INCOME -> "+"
                    else -> ""
                }
                "$sign$symbol${AmountFormatHelper.formatAmount(bill.amount)}"
            }

            if (isDeprecated) {
                tvAmount.setTextColor(amountColorRefund)
            } else if (bill.excludeFromStats) {
                tvAmount.setTextColor(amountColorRefund)
            } else if (isRefund) {
                tvAmount.setTextColor(amountColorRefund)
            } else if (bill.type == Bill.TYPE_EXPENSE) {
                tvAmount.setTextColor(amountColorExpense)
            } else if (bill.type == Bill.TYPE_INCOME) {
                tvAmount.setTextColor(amountColorIncome)
            } else {
                tvAmount.setTextColor(normalTextColor)
            }

            tvTime.text = itemTimeFormatter.format(Date(bill.time))

            // 显示成员名称（如果是共享账单，或退出共享后仍保留记账人归属的账单）
            if (showMemberLabels && bill.isShared && bill.memberId != null) {
                val bookName = BookAccountManager.normalizeBookName(bill.bookName)
                val name = memberContexts[bookName]?.memberNames?.get(bill.memberId)
                    ?: bill.ownerName
                    ?: "未知成员"
                tvMember.text = if (showBookNamesWithMembers) "$bookName · $name" else name
                tvMember.visibility = View.VISIBLE
            } else if (!bill.ownerTag.isNullOrBlank() && !bill.ownerName.isNullOrBlank()) {
                val bookName = BookAccountManager.normalizeBookName(bill.bookName)
                tvMember.text = if (showBookNamesWithMembers) "$bookName · ${bill.ownerName}" else bill.ownerName
                tvMember.visibility = View.VISIBLE
            } else {
                tvMember.visibility = View.GONE
            }

            val assetBuilder = SpannableStringBuilder()
            if (isTransfer) {
                if (bill.accountName.isNotEmpty()) {
                    assetBuilder.append(BillDisplayFormatter.formatAccountNameWithDeletedTag(bill.accountName))
                }
                if (bill.toAccountName.isNotEmpty()) {
                    if (assetBuilder.isNotEmpty()) assetBuilder.append(" -> ")
                    assetBuilder.append(BillDisplayFormatter.formatAccountNameWithDeletedTag(bill.toAccountName))
                }
            } else if (isRefund) {
                if (bill.accountName.isNotEmpty()) {
                    assetBuilder.append(BillDisplayFormatter.formatAccountNameWithDeletedTag(bill.accountName))
                }
            } else {
                if (bill.accountName.isNotEmpty()) {
                    assetBuilder.append(BillDisplayFormatter.formatAccountNameWithDeletedTag(bill.accountName))
                    if (refundAmount > 0.0) {
                        assetBuilder.append(" · 退 ")
                        assetBuilder.append(symbol)
                        assetBuilder.append(String.format(Locale.getDefault(), "%.2f", refundAmount))
                    }
                }
            }
            if (assetBuilder.isNotEmpty()) {
                tvAsset.text = assetBuilder
                tvAsset.visibility = View.VISIBLE
            } else {
                tvAsset.visibility = View.GONE
            }

            tvExcludeStats.visibility = if (bill.excludeFromStats && !isDeprecated) View.VISIBLE else View.GONE

            val suffix = detailSuffixProvider?.invoke(bill).orEmpty()
            val (primaryText, secondaryBase) = BillDisplayFormatter.resolvePrimarySecondaryText(
                categoryText = categoryText,
                remarkText = bill.remark,
                suffixText = suffix,
                remarkPriority = remarkPriority
            )
            // 退款行补充原账单指向：不查库，只显示关联 id，点击进详情可见来源账本。
            val secondaryText = if (isRefund && bill.relatedBillId != null && bill.relatedBillId > 0L) {
                if (secondaryBase.isNotEmpty()) "$secondaryBase · 原账单 #${bill.relatedBillId}"
                else "原账单 #${bill.relatedBillId}"
            } else {
                secondaryBase
            }
            tvCategory.text = highlightText(ctx, primaryText)
            if (secondaryText.isNotEmpty()) {
                tvDetail.text = highlightText(ctx, secondaryText)
                tvDetail.visibility = View.VISIBLE
            } else {
                tvDetail.visibility = View.GONE
            }

            val strike = android.graphics.Paint.STRIKE_THRU_TEXT_FLAG
            if (isDeprecated) {
                tvCategory.paintFlags = tvCategory.paintFlags or strike
                tvAmount.paintFlags = tvAmount.paintFlags or strike
                tvAsset.paintFlags = tvAsset.paintFlags or strike
                tvTime.paintFlags = tvTime.paintFlags or strike
                tvDetail.paintFlags = tvDetail.paintFlags or strike
                itemView.alpha = 0.55f
            } else {
                tvCategory.paintFlags = tvCategory.paintFlags and strike.inv()
                tvAmount.paintFlags = tvAmount.paintFlags and strike.inv()
                tvAsset.paintFlags = tvAsset.paintFlags and strike.inv()
                tvTime.paintFlags = tvTime.paintFlags and strike.inv()
                tvDetail.paintFlags = tvDetail.paintFlags and strike.inv()
                itemView.alpha = 1f
            }

            val iconLookupName = if (isRefund) baseCategoryName else bill.categoryName
            val iconLookupType = if (isRefund) Bill.TYPE_EXPENSE else bill.type
            val iconCacheKey = buildIconCacheKey(iconLookupName, iconLookupType)
            iconJob?.cancel()
            if (!showCategoryIcon) {
                iconContainer?.backgroundTintList = null
                iconContainer?.setBackgroundColor(Color.TRANSPARENT)
                setIconContainerSizeDp(10, 44)
                ivIcon.clearColorFilter()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                    ivIcon.imageTintList = null
                }
                setIconSizeDp(6)
                val dotRes = when (bill.type) {
                    Bill.TYPE_EXPENSE -> R.drawable.bg_bill_dot_expense
                    Bill.TYPE_INCOME -> R.drawable.bg_bill_dot_income
                    else -> R.drawable.bg_bill_dot_neutral
                }
                ivIcon.setImageResource(dotRes)
                // 点模式与图标模式互切时强制重载
                boundIconUrl = null
            } else {
                val iconColors = CategoryIconPalette.resolve(
                    ctx = ctx,
                    categoryName = baseCategoryName,
                    billType = bill.type,
                    isRefund = isRefund,
                    isTransfer = isTransfer
                )
                CategoryIconPalette.applyBadgeAndIconTint(iconContainer, ivIcon, iconColors)
                setIconContainerSizeDp(44, 44)
                setIconSizeDp(21)
                // 分类换图标后由共享缓存按 revision 整表作废（见 CategoryIconUrlCache.get），这里不用再手动比对
                val cachedIconUrl = getCachedIconUrl(iconCacheKey)
                if (cachedIconUrl != null) {
                    // 图标没变（多选切换、局部刷新等重绑）时不清空不重载，避免闪一下
                    if (cachedIconUrl != boundIconUrl) {
                        boundIconUrl = cachedIconUrl
                        ivIcon.setImageDrawable(null)
                        if (cachedIconUrl.isNotEmpty()) {
                            Glide.with(itemView.context)
                                .load(cachedIconUrl)
                                .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                                .into(ivIcon)
                        }
                    }
                } else {
                    iconJob = adapterScope.launch {
                        // 图标已打包进 App：优先按分类实时解析，分类换图标后列表能跟着变。
                        // 解析不出真实图标时（如共享账本里别人的分类），退回账单自带的图标快照。
                        var iconUrl = CategoryIconHelper.findCategoryIcon(itemView.context, iconLookupName, iconLookupType)
                        val snapshot = bill.cateIcon
                        if (!snapshot.isNullOrBlank() &&
                            !CategoryIcons.isAutoAssigned(snapshot) &&
                            (iconUrl.isEmpty() || TextIconRenderer.isTextIcon(iconUrl))
                        ) {
                            iconUrl = snapshot
                        }
                        putCachedIconUrl(iconCacheKey, iconUrl)
                        withContext(Dispatchers.Main) {
                            if (iconUrl != boundIconUrl) {
                                boundIconUrl = iconUrl
                                ivIcon.setImageDrawable(null)
                                if (iconUrl.isNotEmpty()) {
                                    Glide.with(itemView.context)
                                        .load(iconUrl)
                                        .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                                        .into(ivIcon)
                                }
                            }
                            ivIcon.setColorFilter(iconColors.iconTint)
                        }
                    }
                }
            }

            updateMode(!isDeprecated && selectedBills.any { it.id == bill.id }, animate = false)
        }
    }
}
