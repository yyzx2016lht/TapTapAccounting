package com.taostudio.tapaccounting.ui.main.stats

import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Color
import android.os.SystemClock
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.CategoryIconHelper
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.CategoryIconPalette
import com.taostudio.tapaccounting.logic.CategoryIconUrlCache
import java.util.Locale
import kotlin.math.abs

class CategoryStatsAdapter(
    private var chartColors: List<Int> = emptyList(),
    private var items: List<CategoryStat> = emptyList(),
    private var isExpense: Boolean = true,
    private var currencySymbol: String = "¥",
    private val onItemClick: (String) -> Unit
) : RecyclerView.Adapter<CategoryStatsAdapter.ViewHolder>() {
    companion object {
        private const val TAG = "CategoryStatsAdapter"
    }

    private var colorMap: Map<String, Int> = emptyMap()
    private var pinnedCategory: String? = null
    private var listRenderSeq = 0L
    // 在途图标去重：结果直接进 CategoryIconUrlCache（全仓共享，随 revision 失效），
    // 这里不再自建一份内存缓存，避免「换图标后统计页还显示旧图」。
    private val loadingIconKeys = mutableSetOf<String>()
    private var adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var attachedRecyclerView: RecyclerView? = null
    /**
     * 当前展示行（含置顶搬移后的顺序 + 每行解析好的主题色）。
     * DiffUtil 的比对与 onBind 的数据源都走这里，保证移动后颜色不串位。
     *
     * P0 回归：构造器传入非空 items 时必须同步初始化，否则 SubCategoryBottomSheet
     * 首帧 getItemCount()=0（列表空白），且后续 pin/findPosition 与 displayRows 错位。
     */
    private var displayRows: List<StatRow> = emptyList()

    init {
        // 构造即落定首帧行，避免“有数据却空白/越界”。
        displayRows = buildRowsForState(items, colorMap, chartColors, pinnedCategory, isExpense, currencySymbol)
    }
    private val displayPrefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == Prefs.KEY_CATEGORY_ICON_COLOR_MODE) {
            attachedRecyclerView?.post {
                if (attachedRecyclerView != null) {
                    // 配色模式变了：主题色/图标染色都要重绑，走 Diff（内容变化自动全量重绑）。
                    refreshDisplayRows(displayRows)
                }
            }
        }
    }

    fun setColors(colors: List<Int>) {
        if (chartColors == colors) return
        val oldRows = displayRows
        chartColors = colors
        refreshDisplayRows(oldRows)
    }

    fun setColorMap(map: Map<String, Int>) {
        if (colorMap == map) return
        val oldRows = displayRows
        colorMap = map
        refreshDisplayRows(oldRows)
    }

    fun submitList(newItems: List<CategoryStat>, isExpense: Boolean, currencySymbol: String) {
        val start = SystemClock.elapsedRealtime()
        val oldRows = displayRows
        items = newItems
        this.isExpense = isExpense
        this.currencySymbol = currencySymbol
        listRenderSeq++
        if (pinnedCategory != null && newItems.none { it.categoryName == pinnedCategory }) {
            pinnedCategory = null
        }
        refreshDisplayRows(oldRows)
        preloadIconsAsync(newItems, listRenderSeq, isExpense)
        Log.d(
            TAG,
            "submitList size=${newItems.size}, mode=${if (isExpense) "expense" else "income"}, costMs=${SystemClock.elapsedRealtime() - start}"
        )
    }

    fun findPositionByCategory(categoryName: String): Int =
        displayRows.indexOfFirst { it.stat.categoryName == categoryName }

    fun pinCategory(categoryName: String) {
        if (items.none { it.categoryName == categoryName }) return
        val oldRows = displayRows
        pinnedCategory = categoryName
        refreshDisplayRows(oldRows)
    }

    fun clearPinCategory() {
        if (pinnedCategory == null) return
        val oldRows = displayRows
        pinnedCategory = null
        refreshDisplayRows(oldRows)
    }

    /** DiffUtil 精准刷新：身份=分类名，内容=统计值+主题色+金额口径，移动走 move 动画。 */
    private fun refreshDisplayRows(oldRows: List<StatRow>) {
        val newRows = currentDisplayRows()
        displayRows = newRows
        DiffUtil.calculateDiff(StatDiffCallback(oldRows, newRows)).dispatchUpdatesTo(this)
    }

    private class StatDiffCallback(
        private val oldRows: List<StatRow>,
        private val newRows: List<StatRow>
    ) : DiffUtil.Callback() {
        override fun getOldListSize(): Int = oldRows.size
        override fun getNewListSize(): Int = newRows.size
        override fun areItemsTheSame(oldPos: Int, newPos: Int): Boolean =
            oldRows[oldPos].stat.categoryName == newRows[newPos].stat.categoryName
        override fun areContentsTheSame(oldPos: Int, newPos: Int): Boolean =
            oldRows[oldPos] == newRows[newPos]
    }

    private fun displayItems(): List<CategoryStat> {
        val pinned = pinnedCategory ?: return items
        val index = items.indexOfFirst { it.categoryName == pinned }
        if (index <= 0) return items
        val mutable = items.toMutableList()
        val selected = mutable.removeAt(index)
        mutable.add(0, selected)
        return mutable
    }

    private fun buildRowsForState(
        source: List<CategoryStat>,
        colors: Map<String, Int>,
        palette: List<Int>,
        pinned: String?,
        isExpense: Boolean,
        currencySymbol: String
    ): List<StatRow> {
        // 排序口径与可单测的 orderedCategoryItems 保持一致（置顶搬移）。
        val ordered = orderedCategoryItems(source, pinned)
        return ordered.mapIndexed { index, stat ->
            StatRow(stat, resolveCategoryThemeColor(colors, palette, stat.categoryName, index, Color.GRAY), isExpense, currencySymbol)
        }
    }

    /** Diff 行：统计值 + 落定后的主题色（`chartColors[position % size]` 会随移动变，必须进内容比对）+ 金额口径（Tab/币种切换必须重绑）。 */
    private data class StatRow(val stat: CategoryStat, val themeColor: Int, val isExpense: Boolean, val currencySymbol: String)

    private fun resolveThemeColor(categoryName: String, position: Int): Int =
        colorMap[categoryName]
            ?: if (chartColors.isNotEmpty()) chartColors[position % chartColors.size] else Color.GRAY

    private fun currentDisplayRows(): List<StatRow> =
        buildRowsForState(items, colorMap, chartColors, pinnedCategory, isExpense, currencySymbol)

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val ivIcon: ImageView = view.findViewById(R.id.iv_category_icon)
        val tvName: TextView = view.findViewById(R.id.tv_category_name)
        val tvPercent: TextView = view.findViewById(R.id.tv_category_percent)
        val pbPercent: ProgressBar = view.findViewById(R.id.pb_category_percent)
        val tvAmount: TextView = view.findViewById(R.id.tv_category_amount)
        val ivArrow: ImageView = view.findViewById(R.id.iv_comparison_arrow)
        val tvComparison: TextView = view.findViewById(R.id.tv_comparison_amount)
        val comparisonContainer: LinearLayout = view.findViewById(R.id.ll_comparison)
        val divider: View = view.findViewById(R.id.view_item_divider)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_stats_category, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val bindStart = SystemClock.elapsedRealtime()
        // 数据与布局竞态时 position 可能越界（快速切换 Tab/筛选时 Diff 下发中途绑定），直接跳过。
        if (position !in displayRows.indices) return
        val row = displayRows[position]
        val stat = row.stat

        holder.itemView.visibility = View.VISIBLE
        holder.itemView.layoutParams = RecyclerView.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

        holder.tvName.text = stat.categoryName
        holder.tvPercent.text = String.format(Locale.getDefault(), "%.2f%%", stat.percentage)
        holder.pbPercent.progress = stat.percentage.toInt().coerceIn(0, 100)
        holder.tvAmount.text = "$currencySymbol${AmountFormatHelper.formatAmount(stat.amount)}"

        val ctx = holder.itemView.context
        val themeColor = row.themeColor
        holder.pbPercent.progressTintList = ColorStateList.valueOf(themeColor)

        val billType = if (isExpense) Bill.TYPE_EXPENSE else Bill.TYPE_INCOME
        val iconColors = CategoryIconPalette.resolve(ctx, stat.categoryName, billType)

        val type = if (isExpense) 0 else 1
        val iconKey = iconCacheKey(stat.categoryName, type)
        holder.ivIcon.tag = iconKey
        bindCategoryIcon(holder.ivIcon, ctx, stat.categoryName, type, iconKey)
        // 注意：染色必须在 [bindCategoryIcon] 之后设置，因为它在加载前会 clearColorFilter()。
        CategoryIconPalette.applyBadgeAndIconTint(holder.ivIcon, holder.ivIcon, iconColors)

        holder.divider.visibility = if (position == itemCount - 1) View.GONE else View.VISIBLE
        holder.itemView.setBackgroundColor(Color.TRANSPARENT)
        holder.itemView.alpha = 1f

        val diff = stat.amountDiffFromLastPeriod
        when {
            diff > 0 -> {
                val isGoodTrend = !isExpense
                val trendColor = ContextCompat.getColor(
                    ctx,
                    if (isGoodTrend) R.color.income_color else R.color.expense_color
                )
                holder.comparisonContainer.visibility = View.VISIBLE
                holder.comparisonContainer.setBackgroundResource(
                    if (isGoodTrend) R.drawable.bg_stats_comparison_down else R.drawable.bg_stats_comparison_up
                )
                holder.ivArrow.setImageResource(R.drawable.ic_trend_up)
                holder.ivArrow.setColorFilter(trendColor)
                holder.tvComparison.setTextColor(trendColor)
                holder.tvComparison.text = "+$currencySymbol${AmountFormatHelper.formatAmount(diff)}"
            }

            diff < 0 -> {
                val isGoodTrend = isExpense
                val trendColor = ContextCompat.getColor(
                    ctx,
                    if (isGoodTrend) R.color.income_color else R.color.expense_color
                )
                holder.comparisonContainer.visibility = View.VISIBLE
                holder.comparisonContainer.setBackgroundResource(
                    if (isGoodTrend) R.drawable.bg_stats_comparison_down else R.drawable.bg_stats_comparison_up
                )
                holder.ivArrow.setImageResource(R.drawable.ic_trend_down)
                holder.ivArrow.setColorFilter(trendColor)
                holder.tvComparison.setTextColor(trendColor)
                holder.tvComparison.text = "-$currencySymbol${AmountFormatHelper.formatAmount(abs(diff))}"
            }

            else -> {
                holder.comparisonContainer.visibility = View.GONE
            }
        }

        holder.itemView.setOnClickListener { onItemClick(stat.categoryName) }
        if (position < 3 || SystemClock.elapsedRealtime() - bindStart >= 8L) {
            Log.d(TAG, "bind pos=$position, category=${stat.categoryName}, costMs=${SystemClock.elapsedRealtime() - bindStart}")
        }
    }

    override fun getItemCount() = displayRows.size

    private fun bindCategoryIcon(
        imageView: ImageView,
        context: android.content.Context,
        categoryName: String,
        type: Int,
        iconKey: String
    ) {
        imageView.clearColorFilter()
        imageView.imageTintList = null
        imageView.setImageDrawable(null)

        // 图标走全仓共享缓存（CategoryIconUrlCache，自带 revision 失效），这里不再自建缓存。
        val cachedIconUrl = CategoryIconUrlCache.get(iconKey)
        if (cachedIconUrl != null) {
            if (cachedIconUrl.isNotEmpty()) {
                Glide.with(context)
                    .load(cachedIconUrl)
                    .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                    .into(imageView)
            }
            return
        }

        if (!loadingIconKeys.add(iconKey)) return
        adapterScope.launch {
            val appContext = context.applicationContext
            val iconUrl = withContext(Dispatchers.IO) {
                CategoryIconHelper.findCategoryIcon(appContext, categoryName, type)
            }
            loadingIconKeys.remove(iconKey)
            CategoryIconUrlCache.put(iconKey, iconUrl)
            if (imageView.tag == iconKey && iconUrl.isNotEmpty()) {
                runCatching {
                    Glide.with(imageView)
                        .load(iconUrl)
                        .diskCacheStrategy(com.bumptech.glide.load.engine.DiskCacheStrategy.ALL)
                        .into(imageView)
                }
                // 图标加载是异步的，颜色可能被加载流程清掉，这里按当前配色模式补回来。
                val resolvedColors = CategoryIconPalette.resolve(
                    context,
                    categoryName,
                    if (type == 0) Bill.TYPE_EXPENSE else Bill.TYPE_INCOME
                )
                applyIconTint(
                    imageView,
                    iconKey,
                    resolvedColors.iconTint
                )
            }
        }
    }

    /** 按当前行绑定的图标键给图标染色；仅当该 ImageView 仍属于这一行时才生效。 */
    private fun applyIconTint(imageView: ImageView, iconKey: String, tint: Int) {
        if (imageView.tag == iconKey) imageView.setColorFilter(tint)
    }

    private fun preloadIconsAsync(newItems: List<CategoryStat>, seq: Long, isExpense: Boolean) {
        val type = if (isExpense) 0 else 1
        val names = newItems.map { it.categoryName }.distinct()
        if (names.isEmpty()) return
        adapterScope.launch(Dispatchers.IO) {
            val context = lastBoundContext ?: return@launch
            val updates = mutableMapOf<String, String>()
            names.forEach { name ->
                val key = iconCacheKey(name, type)
                if (CategoryIconUrlCache.get(key) != null) return@forEach
                val url = CategoryIconHelper.findCategoryIcon(context, name, type)
                updates[key] = url
            }
            if (updates.isEmpty()) return@launch
            updates.forEach { (key, url) -> CategoryIconUrlCache.put(key, url) }
            adapterScope.launch(Dispatchers.Main) {
                if (seq != listRenderSeq) return@launch
                if (itemCount <= 0) return@launch
                runCatching { notifyItemRangeChanged(0, itemCount, "icon") }
                Log.d(TAG, "icon preload done: updated=${updates.size}")
            }
        }
    }

    private var lastBoundContext: android.content.Context? = null

    override fun onViewAttachedToWindow(holder: ViewHolder) {
        super.onViewAttachedToWindow(holder)
        lastBoundContext = holder.itemView.context.applicationContext
    }

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        attachedRecyclerView = recyclerView
        // onDetached 里 cancel 后 SupervisorJob 不可复用，重建作用域避免后续 preload 静默失效。
        if (!adapterScope.isActive) {
            adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        }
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
        super.onDetachedFromRecyclerView(recyclerView)
        adapterScope.cancel()
        adapterScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    }

    private fun iconCacheKey(name: String, type: Int): String = "$type|$name"
}

