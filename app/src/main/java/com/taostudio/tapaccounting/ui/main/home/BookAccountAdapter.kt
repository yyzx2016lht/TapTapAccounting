package com.taostudio.tapaccounting.ui.main.home

import android.content.Context
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.R

class BookAccountAdapter(
    private val onItemClick: (String) -> Unit,
    private val onRenameClick: (oldName: String, newName: String) -> Unit,
    private val onManageClick: (name: String) -> Unit,
    private val onOrderChanged: (newOrder: List<String>) -> Unit,
    private val onStartDrag: (RecyclerView.ViewHolder) -> Unit,
    private val onEditingChanged: (Boolean) -> Unit = {}
) : RecyclerView.Adapter<BookAccountAdapter.BookViewHolder>() {

    private val items = mutableListOf<String>()
    private var selectedBook: String = ""
    private var defaultBook: String = BookAccountManager.DEFAULT_BOOK
    private val collapsedBooks = mutableSetOf<String>()
    private var summaries: Map<String, String> = emptyMap()
    private var openedPosition: Int = RecyclerView.NO_POSITION
    private var editingPosition: Int = RecyclerView.NO_POSITION
    private var recyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        this.recyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        if (this.recyclerView == recyclerView) {
            this.recyclerView = null
        }
        super.onDetachedFromRecyclerView(recyclerView)
    }

    fun submitList(
        books: List<String>,
        selected: String,
        defaultBookName: String,
        collapsedBookNames: List<String> = emptyList()
    ) {
        val openedName = items.getOrNull(openedPosition)
        val editingName = items.getOrNull(editingPosition)

        defaultBook = BookAccountManager.normalizeBookName(defaultBookName)
        collapsedBooks.clear()
        collapsedBookNames.map { BookAccountManager.normalizeBookName(it) }
            .filter { it.isNotBlank() }
            .forEach { collapsedBooks.add(it) }
        items.clear()
        books.map { BookAccountManager.normalizeBookName(it) }
            .filter { it.isNotBlank() }
            .forEach {
                if (!items.contains(it)) items.add(it)
            }
        if (!items.contains(defaultBook)) {
            items.add(0, defaultBook)
        }
        selectedBook = selected

        openedPosition = items.indexOf(openedName).takeIf { it >= 0 } ?: RecyclerView.NO_POSITION
        editingPosition = items.indexOf(editingName).takeIf { it >= 0 } ?: RecyclerView.NO_POSITION
        notifyDataSetChanged()
    }

    /** 账本名（规范化后）到摘要行文字，例如「本月支出 ¥1,280 · 23 笔」。 */
    fun submitSummaries(next: Map<String, String>) {
        if (summaries == next) return
        summaries = next
        notifyItemRangeChanged(0, items.size)
    }

    fun onItemMove(fromPos: Int, toPos: Int): Boolean {
        if (fromPos == RecyclerView.NO_POSITION || toPos == RecyclerView.NO_POSITION) return false
        if (fromPos !in items.indices || toPos !in items.indices) return false
        if (!isDraggablePosition(fromPos) || !isDraggablePosition(toPos)) return false
        val item = items.removeAt(fromPos)
        items.add(toPos, item)
        notifyItemMoved(fromPos, toPos)
        return true
    }

    fun isDraggablePosition(position: Int): Boolean {
        if (position !in items.indices) return false
        val normalized = BookAccountManager.normalizeBookName(items[position])
        return normalized != BookAccountManager.ALL_BOOK && normalized != defaultBook
            && normalized != BookAccountManager.COLLAPSED_BOOK_GROUP
    }

    private fun isManageablePosition(position: Int): Boolean {
        if (position !in items.indices) return false
        val normalized = BookAccountManager.normalizeBookName(items[position])
        return normalized != BookAccountManager.ALL_BOOK &&
            normalized != BookAccountManager.COLLAPSED_BOOK_GROUP
    }

    fun onDragEnd() {
        onOrderChanged(items.toList())
    }

    fun closeSwipeActions() {
        if (openedPosition != RecyclerView.NO_POSITION) {
            val old = openedPosition
            openedPosition = RecyclerView.NO_POSITION
            notifyItemChanged(old)
        }
    }

    fun startInlineRename(bookName: String) {
        val normalized = BookAccountManager.normalizeBookName(bookName)
        val pos = items.indexOfFirst { BookAccountManager.normalizeBookName(it) == normalized }
        if (pos == RecyclerView.NO_POSITION || !isManageablePosition(pos)) return

        val oldOpened = openedPosition
        val oldEditing = editingPosition
        openedPosition = RecyclerView.NO_POSITION
        editingPosition = pos
        onEditingChanged(true)
        if (oldOpened != RecyclerView.NO_POSITION && oldOpened != pos) notifyItemChanged(oldOpened)
        if (oldEditing != RecyclerView.NO_POSITION && oldEditing != pos) notifyItemChanged(oldEditing)
        notifyItemChanged(pos)
        recyclerView?.post {
            recyclerView?.smoothScrollToPosition(pos)
        }
    }

    fun commitActiveRename(): Boolean {
        val pos = editingPosition
        if (pos == RecyclerView.NO_POSITION) return false

        val holder = recyclerView?.findViewHolderForAdapterPosition(pos) as? BookViewHolder
        if (holder != null) {
            holder.commitInlineRename()
            return true
        }

        editingPosition = RecyclerView.NO_POSITION
        notifyItemChanged(pos)
        onEditingChanged(false)
        return true
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): BookViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_book_account, parent, false)
        return BookViewHolder(view)
    }

    override fun onBindViewHolder(holder: BookViewHolder, position: Int) {
        holder.bind(
            name = items[position],
            selected = items[position] == selectedBook,
            opened = position == openedPosition,
            editing = position == editingPosition
        )
    }

    override fun getItemCount(): Int = items.size

    inner class BookViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val foreground: View = itemView.findViewById(R.id.layout_foreground)
        private val vColorDot: View? = itemView.findViewById(R.id.v_book_item_dot)
        private val layoutText: View = itemView.findViewById(R.id.layout_book_text)
        private val tvName: TextView = itemView.findViewById(R.id.tv_book_name)
        private val tvSummary: TextView = itemView.findViewById(R.id.tv_book_summary)
        private val etName: EditText = itemView.findViewById(R.id.et_book_name)
        private val tvDefaultTag: TextView = itemView.findViewById(R.id.tv_book_default_tag)
        private val ivSelected: TextView = itemView.findViewById(R.id.iv_book_selected)
        private val btnSetDefaultInline: TextView = itemView.findViewById(R.id.btn_book_set_default_inline)
        private val btnManage: ImageView = itemView.findViewById(R.id.btn_book_manage)

        init {
            // 管理钮 ⋮ 常驻右侧，左滑露底已废弃：行触摸只保留原生 click / long-click，
            // 不再拦截 MOVE、不再抢占 RecyclerView / DrawerLayout 的滚动。
            foreground.setOnClickListener {
                val pos = adapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                if (editingPosition == pos) return@setOnClickListener

                if (openedPosition == pos) {
                    closeSwipeActions()
                    return@setOnClickListener
                }

                closeSwipeActions()
                onItemClick(items[pos])
            }
            foreground.setOnLongClickListener {
                val pos = adapterPosition
                if (pos == RecyclerView.NO_POSITION || editingPosition == pos) return@setOnLongClickListener false
                if (!isDraggablePosition(pos)) return@setOnLongClickListener false
                closeSwipeActions()
                foreground.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                onStartDrag(this)
                true
            }

            btnManage.setOnClickListener {
                val pos = adapterPosition
                if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                closeSwipeActions()
                onManageClick(items[pos])
            }

            etName.setOnEditorActionListener { _, actionId, event ->
                val imeDone = actionId == EditorInfo.IME_ACTION_DONE
                val keyDone = event?.keyCode == KeyEvent.KEYCODE_ENTER && event.action == KeyEvent.ACTION_UP
                if (imeDone || keyDone) {
                    commitInlineRename()
                    true
                } else {
                    false
                }
            }

            etName.setOnTouchListener { _, event ->
                requestAncestorsDisallowIntercept(true)
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    itemView.post { requestAncestorsDisallowIntercept(true) }
                }
                false
            }

            etName.setOnFocusChangeListener { _, hasFocus ->
                val pos = adapterPosition
                if (!hasFocus && pos != RecyclerView.NO_POSITION && editingPosition == pos) {
                    commitInlineRename()
                }
            }
        }

        private fun requestAncestorsDisallowIntercept(disallow: Boolean) {
            var parent: ViewParent? = itemView.parent
            while (parent != null) {
                parent.requestDisallowInterceptTouchEvent(disallow)
                parent = (parent as? View)?.parent
            }
        }

        fun commitInlineRename() {
            val pos = adapterPosition
            if (pos == RecyclerView.NO_POSITION) return
            val oldName = items.getOrNull(pos) ?: return
            val newName = etName.text?.toString()?.trim().orEmpty()
            editingPosition = RecyclerView.NO_POSITION
            onEditingChanged(false)
            hideKeyboard(etName)
            // Focus changes may happen while RecyclerView is in layout/scroll.
            // Post notify to next frame to avoid "Cannot call this method while RecyclerView is computing a layout".
            itemView.post {
                if (pos in 0 until itemCount) {
                    notifyItemChanged(pos)
                }
            }

            if (newName.isBlank() || newName == oldName) return
            onRenameClick(oldName, newName)
        }

        private fun hideKeyboard(view: View) {
            val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }

        fun bind(name: String, selected: Boolean, opened: Boolean, editing: Boolean) {
            val normalized = BookAccountManager.normalizeBookName(name)
            val isAllBook = normalized == BookAccountManager.ALL_BOOK
            val isCollapsedGroup = normalized == BookAccountManager.COLLAPSED_BOOK_GROUP
            val isDefaultBook = normalized == defaultBook
            val isCollapsedBook = normalized in collapsedBooks
            val collapsedGroupExpanded = items.any { BookAccountManager.normalizeBookName(it) in collapsedBooks }
            val density = itemView.resources.displayMetrics.density
            val normalStart = (16f * density).toInt()
            val nestedStart = (30f * density).toInt()

            foreground.animate().cancel()
            tvName.text = when {
                isAllBook -> BookAccountManager.ALL_BOOK
                isCollapsedGroup -> "${BookAccountManager.COLLAPSED_BOOK_GROUP} · ${collapsedBooks.size}${if (collapsedGroupExpanded) "（展开）" else ""}"
                isDefaultBook -> defaultBook
                else -> name
            }
            foreground.setPadding(
                if (isCollapsedBook) nestedStart else normalStart,
                foreground.paddingTop,
                foreground.paddingRight,
                foreground.paddingBottom
            )
            foreground.translationX = 0f
            foreground.setBackgroundResource(if (selected) R.drawable.bg_book_item_selected else R.drawable.bg_book_item_normal)
            ivSelected.visibility = if (selected) View.VISIBLE else View.GONE

            val ctx = itemView.context
            if (isAllBook || isCollapsedGroup) {
                vColorDot?.visibility = View.GONE
                tvName.setTextColor(ctx.getColor(R.color.text_secondary))
                btnManage.visibility = View.GONE
            } else {
                vColorDot?.visibility = View.VISIBLE
                vColorDot?.background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(BookAccountManager.getBookColor(ctx, normalized))
                }
                tvName.setTextColor(
                    ctx.getColor(if (isCollapsedBook) R.color.text_secondary else R.color.text_primary)
                )
                btnManage.visibility = if (editing) View.GONE else View.VISIBLE
                btnManage.isEnabled = !editing
                btnManage.alpha = 1f
            }
            btnManage.contentDescription = "manage"

            val summary = summaries[normalized]
            tvSummary.text = summary
            tvSummary.visibility = if (summary.isNullOrEmpty()) View.GONE else View.VISIBLE
            tvDefaultTag.visibility = if (isDefaultBook && !editing) View.VISIBLE else View.GONE

            if (editing) {
                layoutText.visibility = View.GONE
                etName.visibility = View.VISIBLE
                if (!isAllBook && !isCollapsedGroup) {
                    btnSetDefaultInline.visibility = View.VISIBLE
                    btnSetDefaultInline.isEnabled = !isDefaultBook
                    btnSetDefaultInline.alpha = if (isDefaultBook) 0.6f else 1f
                    btnSetDefaultInline.text = if (isDefaultBook) "已是默认" else "设为默认"
                } else {
                    btnSetDefaultInline.visibility = View.GONE
                }
                if (etName.text?.toString() != name) {
                    etName.setText(name)
                }
                etName.post {
                    if (adapterPosition != RecyclerView.NO_POSITION && adapterPosition == editingPosition) {
                        etName.requestFocus()
                        etName.setSelection(etName.text?.length ?: 0)
                        val imm = etName.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                        imm?.showSoftInput(etName, InputMethodManager.SHOW_IMPLICIT)
                    }
                }
            } else {
                layoutText.visibility = View.VISIBLE
                etName.visibility = View.GONE
                btnSetDefaultInline.visibility = View.GONE
            }
        }
    }
}

