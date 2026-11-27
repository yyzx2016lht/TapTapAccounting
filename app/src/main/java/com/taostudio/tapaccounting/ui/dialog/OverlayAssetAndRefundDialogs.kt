package com.taostudio.tapaccounting.ui.dialog

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.bumptech.glide.load.resource.bitmap.CircleCrop
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.BillColors
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Asset
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Locale

private sealed class AssetPickerItem {
    data class AssetItem(val asset: Asset) : AssetPickerItem()
    data class ArchivedGroup(val count: Int, val expanded: Boolean) : AssetPickerItem()
    object ClearItem : AssetPickerItem()
}

/** 转义 SQL LIKE 通配符（\ % _），保证关键字搜索与原来的字面量 contains 行为一致 */
internal fun escapeLikeWildcards(raw: String): String =
    raw.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")

/**
 * 资产 / 退款相关 Overlay 对话框实现。
 * 由 [OverlayDialogs] 对外暴露同名 facade，本对象只做实现。
 */
internal object OverlayAssetAndRefundDialogs {

    fun showGridAssetPicker(
        ctx: Context,
        currentSelectionText: String,
        title: String,
        assetFilter: ((Asset) -> Boolean)? = null,
        allowClear: Boolean = true,
        onCancel: (() -> Unit)? = null,
        onConfirm: (String) -> Unit
    ) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val view = LayoutInflater.from(themeContext).inflate(R.layout.dialog_asset_picker, null)
        view.findViewById<TextView>(R.id.tv_asset_picker_title).text = title
        view.findViewById<Button>(R.id.btn_confirm_asset)?.visibility = View.GONE
        val dialog = AlertDialog.Builder(themeContext).setView(view).create()
        dialog.setOnCancelListener { onCancel?.invoke() }
        val rv = view.findViewById<RecyclerView>(R.id.rv_assets)
        var currentSelection = currentSelectionText
        var archivedExpanded = false

        val pickerItems = mutableListOf<AssetPickerItem>()
        var activePickerAssets = emptyList<Asset>()
        var archivedPickerAssets = emptyList<Asset>()

        fun rebuildPickerItems() {
            pickerItems.clear()
            activePickerAssets.forEach { pickerItems.add(AssetPickerItem.AssetItem(it)) }
            if (archivedPickerAssets.isNotEmpty()) {
                pickerItems.add(AssetPickerItem.ArchivedGroup(archivedPickerAssets.size, archivedExpanded))
                if (archivedExpanded) {
                    archivedPickerAssets.forEach { pickerItems.add(AssetPickerItem.AssetItem(it)) }
                }
            }
            // 常驻「不选资产」清空项：始终排在资产列表最后
            if (allowClear) {
                pickerItems.add(AssetPickerItem.ClearItem)
            }
        }

        val adapter = object : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
            init { setHasStableIds(true) }
            inner class AssetVH(v: View) : RecyclerView.ViewHolder(v)

            override fun getItemId(position: Int): Long {
                return when (val item = pickerItems[position]) {
                    is AssetPickerItem.AssetItem -> item.asset.id
                    is AssetPickerItem.ArchivedGroup -> Long.MIN_VALUE + item.count
                    is AssetPickerItem.ClearItem -> Long.MAX_VALUE
                }
            }

