package com.taostudio.tapaccounting.ui.dialog

import android.annotation.SuppressLint
import android.app.Dialog
import android.content.Context
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager.BadTokenException
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.viewscope.LedgerBookSelection
import com.taostudio.tapaccounting.viewscope.LedgerMemberScope
import com.taostudio.tapaccounting.viewscope.LedgerViewScope
import com.taostudio.tapaccounting.viewscope.ResolvedLedgerViewScope
import com.taostudio.tapaccounting.viewscope.ViewBookOption

/**
 * 查看范围。普通对话框，不用 BottomSheet。
 * 窗口贴在屏幕底部，高度接近统计筛选面板，不超过可用区域的大约七成。
 * 重置 / 应用范围固定在窗口底部，账本列表在中间滚动。
 * 默认单选：点账本或快捷范围直接生效并关闭；长按账本或点「多选」进入多选，由「应用范围」提交。
 */
object LedgerViewScopeDialog {

    fun show(
        context: Context,
        current: ResolvedLedgerViewScope,
        onConfirm: (LedgerViewScope) -> Unit
    ) {
        // 与筛选弹窗共用 StatsBottomSheetHost 全宽贴底外壳：透明无边距窗口 + 底部 0.80 高度 +
        // 仅底部操作栏一次 navInsets + 顶部把手下拉关闭，保证左右两张弹窗形状 100% 一致。
        val view = LayoutInflater.from(context).inflate(R.layout.dialog_ledger_view_scope, null, false)
        var dialogRef: Dialog? = null
        ScopeController(context, view, current) { scope ->
            onConfirm(scope)
            runCatching { dialogRef?.dismiss() }
        }.bind(onClose = { runCatching { dialogRef?.dismiss() } })
        val dialog = StatsBottomSheetHost.show(
            context = context,
            contentView = view,
            dragHeader = view.findViewById(R.id.layout_scope_drag_header),
            bottomActions = view.findViewById<View>(R.id.layout_scope_actions),
            heightRatio = StatsBottomSheetHost.SHEET_HEIGHT_RATIO
        )
        dialogRef = dialog
        if (dialog == null) {
            // show() 内部已吞掉 BadToken/IllegalState 并返回 null，这里无需再抛。
        }
    }
}

private class ScopeController(
    private val context: Context,
    private val view: View,
    private val current: ResolvedLedgerViewScope,
    private val onConfirm: (LedgerViewScope) -> Unit
) {
    private val activeBooks = current.availableBooks.filterNot { it.isCollapsed }
    private val collapsedBooks = current.availableBooks.filter { it.isCollapsed }
    private val selectedIds = current.selectedBooks.mapTo(linkedSetOf()) { it.id }
    private var memberScope = current.scope.members
    private var collapsedExpanded = false
    private var multiSelect = current.selectedBooks.size > 1

    fun bind(onClose: () -> Unit) {
        val rvBooks = view.findViewById<RecyclerView>(R.id.rv_scope_books)
        val summary = view.findViewById<TextView>(R.id.tv_scope_selection_summary)
        val btnMulti = view.findViewById<TextView>(R.id.btn_scope_multi)
        val btnMine = view.findViewById<MaterialButton>(R.id.btn_scope_mine)
        val btnPersonal = view.findViewById<MaterialButton>(R.id.btn_scope_personal)
        val btnAll = view.findViewById<MaterialButton>(R.id.btn_scope_all)
        val btnEveryone = view.findViewById<TextView>(R.id.btn_scope_everyone)
        val btnOnlyMine = view.findViewById<TextView>(R.id.btn_scope_only_mine)

        lateinit var adapter: BookAdapter

        fun consideredBooks(): List<ViewBookOption> =
            if (collapsedExpanded) current.availableBooks else activeBooks

        fun effectiveSelectedIds(): Set<Long> {
            val visible = consideredBooks().mapTo(hashSetOf()) { it.id }
            return selectedIds.filterTo(linkedSetOf()) { it in visible }
        }

        fun rows(): List<BookRow> = buildList {
            activeBooks.forEach { add(BookRow.Book(it, it.id in selectedIds, multiSelect)) }
            if (collapsedBooks.isNotEmpty()) {
                add(BookRow.CollapsedToggle(collapsedBooks.size, collapsedExpanded))
                if (collapsedExpanded) {
                    collapsedBooks.forEach { add(BookRow.Book(it, it.id in selectedIds, multiSelect)) }
                }
            }
        }

        fun confirm(chosen: Set<Long>) {
            if (chosen.isEmpty()) {
                Toast.makeText(context, "请至少选择一个账本", Toast.LENGTH_SHORT).show()
                return
            }
            val defaultIds = activeBooks.mapTo(hashSetOf()) { it.id }
            val books = if (chosen == defaultIds) {
                LedgerBookSelection.All
            } else {
                LedgerBookSelection.Selected(chosen)
            }
            onConfirm(LedgerViewScope(books, memberScope))
        }

        fun paintMemberToggle() {
            val everyone = memberScope == LedgerMemberScope.EVERYONE
            btnEveryone.setBackgroundResource(
                if (everyone) R.drawable.bg_stats_segmented_selected
                else R.drawable.bg_stats_segmented_unselected
            )
            btnOnlyMine.setBackgroundResource(
                if (everyone) R.drawable.bg_stats_segmented_unselected
                else R.drawable.bg_stats_segmented_selected
            )
            btnEveryone.setTextColor(context.getColor(
                if (everyone) R.color.stats_segmented_text_active
                else R.color.stats_segmented_text_inactive
            ))
            btnOnlyMine.setTextColor(context.getColor(
                if (everyone) R.color.stats_segmented_text_inactive
                else R.color.stats_segmented_text_active
            ))
        }

        fun paint() {
            val considered = consideredBooks()
            val effective = effectiveSelectedIds()
            val allIds = considered.mapTo(linkedSetOf()) { it.id }
            val personalIds = considered.filterNot { it.isShared }.mapTo(linkedSetOf()) { it.id }
            val allSelected = allIds.isNotEmpty() && effective == allIds
            btnMine.isChecked = allSelected && memberScope == LedgerMemberScope.MINE
            btnAll.isChecked = allSelected && memberScope == LedgerMemberScope.EVERYONE
            btnPersonal.isChecked = !btnMine.isChecked && personalIds.isNotEmpty() &&
                effective == personalIds && memberScope == LedgerMemberScope.MINE
            val memberLabel = if (memberScope == LedgerMemberScope.MINE) "仅我" else "全部成员"
            summary.text = if (multiSelect) {
                "已选 ${effective.size} 个 · $memberLabel"
            } else {
                "点击切换 · 长按多选 · $memberLabel"
            }
            btnMulti.text = if (multiSelect) "完成多选" else "多选"
            paintMemberToggle()
            adapter.submit(rows())
        }

        fun select(bookIds: Set<Long>, members: LedgerMemberScope) {
            selectedIds.clear()
            selectedIds.addAll(bookIds)
            memberScope = members
            if (multiSelect) paint() else confirm(effectiveSelectedIds())
        }

        fun toggle(book: ViewBookOption) {
            if (!selectedIds.add(book.id)) selectedIds.remove(book.id)
        }

        adapter = BookAdapter(
            onToggleCollapsed = {
                collapsedExpanded = !collapsedExpanded
                paint()
            },
            onTapBook = { book ->
                if (multiSelect) {
                    toggle(book)
                    paint()
                } else {
                    confirm(setOf(book.id))
                }
            },
            onLongPressBook = { book ->
                if (multiSelect) {
                    toggle(book)
                } else {
                    multiSelect = true
                    selectedIds.add(book.id)
                }
                paint()
            }
        )
        btnMulti.setOnClickListener {
            multiSelect = !multiSelect
            paint()
        }
        rvBooks.layoutManager = LinearLayoutManager(context)
        rvBooks.adapter = adapter
        rvBooks.itemAnimator = null

        btnMine.setOnClickListener {
            select(consideredBooks().mapTo(linkedSetOf()) { it.id }, LedgerMemberScope.MINE)
        }
        btnPersonal.setOnClickListener {
            val personalIds = consideredBooks().filterNot { it.isShared }.mapTo(linkedSetOf()) { it.id }
            if (personalIds.isEmpty()) {
                Toast.makeText(context, "当前没有个人账本", Toast.LENGTH_SHORT).show()
            } else {
                select(personalIds, LedgerMemberScope.MINE)
            }
        }
        btnAll.setOnClickListener {
            select(consideredBooks().mapTo(linkedSetOf()) { it.id }, LedgerMemberScope.EVERYONE)
        }
        btnEveryone.setOnClickListener {
            memberScope = LedgerMemberScope.EVERYONE
            paint()
        }
        btnOnlyMine.setOnClickListener {
            memberScope = LedgerMemberScope.MINE
            paint()
        }
        view.findViewById<View>(R.id.btn_scope_close).setOnClickListener { onClose() }
        view.findViewById<View>(R.id.btn_scope_reset).setOnClickListener {
            collapsedExpanded = false
            multiSelect = true
            select(activeBooks.mapTo(linkedSetOf()) { it.id }, LedgerMemberScope.EVERYONE)
        }
        view.findViewById<View>(R.id.btn_scope_confirm).setOnClickListener {
            confirm(effectiveSelectedIds())
        }

        paint()
    }
}