            override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): AssetVH {
                val v = LayoutInflater.from(ctx).inflate(R.layout.item_asset_grid, parent, false)
                return AssetVH(v)
            }

            override fun getItemCount() = pickerItems.size

            override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
                val item = pickerItems[position]
                val tv = holder.itemView.findViewById<TextView>(R.id.tv_asset_name)
                val tvType = holder.itemView.findViewById<TextView?>(R.id.tv_asset_type)
                val iv = holder.itemView.findViewById<ImageView>(R.id.iv_asset_icon)

                when (item) {
                    is AssetPickerItem.ArchivedGroup -> {
                        tv.text = if (item.expanded) ctx.getString(R.string.collapse_assets) else ctx.getString(R.string.archived_assets)
                        tvType?.text = ctx.getString(R.string.count_format, item.count)
                        tvType?.visibility = View.VISIBLE
                        tv.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                        holder.itemView.alpha = 0.92f
                        iv.colorFilter = null
                        iv.setImageResource(R.drawable.ic_backup_folder_action)
                        iv.alpha = 0.72f
                        holder.itemView.setOnClickListener {
                            archivedExpanded = !archivedExpanded
                            rebuildPickerItems()
                            notifyDataSetChanged()
                        }
                    }
                    is AssetPickerItem.ClearItem -> {
                        tv.text = ctx.getString(R.string.clear_asset)
                        tvType?.visibility = View.GONE
                        tv.setTextColor(ContextCompat.getColor(ctx, R.color.text_secondary))
                        holder.itemView.alpha = 1f
                        iv.setImageResource(R.drawable.ic_close_small)
                        iv.alpha = 0.85f
                        iv.colorFilter = PorterDuffColorFilter(
                            ContextCompat.getColor(ctx, R.color.text_tertiary),
                            PorterDuff.Mode.SRC_IN
                        )
                        holder.itemView.setOnClickListener {
                            onConfirm("")
                            dialog.dismiss()
                        }
                    }
                    is AssetPickerItem.AssetItem -> {
                        val asset = item.asset
                        tv.text = asset.name
                        tvType?.text = if (asset.isArchived) ctx.getString(R.string.archived) else ""
                        tvType?.visibility = if (asset.isArchived) View.VISIBLE else View.GONE
                        tv.setTextColor(if (asset.name == currentSelection) ContextCompat.getColor(ctx, R.color.brand_primary) else ContextCompat.getColor(ctx, R.color.text_primary))
                        holder.itemView.alpha = when {
                            asset.name == currentSelection -> 1f
                            asset.isArchived -> 0.72f
                            else -> 0.85f
                        }
                        iv.colorFilter = null
                        iv.alpha = if (asset.isArchived) 0.76f else 1f

                        if (asset.icon.isNotEmpty()) {
                            Glide.with(ctx)
                                .load(asset.icon)
                                .transform(CircleCrop())
                                .diskCacheStrategy(DiskCacheStrategy.AUTOMATIC)
                                .into(iv)
                        } else {
                            iv.setImageResource(R.mipmap.ic_launcher_round)
                        }

                        holder.itemView.setOnClickListener {
                            currentSelection = asset.name
                            onConfirm(currentSelection)
                            dialog.dismiss()
                        }
                    }
                }
            }
        }

        rv.layoutManager = GridLayoutManager(ctx, 5)
        rv.adapter = adapter

        // 长按拖拽排序
        val touchHelper = ItemTouchHelper(
            object : ItemTouchHelper.SimpleCallback(
                ItemTouchHelper.UP or
                ItemTouchHelper.DOWN or
                ItemTouchHelper.LEFT or
                ItemTouchHelper.RIGHT, 0
            ) {
                override fun onMove(rv: RecyclerView, vh: RecyclerView.ViewHolder, target: RecyclerView.ViewHolder): Boolean {
                    val from = vh.adapterPosition
                    val to = target.adapterPosition
                    if (from == RecyclerView.NO_POSITION ||
                        to == RecyclerView.NO_POSITION ||
                        from == to
                    ) return false
                    if (pickerItems.getOrNull(from) !is AssetPickerItem.AssetItem ||
                        pickerItems.getOrNull(to) !is AssetPickerItem.AssetItem
                    ) return false
                    val moved = pickerItems.removeAt(from)
                    pickerItems.add(to, moved)
                    adapter.notifyItemMoved(from, to)
                    return true
                }

                override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

                override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                    super.onSelectedChanged(viewHolder, actionState)
                    if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                        viewHolder?.itemView?.alpha = 0.7f
                        viewHolder?.itemView?.scaleX = 1.1f
                        viewHolder?.itemView?.scaleY = 1.1f
                    }
                }

                override fun clearView(rv: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                    super.clearView(rv, viewHolder)
                    val item = pickerItems.getOrNull(viewHolder.adapterPosition)
                    val asset = (item as? AssetPickerItem.AssetItem)?.asset
                    viewHolder.itemView.alpha = when {
                        asset?.name == currentSelection -> 1f
                        asset?.isArchived == true -> 0.72f
                        else -> 0.85f
                    }
                    viewHolder.itemView.scaleX = 1f
                    viewHolder.itemView.scaleY = 1f
                    // 拖拽释放后批量保存新的 pickerSortOrder（独立于资产页 sortOrder）
                    CoroutineScope(Dispatchers.IO).launch {
                        val db = AppDatabase.getDatabase(ctx)
                        pickerItems.mapNotNull { (it as? AssetPickerItem.AssetItem)?.asset }
                            .forEachIndexed { idx, asset ->
                            db.assetDao().updatePickerSortOrder(asset.id, idx + 1)
                        }
                    }
                }
            }
        )
        touchHelper.attachToRecyclerView(rv)

        CoroutineScope(Dispatchers.Main).launch {
            val assets = withContext(Dispatchers.IO) { AppDatabase.getDatabase(ctx).assetDao().getAllAssetsListForPicker() }
            val filteredAssets = if (assetFilter == null) assets else assets.filter(assetFilter)
            activePickerAssets = filteredAssets.filterNot { it.isArchived }
            archivedPickerAssets = filteredAssets.filter { it.isArchived }
            rebuildPickerItems()
            adapter.notifyDataSetChanged()
            OverlayDialogs.applyBottomPickerEnterAnimation(dialog, view, rv)
            OverlayDialogs.showStyledDialog(
                dialog = dialog,
                ctx = ctx,
                widthRatio = 0.9f,
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
                y = (56 * ctx.resources.displayMetrics.density).toInt(),
                clearDecorPadding = true
            )
        }
    }

    /**
     * 弹出"选择退款来源账单"对话框。
     * 默认列表为全部账本、支出（非退款）、近 180 天，按时间倒序；
     * 搜索关键字一旦有关键词就不限时，直接查整个账本历史；
     * 共享账本中仅保留自己创建的账单（别人的账单退款时会报"只能编辑自己创建的共享账单"）。
     *
     * @param onConfirm 用户确认选择后的回调，参数为选中的支出账单
     */
    fun showRefundBillPickerDialog(
        ctx: Context,
        onConfirm: (Bill) -> Unit,
        onDismiss: (() -> Unit)? = null,
        showUnlink: Boolean = false,
        onUnlink: (() -> Unit)? = null,
        afterTimeMillis: Long = System.currentTimeMillis() - 180L * 24 * 60 * 60 * 1000,
        defaultLimit: Int = 60,
        enableScrollPagination: Boolean = true,
        footerHintText: String? = null,
    ) {
        val themeContext = ContextThemeWrapper(ctx, R.style.Theme_TapAccounting)
        val scope = CoroutineScope(Dispatchers.Main)
        val pageSize = defaultLimit.coerceAtLeast(1)
        // 默认列表近 180 天；搜索时 queryAfter 归 0 查全历史。
        val afterTime = afterTimeMillis

        scope.launch(Dispatchers.IO) {
            val db = AppDatabase.getDatabase(ctx)
            val firstPage = db.billDao().getRefundCandidateBillsPage(
                keyword = "",
                afterTime = afterTime,
                limit = pageSize,
                offset = 0
            )

            withContext(Dispatchers.Main) {
                fun normalizedTimeMillis(rawTime: Long): Long {
                    // 兼容历史秒级时间戳，统一转成毫秒再展示，避免列表看起来"乱序"。
                    return if (rawTime in 1..9_999_999_999L) rawTime * 1000L else rawTime
                }

                if (firstPage.isEmpty()) {
                    Toast.makeText(ctx, ctx.getString(R.string.no_refundable_bills), Toast.LENGTH_SHORT).show()
                    onDismiss?.invoke()
                    return@withContext
                }

                val df = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                val dp = ctx.resources.displayMetrics.density

                // —— 外层容器：暖纸卡片 ——
                val container = LinearLayout(themeContext).apply {
                    orientation = LinearLayout.VERTICAL
                    background = ContextCompat.getDrawable(
                        themeContext, R.drawable.bg_overlay_accounting_panel)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.MATCH_PARENT)
                }

                // —— 标题区 ——
                val tvTitle = TextView(themeContext).apply {
                    text = ctx.getString(R.string.refund_source_bill_title)
                    textSize = 16f
                    setTypeface(null, Typeface.BOLD)
                    setTextColor(themeContext.getColor(R.color.text_primary))
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT).also {
                        it.setMargins(0, (18 * dp).toInt(), 0, (14 * dp).toInt())
                    }
                }
                container.addView(tvTitle)

                // —— 标题下细线 ——
                container.addView(View(themeContext).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 1)
                    setBackgroundColor(themeContext.getColor(R.color.divider_soft))
                })

                // —— 搜索框（带圆角背景） ——
                val searchContainer = FrameLayout(themeContext).apply {
                    val dp12 = (12 * dp).toInt()
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT).also {
                        it.setMargins(dp12, dp12, dp12, (4 * dp).toInt())
                    }
                }
                val searchBg = GradientDrawable().apply {
                    setColor(themeContext.getColor(R.color.surface_slot))
                    cornerRadius = (12 * dp)
                }
                val etSearch = EditText(themeContext).apply {
                    hint = ctx.getString(R.string.search_category_or_remark)
                    textSize = 13f
                    maxLines = 1
                    setTextColor(themeContext.getColor(R.color.text_primary))
                    setHintTextColor(themeContext.getColor(R.color.text_tertiary))
                    inputType = InputType.TYPE_CLASS_TEXT
                    background = searchBg
                    val dp10 = (10 * dp).toInt()
                    val dp14 = (14 * dp).toInt()
                    setPadding(dp14, dp10, dp14, dp10)
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.WRAP_CONTENT)
                }
                searchContainer.addView(etSearch)
                container.addView(searchContainer)

                // —— 滚动列表（height=1 占满剩余空间） ——
                val scrollView = ScrollView(themeContext).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
                }
                val listLayout = LinearLayout(themeContext).apply {
                    orientation = LinearLayout.VERTICAL
                    val dp4 = (4 * dp).toInt()
                    setPadding(0, dp4, 0, dp4)
                }
                scrollView.addView(listLayout)
                container.addView(scrollView)

                if (!footerHintText.isNullOrBlank()) {
                    container.addView(TextView(themeContext).apply {
                        text = footerHintText
                        textSize = 11.5f
                        gravity = Gravity.CENTER
                        setTextColor(themeContext.getColor(R.color.text_tertiary))
                        val dp12 = (12 * dp).toInt()
                        val dp6 = (6 * dp).toInt()
                        setPadding(dp12, dp6, dp12, dp6)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    })
                }

                // —— 按钮区上细线 ——
                container.addView(View(themeContext).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, 1)
                    setBackgroundColor(themeContext.getColor(R.color.divider_soft))
                })

                var selectedBill: Bill? = null

                // —— 分页/搜索状态 ——
                val loadedBills = mutableListOf<Bill>()
                val loadedIds = HashSet<Long>()
                var reachedEnd = firstPage.size < pageSize
                var isQuerying = false
                var queryGeneration = 0
                var activeKeyword = ""
                var searchJob: Job? = null

                // —— 构建/刷新列表函数（关键字过滤已在 SQL 完成，这里只渲染已加载数据） ——
                fun renderList() {
                    listLayout.removeAllViews()

                    if (selectedBill != null && loadedBills.none { it.id == selectedBill!!.id }) {
                        selectedBill = null
                    }

                    if (loadedBills.isEmpty()) {
                        listLayout.addView(TextView(themeContext).apply {
                            text = if (activeKeyword.isNotBlank()) {
                                ctx.getString(R.string.no_matching_bill)
                            } else {
                                ctx.getString(R.string.no_matching_bill) + "\n" +
                                    (footerHintText ?: ctx.getString(R.string.refund_picker_recent_hint))
                            }
                            textSize = 13f
                            gravity = Gravity.CENTER
                            setTextColor(ContextCompat.getColor(ctx, R.color.text_tertiary))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT).also {
                                it.setMargins(0, (24 * dp).toInt(), 0, (24 * dp).toInt())
                            }
                        })
                        return
                    }

                    val radioButtons = mutableListOf<RadioButton>()
                    val brandColor = themeContext.getColor(R.color.brand_primary)
                    val radioTint = ColorStateList(
                        arrayOf(
                            intArrayOf(android.R.attr.state_checked),
                            intArrayOf()
                        ),
                        intArrayOf(brandColor, themeContext.getColor(R.color.text_tertiary))
                    )

                    loadedBills.forEachIndexed { index, bill ->
                        val isSelected = (selectedBill?.id == bill.id)

                        // 选中高亮背景
                        val itemBg = if (isSelected)
                            ColorDrawable(themeContext.getColor(R.color.brand_primary_soft))
                        else
                            ColorDrawable(Color.TRANSPARENT)

                        val itemLayout = LinearLayout(themeContext).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            background = itemBg
                            val dpH  = (14 * dp).toInt()
                            val dpLR = (16 * dp).toInt()
                            setPadding(dpLR, dpH, dpLR, dpH)
                            isClickable = true
                            isFocusable = true
                        }

                        val rb = RadioButton(themeContext).apply {
                            id = View.generateViewId()
                            isChecked = isSelected
                            buttonTintList = radioTint
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT)
                        }
                        radioButtons.add(rb)

                        val textLayout = LinearLayout(themeContext).apply {
                            orientation = LinearLayout.VERTICAL
                            layoutParams = LinearLayout.LayoutParams(0,
                                LinearLayout.LayoutParams.WRAP_CONTENT, 1f).also {
                                it.marginStart = (10 * dp).toInt()
                                it.marginEnd = (8 * dp).toInt()
                            }
                        }

                        val tvCat = TextView(themeContext).apply {
                            text = bill.categoryName.ifEmpty { ctx.getString(R.string.uncategorized) }
                            textSize = 14f
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(themeContext.getColor(R.color.text_primary))
                        }

                        val detailSb = StringBuilder(df.format(java.util.Date(normalizedTimeMillis(bill.time))))
                        if (bill.bookName.isNotEmpty()) detailSb.append(" · ${bill.bookName}")
                        if (bill.accountName.isNotEmpty()) detailSb.append(" · ${bill.accountName}")
                        if (bill.remark.isNotEmpty())      detailSb.append(" · ${bill.remark}")
                        val tvDetail = TextView(themeContext).apply {
                            text = detailSb.toString()
                            textSize = 11.5f
                            maxLines = 1
                            ellipsize = TextUtils.TruncateAt.END
                            setTextColor(themeContext.getColor(R.color.text_secondary))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT).also {
                                it.topMargin = (3 * dp).toInt()
                            }
                        }

                        val formattedAmt = AmountFormatHelper.formatAmount(bill.amount)
                        val tvAmount = TextView(themeContext).apply {
                            text = if (bill.currency.equals("CNY", ignoreCase = true)) {
                                "-¥$formattedAmt"
                            } else {
                                "-$formattedAmt ${bill.currency}"
                            }
                            textSize = 15f
                            fontFeatureSettings = "tnum"
                            setTypeface(null, Typeface.BOLD)
                            setTextColor(BillColors.expense)
                            gravity = Gravity.END
                        }

                        textLayout.addView(tvCat)
                        textLayout.addView(tvDetail)
                        itemLayout.addView(rb)
                        itemLayout.addView(textLayout)
                        itemLayout.addView(tvAmount)

                        val clickAction = {
                            val wasChecked = rb.isChecked
                            radioButtons.forEach { it.isChecked = false }
                            rb.isChecked = !wasChecked
                            selectedBill = if (rb.isChecked) bill else null
                            // 刷新高亮
                            renderList()
                        }
                        itemLayout.setOnClickListener { clickAction() }
                        rb.setOnClickListener {
                            val isNowChecked = rb.isChecked
                            radioButtons.filter { it != rb }.forEach { it.isChecked = false }
                            selectedBill = if (isNowChecked) bill else null
                            renderList()
                        }

                        listLayout.addView(itemLayout)

                        // 分隔线（选中行不加，视觉上更整洁）
                        if (index < loadedBills.size - 1 && !isSelected) {
                            listLayout.addView(View(themeContext).apply {
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT, 1).also {
                                    it.marginStart = (56 * dp).toInt()
                                    it.marginEnd   = (16 * dp).toInt()
                                }
                                setBackgroundColor(themeContext.getColor(R.color.divider_soft))
                            })
                        }
                    }

                    // 到底提示：仅默认窗口模式且未固定底部 footerHintText 时提示，搜索已查全历史不提示。
                    if (footerHintText.isNullOrBlank() && reachedEnd && loadedBills.isNotEmpty() && activeKeyword.isBlank()) {
                        listLayout.addView(TextView(themeContext).apply {
                            text = ctx.getString(R.string.refund_picker_recent_hint)
                            textSize = 12f
                            gravity = Gravity.CENTER
                            setTextColor(ContextCompat.getColor(ctx, R.color.text_tertiary))
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT).also {
                                it.setMargins(0, (12 * dp).toInt(), 0, (12 * dp).toInt())
                            }
                        })
                    }
                }

                // —— 分页加载：reset=true 从第一页重查（搜索），false 滚动加载下一页 ——
                fun loadPage(reset: Boolean) {
                    if (!reset) {
                        if ((!enableScrollPagination && activeKeyword.isBlank()) || isQuerying || reachedEnd) return
                    }
                    val generation = ++queryGeneration
                    isQuerying = true
                    val keyword = escapeLikeWildcards(activeKeyword)
                    val offset = if (reset) 0 else loadedBills.size
                    // 有关键词就不限时（afterTime=0 走全历史），空关键词走默认窗口。
                    val queryAfter = if (activeKeyword.isBlank()) afterTime else 0L
                    scope.launch(Dispatchers.IO) {
                        // 纯文本关键词跳过 PRINTF/CAST(amount) 全表格式化（见 BillDao 注释与路由）。
                        val page = if (com.taostudio.tapaccounting.logic.BillSearchQueryRouter.matchesAmountQuery(activeKeyword)) {
                            db.billDao().getRefundCandidateBillsPageWithAmount(
                                keyword = keyword,
                                afterTime = queryAfter,
                                limit = pageSize,
                                offset = offset
                            )
                        } else {
                            db.billDao().getRefundCandidateBillsPage(
                                keyword = keyword,
                                afterTime = queryAfter,
                                limit = pageSize,
                                offset = offset
                            )
                        }
                        withContext(Dispatchers.Main) {
                            // 过期响应（期间又触发了搜索/刷新）直接丢弃
                            if (generation != queryGeneration) return@withContext
                            isQuerying = false
                            if (reset) {
                                loadedBills.clear()
                                loadedIds.clear()
                            }
                            for (b in page) {
                                if (loadedIds.add(b.id)) loadedBills.add(b)
                            }
                            reachedEnd = page.size < pageSize
                            renderList()
                        }
                    }
                }

                // 初始渲染第一页
                loadedBills.addAll(firstPage)
                firstPage.forEach { loadedIds.add(it.id) }
                renderList()

                // 滚动到底部附近自动加载下一页
                scrollView.setOnScrollChangeListener { _, _, scrollY, _, _ ->
                    val child = scrollView.getChildAt(0) ?: return@setOnScrollChangeListener
                    if (scrollY + scrollView.height >= child.height - (120 * dp).toInt()) {
                        loadPage(reset = false)
                    }
                }

                // 监听搜索框输入：debounce 后直接查库，命中整个账本历史
                etSearch.addTextChangedListener(object : TextWatcher {
                    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                    override fun afterTextChanged(s: android.text.Editable?) {
                        val keyword = s?.toString()?.trim().orEmpty()
                        if (keyword == activeKeyword) return
                        activeKeyword = keyword
                        searchJob?.cancel()
                        searchJob = scope.launch {
                            delay(250)
                            loadPage(reset = true)
                        }
                    }
                })

                // —— 按钮行：完整触控高度与底部安全留白 ——
                val btnRow = LinearLayout(themeContext).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER
                    val dp16 = (16 * dp).toInt()
                    val dp12 = (12 * dp).toInt()
                    setPadding(dp16, dp12, dp16, dp16)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT)
                }

                try {
                    val alertDialog = AlertDialog.Builder(themeContext)
                        .setView(container)
                        .create()

                    // 公共按钮背景：填充色圆角，无描边
                    fun makeBtnBg(fillColor: Int) = GradientDrawable().apply {
                        setColor(fillColor)
                        cornerRadius = (14 * dp)
                    }

                    val btnCancel = Button(themeContext).apply {
                        text = ctx.getString(R.string.cancel)
                        textSize = 14f
                        setTextColor(themeContext.getColor(R.color.dialog_button_cancel_text))
                        background = makeBtnBg(themeContext.getColor(R.color.surface_slot))
                        layoutParams = LinearLayout.LayoutParams(
                            0, (44 * dp).toInt(), 1f).also {
                            it.marginEnd = (6 * dp).toInt()
                        }
                        setPadding(0, 0, 0, 0)
                        isAllCaps = false
                        setOnClickListener { alertDialog.dismiss() }
                    }
                    var confirmed = false
                    if (onDismiss != null) {
                        alertDialog.setOnDismissListener {
                            if (!confirmed) onDismiss.invoke()
                        }
                    }
                    if (showUnlink && onUnlink != null) {
                        val btnUnlink = Button(themeContext).apply {
                            text = ctx.getString(R.string.refund_unlink)
                            textSize = 14f
                            setTextColor(themeContext.getColor(R.color.danger_color))
                            background = makeBtnBg(themeContext.getColor(R.color.expense_soft))
                            layoutParams = LinearLayout.LayoutParams(
                                0, (44 * dp).toInt(), 1f).also {
                                it.marginStart = (6 * dp).toInt()
                                it.marginEnd = (6 * dp).toInt()
                            }
                            setPadding(0, 0, 0, 0)
                            isAllCaps = false
                            setOnClickListener {
                                confirmed = true
                                alertDialog.dismiss()
                                onUnlink()
                            }
                        }
                        btnRow.addView(btnUnlink)
                    }
                    val btnConfirm = Button(themeContext).apply {
                        text = ctx.getString(R.string.confirm)
                        textSize = 14f
                        setTextColor(themeContext.getColor(R.color.on_brand_primary))
                        setTypeface(null, Typeface.BOLD)
                        background = makeBtnBg(themeContext.getColor(R.color.brand_primary))
                        layoutParams = LinearLayout.LayoutParams(
                            0, (44 * dp).toInt(), 1f).also {
                            it.marginStart = (6 * dp).toInt()
                        }
                        setPadding(0, 0, 0, 0)
                        isAllCaps = false
                        setOnClickListener {
                            val chosen = selectedBill
                            if (chosen == null) {
                                Toast.makeText(ctx, ctx.getString(R.string.please_select_bill), Toast.LENGTH_SHORT).show()
                            } else {
                                confirmed = true
                                alertDialog.dismiss()
                                onConfirm(chosen)
                            }
                        }
                    }
                    btnRow.addView(btnCancel)
                    btnRow.addView(btnConfirm)
                    container.addView(btnRow)
                    EdgeToEdgeInsets.applyBottomNavInsets(container)

                    val targetHeight = (ctx.resources.displayMetrics.heightPixels * 0.58f).toInt()
                    OverlayDialogs.showStyledDialog(
                        dialog = alertDialog,
                        ctx = ctx,
                        widthRatio = 0.88f,
                        height = targetHeight
                    )
                } catch (e: Exception) {
                    android.util.Log.e("OverlayDialogs", "showRefundBillPickerDialog show failed", e)
                }
            }
        }
    }
}