private sealed interface BookRow {
    data class Book(val book: ViewBookOption, val selected: Boolean, val multiSelect: Boolean) : BookRow
    data class CollapsedToggle(val count: Int, val expanded: Boolean) : BookRow
}

private class BookAdapter(
    private val onToggleCollapsed: () -> Unit,
    private val onTapBook: (ViewBookOption) -> Unit,
    private val onLongPressBook: (ViewBookOption) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    private var rows: List<BookRow> = emptyList()

    fun submit(next: List<BookRow>) {
        rows = next
        notifyDataSetChanged()
    }

    override fun getItemCount(): Int = rows.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val item = LayoutInflater.from(parent.context).inflate(R.layout.item_book_picker, parent, false)
        return object : RecyclerView.ViewHolder(item) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val itemView = holder.itemView
        val name = itemView.findViewById<TextView>(R.id.tv_book_name)
        val icon = itemView.findViewById<ImageView>(R.id.iv_book_icon)
        val mark = itemView.findViewById<ImageView>(R.id.iv_book_selected)
        val context = itemView.context
        when (val row = rows[position]) {
            is BookRow.CollapsedToggle -> {
                name.text = "已收纳账本（${row.count}）"
                name.setTextColor(context.getColor(R.color.text_secondary))
                icon.setImageResource(R.drawable.ic_backup_folder_action)
                icon.alpha = 0.72f
                mark.setImageResource(R.drawable.ic_chevron_down_small)
                mark.rotation = if (row.expanded) 180f else 0f
                mark.visibility = View.VISIBLE
                itemView.setBackgroundResource(R.drawable.bg_book_item_normal)
                itemView.contentDescription = if (row.expanded) "收起已收纳账本" else "展开已收纳账本"
                itemView.setOnClickListener { onToggleCollapsed() }
                itemView.setOnLongClickListener(null)
                itemView.isLongClickable = false
            }
            is BookRow.Book -> {
                name.text = if (row.book.isShared) "${row.book.name}  · 共享" else row.book.name
                icon.setImageResource(R.drawable.ic_switch_book)
                mark.rotation = 0f
                bindSelected(itemView, name, icon, mark, row)
                itemView.setOnClickListener { onTapBook(row.book) }
                itemView.setOnLongClickListener {
                    onLongPressBook(row.book)
                    true
                }
            }
        }
    }

    private fun bindSelected(
        itemView: View,
        name: TextView,
        icon: ImageView,
        mark: ImageView,
        row: BookRow.Book
    ) {
        val context = itemView.context
        val selected = row.selected
        name.setTextColor(context.getColor(
            if (selected) R.color.brand_primary else R.color.text_primary
        ))
        icon.alpha = if (selected) 1f else 0.75f
        mark.setImageResource(
            if (selected) R.drawable.ic_book_selected_check else R.drawable.ic_book_unselected_box
        )
        mark.visibility = if (selected || row.multiSelect) View.VISIBLE else View.GONE
        itemView.setBackgroundResource(
            if (selected) R.drawable.bg_book_item_selected else R.drawable.bg_book_item_normal
        )
        itemView.contentDescription = when {
            !row.multiSelect -> "${row.book.name}，${if (selected) "当前账本" else "点击切换"}"
            else -> "${row.book.name}，${if (selected) "已选择" else "未选择"}"
        }
    }
}
