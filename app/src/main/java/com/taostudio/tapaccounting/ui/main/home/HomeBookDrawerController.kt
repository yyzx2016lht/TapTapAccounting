package com.taostudio.tapaccounting.ui.main.home

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.util.DisplayMetrics
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSmoothScroller
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.logic.BookPeriodTotals
import com.taostudio.tapaccounting.ui.common.EdgeToEdgeInsets
import com.taostudio.tapaccounting.ui.activity.BookOverviewActivity
import com.taostudio.tapaccounting.ui.dialog.LedgerViewScopeDialog
import com.taostudio.tapaccounting.viewscope.LedgerMemberScope
import com.taostudio.tapaccounting.viewscope.LedgerViewScopeStore
import com.taostudio.tapaccounting.viewscope.ResolvedLedgerViewScope
import kotlin.math.max

internal class HomeBookDrawerController(
    internal val fragment: Fragment,
    private val homeViewModel: HomeViewModel,
    private val drawerBooks: DrawerLayout,
    private val layoutBookDrawer: View,
    private val rvBookAccounts: RecyclerView,
    private val btnViewScope: TextView,
    private val btnAddBookAccount: View,
    private val layoutAddBookInput: View,
    private val etAddBookAccountName: EditText,
    private val btnAddBookSetDefaultToggle: TextView,
    private val btnConfirmAddBook: View,
    private val btnCancelAddBook: View,
    private val bookDrawerBasePaddingBottom: Int,
    private val rvBookAccountsBasePaddingTop: Int,
    private val rvBookAccountsBasePaddingBottom: Int,
    internal val getSelectedBookName: () -> String,
    internal val setSelectedBookName: (String) -> Unit,
    internal val getAvailableBookNames: () -> List<String>,
    private val setAvailableBookNames: (List<String>) -> Unit,
    private val getPendingBookSwitchName: () -> String?,
    private val setPendingBookSwitchName: (String?) -> Unit,
    private val setAnimateNextBookDataReveal: (Boolean) -> Unit,
    private val getSelectedYear: () -> Int,
    private val getSelectedMonth: () -> Int,
    private val getCurrentTimeRange: () -> Int,
    private val getCurrentType: () -> Int,
    private val updateHeaderBanner: () -> Unit,
    private val updateHomeFabVisibilityByDrawerState: () -> Unit,
    private val applyHomeFabDrawerProgress: (Float) -> Unit,
    internal val dismissKeyboardForDialog: () -> Unit,
    private val configureDialogWindow: (Dialog, Int, Float) -> Unit,
    private val onLaunchBookOverview: (Intent) -> Unit = { intent -> fragment.startActivity(intent) },
) {
    private lateinit var bookAccountAdapter: BookAccountAdapter
    private var bookOrderTouchHelper: ItemTouchHelper? = null
    private var addBookSetDefaultEnabled: Boolean = false
    private var isBookNameEditing: Boolean = false
    internal var collapsedBooksExpanded: Boolean = false
    private var drawerDisplayBooks: List<String> = emptyList()
    private var viewScopeSpansMultipleBooks: Boolean = false
    private var bookSummariesRefreshedThisOpen: Boolean = false

    fun setupBookDrawer() {
        layoutBookDrawer.isClickable = true
        layoutBookDrawer.isFocusable = true

        rvBookAccounts.layoutManager = LinearLayoutManager(fragment.requireContext())
        bookAccountAdapter = BookAccountAdapter(
            onItemClick = { onBookSelected(it) },
            onRenameClick = { oldName, newName ->
                if (BookAccountManager.normalizeBookName(oldName) == BookAccountManager.ALL_BOOK) {
                    Toast.makeText(fragment.requireContext(), "「全部账本」是系统入口，不能重命名", Toast.LENGTH_SHORT).show()
                } else {
                    renameBook(oldName, newName)
                }
            },
            onManageClick = { name ->
                showBookManageDialog(name)
            },
            onOrderChanged = { newOrder ->
                BookAccountManager.reorderBookAccounts(fragment.requireContext(), newOrder)
                val defaultBook = BookAccountManager.getDefaultBook(fragment.requireContext(), newOrder)
                setAvailableBookNames(BookAccountManager.withAllBookOption(newOrder, defaultBook))
                drawerDisplayBooks = buildDrawerDisplayBooks(newOrder, defaultBook)
            },
            onStartDrag = { viewHolder ->
                bookOrderTouchHelper?.startDrag(viewHolder)
            },
            onEditingChanged = { editing ->
                updateBookRenameEditingState(editing)
            }
        )
        rvBookAccounts.adapter = bookAccountAdapter
        setupBookDrawerReorder()
        rvBookAccounts.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            adjustBookListBottomPaddingForWholeRows()
        }
        rvBookAccounts.post { adjustBookListBottomPaddingForWholeRows() }

        btnAddBookAccount.setOnClickListener {
            if (!bookAccountAdapter.commitActiveRename()) {
                showInlineAddBookInput()
            }
        }
        btnConfirmAddBook.setOnClickListener { commitInlineAddBook() }
        btnCancelAddBook.setOnClickListener { hideInlineAddBookInput(clearText = true) }
        btnAddBookSetDefaultToggle.setOnClickListener {
            addBookSetDefaultEnabled = !addBookSetDefaultEnabled
            updateAddBookSetDefaultToggleUi()
        }
        etAddBookAccountName.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                commitInlineAddBook()
                true
            } else {
                false
            }
        }

        fragment.view?.findViewById<View>(R.id.btnBookOverview)?.setOnClickListener {
            drawerBooks.closeDrawer(GravityCompat.START)
            val intent = Intent(fragment.requireContext(), BookOverviewActivity::class.java).apply {
                putExtra(BookOverviewActivity.EXTRA_CURRENT_BOOK, getSelectedBookName())
                putExtra(BookOverviewActivity.EXTRA_SELECTED_YEAR, getSelectedYear())
                putExtra(BookOverviewActivity.EXTRA_SELECTED_MONTH, getSelectedMonth())
            }
            onLaunchBookOverview(intent)
        }

        btnViewScope.setOnClickListener {
            fragment.lifecycleScope.launch {
                val context = fragment.requireContext().applicationContext
                val resolved = withContext(Dispatchers.IO) {
                    LedgerViewScopeStore.resolve(context, AppDatabase.getDatabase(context), getSelectedBookName())
                }
                if (!fragment.isAdded) return@launch
                LedgerViewScopeDialog.show(fragment.requireContext(), resolved) { scope ->
                    LedgerViewScopeStore.save(context, scope)
                    fragment.lifecycleScope.launch {
                        val next = withContext(Dispatchers.IO) {
                            LedgerViewScopeStore.resolve(context, AppDatabase.getDatabase(context), getSelectedBookName())
                        }
                        if (!fragment.isAdded) return@launch
                        val legacyBook = next.legacyBookName
                        setSelectedBookName(legacyBook)
                        // 刚 save() 完用户选的多账本合并范围，绝不能再清掉。
                        BookAccountManager.setSelectedBook(fragment.requireContext(), legacyBook, syncViewScope = false)
                        applyViewScopeRow(next)
                        bookAccountAdapter.submitList(
                            books = drawerDisplayBooks,
                            selected = drawerSelectedBook(),
                            defaultBookName = BookAccountManager.getDefaultBook(fragment.requireContext()),
                            collapsedBookNames = BookAccountManager.getCollapsedBookAccounts(fragment.requireContext())
                        )
                        updateHeaderBanner()
                        setAnimateNextBookDataReveal(true)
                        deliverBookSwitchOrDefer(legacyBook)
                    }
                }
            }
        }

        drawerBooks.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                if (slideOffset > 0f && !bookSummariesRefreshedThisOpen) {
                    bookSummariesRefreshedThisOpen = true
                    refreshBookSummaries()
                }
                if (slideOffset > 0f) {
                    drawerBooks.getChildAt(0)?.let { content ->
                        val cancel = android.view.MotionEvent.obtain(
                            0, 0, android.view.MotionEvent.ACTION_CANCEL, 0f, 0f, 0
                        )
                        content.dispatchTouchEvent(cancel)
                        cancel.recycle()
                    }
                }
                applyHomeFabDrawerProgress(slideOffset)
            }

            override fun onDrawerOpened(drawerView: View) {
                if (fragment.isAdded) {
                    EdgeToEdgeInsets.applySurfaceStatusBar(fragment.requireActivity().window, decorFitsSystemWindows = false)
                }
                bookAccountAdapter.closeSwipeActions()
                updateHomeFabVisibilityByDrawerState()
                adjustBookListBottomPaddingForWholeRows()
                scrollBookListToSelected(animate = true)
            }

            override fun onDrawerClosed(drawerView: View) {
                if (fragment.isAdded) {
                    EdgeToEdgeInsets.applySurfaceStatusBar(fragment.requireActivity().window, decorFitsSystemWindows = false)
                }
                bookSummariesRefreshedThisOpen = false
                hideInlineAddBookInput(clearText = true)
                bookAccountAdapter.closeSwipeActions()
                updateHomeFabVisibilityByDrawerState()
                getPendingBookSwitchName()?.let { target ->
                    setPendingBookSwitchName(null)
                    homeViewModel.syncAndLoad(
                        bookName = target,
                        year = getSelectedYear(),
                        month = getSelectedMonth(),
                        timeRange = getCurrentTimeRange(),
                        type = getCurrentType(),
                        isChartHidden = !Prefs.isShowHomeTrendCard(fragment.requireContext())
                    )
                }
            }
        })
    }

    private fun setupBookDrawerReorder() {
        val callback = object : ItemTouchHelper.SimpleCallback(
            ItemTouchHelper.UP or ItemTouchHelper.DOWN,
            0
        ) {
            private var dragFrom = RecyclerView.NO_POSITION
            private var dragTo = RecyclerView.NO_POSITION

            override fun isLongPressDragEnabled(): Boolean = false

            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                if (!bookAccountAdapter.isDraggablePosition(viewHolder.adapterPosition)) {
                    return makeMovementFlags(0, 0)
                }
                return makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                val from = viewHolder.adapterPosition
                val to = target.adapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                if (dragFrom == RecyclerView.NO_POSITION) dragFrom = from
                dragTo = to
                return bookAccountAdapter.onItemMove(from, to)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) {}

            override fun onSelectedChanged(viewHolder: RecyclerView.ViewHolder?, actionState: Int) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState == ItemTouchHelper.ACTION_STATE_DRAG) {
                    bookAccountAdapter.closeSwipeActions()
                    viewHolder?.itemView?.animate()
                        ?.scaleX(1.02f)
                        ?.scaleY(1.02f)
                        ?.alpha(0.93f)
                        ?.setDuration(100L)
                        ?.start()
                }
            }

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                if (dragFrom != RecyclerView.NO_POSITION &&
                    dragTo != RecyclerView.NO_POSITION &&
                    dragFrom != dragTo
                ) {
                    bookAccountAdapter.onDragEnd()
                }
                dragFrom = RecyclerView.NO_POSITION
                dragTo = RecyclerView.NO_POSITION
                viewHolder.itemView.scaleX = 1f
                viewHolder.itemView.scaleY = 1f
                viewHolder.itemView.alpha = 1f
            }
        }
        bookOrderTouchHelper = ItemTouchHelper(callback).also { it.attachToRecyclerView(rvBookAccounts) }
    }

    fun setupBookDrawerImeInsets() {
        val basePaddingTop = layoutBookDrawer.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(layoutBookDrawer) { v, insets ->
            val sysTop = insets.getInsets(WindowInsetsCompat.Type.statusBars()).top
            val imeBottom = insets.getInsets(WindowInsetsCompat.Type.ime()).bottom
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            val bottomExtra = max(navBottom, imeBottom)
            v.updatePadding(
                top = basePaddingTop + sysTop,
                bottom = bookDrawerBasePaddingBottom + bottomExtra
            )
            rvBookAccounts.post { adjustBookListBottomPaddingForWholeRows() }
            insets
        }
        ViewCompat.requestApplyInsets(layoutBookDrawer)
    }

    internal fun refreshBookAccounts(reloadTransactions: Boolean) {
        if (!fragment.isAdded) return
        fragment.lifecycleScope.launch(Dispatchers.IO) {
            val context = fragment.requireContext().applicationContext
            val db = AppDatabase.getDatabase(context)
            val canonicalDefaultBook = BookAccountManager.DEFAULT_BOOK

            val defaultAliases = BookAccountManager.rawAliases(BookAccountManager.DEFAULT_BOOK)
                .filter { it != canonicalDefaultBook }
            db.bookScopeDao().renameBookReferences(defaultAliases, canonicalDefaultBook)
            db.billDao().renameBookName(BookAccountManager.ALL_BOOK, canonicalDefaultBook)
            db.chatMessageDao().renameBookName(BookAccountManager.ALL_BOOK, canonicalDefaultBook)

            val dbBooks = db.billDao().getAllBookNames()
            val mergedBooks = BookAccountManager.getBookAccounts(context, dbBooks)
            val defaultBook = BookAccountManager.getDefaultBook(context, mergedBooks)
            val booksWithAll = BookAccountManager.withAllBookOption(mergedBooks, defaultBook)
            val selectedFromPrefs = BookAccountManager.getSelectedBook(context, booksWithAll)
            val collapsedBooks = BookAccountManager.getCollapsedBookAccounts(context, mergedBooks)
            val resolvedScope = LedgerViewScopeStore.resolve(context, db, selectedFromPrefs)

            withContext(Dispatchers.Main) {
                if (!fragment.isAdded) return@withContext
                val currentSelected = getSelectedBookName()
                val resolvedSelected = when {
                    currentSelected != BookAccountManager.ALL_BOOK && collapsedBooks.contains(currentSelected) -> defaultBook
                    booksWithAll.contains(currentSelected) -> currentSelected
                    selectedFromPrefs != BookAccountManager.ALL_BOOK && collapsedBooks.contains(selectedFromPrefs) -> defaultBook
                    else -> selectedFromPrefs
                }
                val bookChanged = resolvedSelected != currentSelected
                setSelectedBookName(resolvedSelected)
                // 仅账本真正变化时才同步 selected_book；处于多账本合并视图时
                // 无故调用会清掉用户刚选的多账本范围。
                if (bookChanged) {
                    BookAccountManager.setSelectedBook(fragment.requireContext(), resolvedSelected)
                }
                setAvailableBookNames(booksWithAll)
                drawerDisplayBooks = buildDrawerDisplayBooks(booksWithAll, defaultBook)
                applyViewScopeRow(resolvedScope)
                bookAccountAdapter.submitList(
                    books = drawerDisplayBooks,
                    selected = drawerSelectedBook(),
                    defaultBookName = defaultBook,
                    collapsedBookNames = collapsedBooks
                )
                refreshBookSummaries()
                if (drawerBooks.isDrawerOpen(GravityCompat.START)) {
                    scrollBookListToSelected(animate = false)
                }
                updateHeaderBanner()
                val shouldReload = reloadTransactions || bookChanged
                if (shouldReload) {
                    homeViewModel.syncAndLoad(
                        bookName = getSelectedBookName(),
                        year = getSelectedYear(),
                        month = getSelectedMonth(),
                        timeRange = getCurrentTimeRange(),
                        type = getCurrentType(),
                        isChartHidden = !Prefs.isShowHomeTrendCard(fragment.requireContext())
                    )
                }
            }
        }
    }

    private fun scrollBookListToSelected(animate: Boolean = false) {
        val layoutManager = rvBookAccounts.layoutManager as? LinearLayoutManager ?: return
        val selectedIndex = drawerDisplayBooks.indexOfFirst {
            BookAccountManager.normalizeBookName(it) == getSelectedBookName()
        }
        if (selectedIndex < 0) return

        rvBookAccounts.post {
            if (!fragment.isAdded) return@post
            val firstVisible = layoutManager.findFirstVisibleItemPosition()
            val lastVisible = layoutManager.findLastVisibleItemPosition()
            if (firstVisible != RecyclerView.NO_POSITION &&
                lastVisible != RecyclerView.NO_POSITION &&
                selectedIndex in firstVisible..lastVisible
            ) {
                return@post
            }

            val density = fragment.resources.displayMetrics.density
            val estimatedRowHeight = ((60f + 8f) * density).toInt()
            val itemHeight = layoutManager.findViewByPosition(selectedIndex)?.height
                ?: estimatedRowHeight.coerceAtLeast(1)
            val offset = ((rvBookAccounts.height - itemHeight) / 2).coerceAtLeast(0)
            if (!animate) {
                layoutManager.scrollToPositionWithOffset(selectedIndex, offset)
                return@post
            }

            val smoothScroller = object : LinearSmoothScroller(rvBookAccounts.context) {
                override fun getVerticalSnapPreference(): Int = SNAP_TO_ANY

                override fun calculateDtToFit(
                    viewStart: Int,
                    viewEnd: Int,
                    boxStart: Int,
                    boxEnd: Int,
                    snapPreference: Int
                ): Int {
                    val viewCenter = (viewStart + viewEnd) / 2
                    val boxCenter = (boxStart + boxEnd) / 2
                    return boxCenter - viewCenter
                }

                override fun calculateSpeedPerPixel(displayMetrics: DisplayMetrics): Float {
                    return 110f / displayMetrics.densityDpi
                }

                override fun calculateTimeForDeceleration(dx: Int): Int {
                    return (super.calculateTimeForDeceleration(dx) * 1.15f).toInt()
                }
            }
            smoothScroller.targetPosition = selectedIndex
            layoutManager.startSmoothScroll(smoothScroller)
        }
    }

    private fun adjustBookListBottomPaddingForWholeRows() {
        if (!fragment.isAdded || fragment.context == null || fragment.view == null) return
        rvBookAccounts.updatePadding(
            top = rvBookAccountsBasePaddingTop,
            bottom = rvBookAccountsBasePaddingBottom
        )
    }

    private fun showInlineAddBookInput() {
        if (isBookNameEditing) return
        btnAddBookAccount.visibility = View.GONE
        layoutAddBookInput.visibility = View.VISIBLE
        etAddBookAccountName.setText("")
        addBookSetDefaultEnabled = false
        btnAddBookSetDefaultToggle.visibility = View.VISIBLE
        updateAddBookSetDefaultToggleUi()
        etAddBookAccountName.requestFocus()
        val imm = fragment.requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(etAddBookAccountName, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideInlineAddBookInput(clearText: Boolean) {
        val imm = fragment.requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(etAddBookAccountName.windowToken, 0)
        etAddBookAccountName.clearFocus()
        if (clearText) etAddBookAccountName.setText("")
        layoutAddBookInput.visibility = View.GONE
        addBookSetDefaultEnabled = false
        btnAddBookSetDefaultToggle.visibility = View.GONE
        btnAddBookAccount.visibility = View.VISIBLE
        updateBookRenameActionButton()
    }

    private fun updateBookRenameEditingState(editing: Boolean) {
        isBookNameEditing = editing
        drawerBooks.setDrawerLockMode(
            if (editing) DrawerLayout.LOCK_MODE_LOCKED_OPEN else DrawerLayout.LOCK_MODE_UNLOCKED,
            GravityCompat.START
        )
        if (editing) {
            layoutAddBookInput.visibility = View.GONE
            addBookSetDefaultEnabled = false
            btnAddBookSetDefaultToggle.visibility = View.GONE
            btnAddBookAccount.visibility = View.VISIBLE
        }
        updateBookRenameActionButton()
    }

    private fun updateBookRenameActionButton() {
        val ctx = fragment.requireContext()
        (btnAddBookAccount as? TextView)?.apply {
            text = if (isBookNameEditing) "保存名字" else ctx.getString(R.string.add_new_book)
            setTextColor(androidx.core.content.ContextCompat.getColor(ctx, R.color.on_brand_primary))
        }
    }

    private fun updateAddBookSetDefaultToggleUi() {
        val ctx = fragment.requireContext()
        btnAddBookSetDefaultToggle.isSelected = addBookSetDefaultEnabled
        if (addBookSetDefaultEnabled) {
            btnAddBookSetDefaultToggle.text = "设为默认账本 · 已开启"
            btnAddBookSetDefaultToggle.setTextColor(
                androidx.core.content.ContextCompat.getColor(ctx, R.color.ai_accent)
            )
        } else {
            btnAddBookSetDefaultToggle.text = "设为默认账本"
            btnAddBookSetDefaultToggle.setTextColor(
                androidx.core.content.ContextCompat.getColor(ctx, R.color.text_secondary)
            )
        }
    }

    private fun commitInlineAddBook() {
        val inputName = etAddBookAccountName.text?.toString()?.trim().orEmpty()
        val newName = BookAccountManager.normalizeBookName(inputName)
        if (newName.isBlank()) {
            etAddBookAccountName.error = "名称不能为空"
            return
        }
        if (getAvailableBookNames().any { it == newName }) {
            etAddBookAccountName.error = "账户名已存在"
            return
        }

        val setAsDefault = addBookSetDefaultEnabled
        if (BookAccountManager.addBookAccount(fragment.requireContext(), newName)) {
            if (setAsDefault) {
                BookAccountManager.setDefaultBook(fragment.requireContext(), newName)
            }
            setSelectedBookName(newName)
            BookAccountManager.setSelectedBook(fragment.requireContext(), newName)
            hideInlineAddBookInput(clearText = true)
            refreshBookAccounts(reloadTransactions = true)
        } else {
            Toast.makeText(fragment.requireContext(), "新增失败，请重试", Toast.LENGTH_SHORT).show()
        }
    }

    private fun onBookSelected(bookName: String) {
        val target = BookAccountManager.normalizeBookName(bookName)
        if (target == BookAccountManager.COLLAPSED_BOOK_GROUP) {
            collapsedBooksExpanded = !collapsedBooksExpanded
            val defaultBook = BookAccountManager.getDefaultBook(fragment.requireContext())
            drawerDisplayBooks = buildDrawerDisplayBooks(getAvailableBookNames(), defaultBook)
            bookAccountAdapter.submitList(
                books = drawerDisplayBooks,
                selected = drawerSelectedBook(),
                defaultBookName = defaultBook,
                collapsedBookNames = BookAccountManager.getCollapsedBookAccounts(fragment.requireContext())
            )
            rvBookAccounts.post { adjustBookListBottomPaddingForWholeRows() }
            return
        }
        fragment.lifecycleScope.launch {
            val context = fragment.requireContext().applicationContext
            val resolved = withContext(Dispatchers.IO) {
                LedgerViewScopeStore.saveLegacySelection(context, AppDatabase.getDatabase(context), target)
            }
            if (!fragment.isAdded) return@launch
            setSelectedBookName(target)
            setAnimateNextBookDataReveal(true)
            // 刚 saveLegacySelection() 完，同步 selected_book 时不能再清范围。
            BookAccountManager.setSelectedBook(fragment.requireContext(), target, syncViewScope = false)
            applyViewScopeRow(resolved)
            bookAccountAdapter.submitList(
                books = drawerDisplayBooks,
                selected = drawerSelectedBook(),
                defaultBookName = BookAccountManager.getDefaultBook(fragment.requireContext()),
                collapsedBookNames = BookAccountManager.getCollapsedBookAccounts(fragment.requireContext())
            )
            updateHeaderBanner()
            deliverBookSwitchOrDefer(target)
        }
    }

    /**
     * 抽屉切换的竞态兜底：IO 返回时抽屉可能已经关闭（快速点击/按返回），
     * 此时 onDrawerClosed 不会再触发，pending 会滞留、列表卡在旧账本。
     * 抽屉还开着才走 pending + closeDrawer；已经关了就直接加载。
     */
    private fun deliverBookSwitchOrDefer(target: String) {
        if (!fragment.isAdded) return
        if (drawerBooks.isDrawerOpen(GravityCompat.START)) {
            setPendingBookSwitchName(target)
            drawerBooks.closeDrawer(GravityCompat.START)
        } else {
            setPendingBookSwitchName(null)
            homeViewModel.syncAndLoad(
                bookName = target,
                year = getSelectedYear(),
                month = getSelectedMonth(),
                timeRange = getCurrentTimeRange(),
                type = getCurrentType(),
                isChartHidden = !Prefs.isShowHomeTrendCard(fragment.requireContext())
            )
        }
    }

    fun selectBookFromOverview(bookName: String) {
        val target = BookAccountManager.normalizeBookName(bookName)
        if (target == BookAccountManager.COLLAPSED_BOOK_GROUP || target.isBlank()) return
        fragment.lifecycleScope.launch {
            val context = fragment.requireContext().applicationContext
            val resolved = withContext(Dispatchers.IO) {
                LedgerViewScopeStore.saveLegacySelection(context, AppDatabase.getDatabase(context), target)
            }
            if (!fragment.isAdded) return@launch
            setSelectedBookName(target)
            setAnimateNextBookDataReveal(true)
            BookAccountManager.setSelectedBook(fragment.requireContext(), target, syncViewScope = false)
            applyViewScopeRow(resolved)
            bookAccountAdapter.submitList(
                books = drawerDisplayBooks,
                selected = drawerSelectedBook(),
                defaultBookName = BookAccountManager.getDefaultBook(fragment.requireContext()),
                collapsedBookNames = BookAccountManager.getCollapsedBookAccounts(fragment.requireContext())
            )
            updateHeaderBanner()
            homeViewModel.syncAndLoad(
                bookName = target,
                year = getSelectedYear(),
                month = getSelectedMonth(),
                timeRange = getCurrentTimeRange(),
                type = getCurrentType(),
                isChartHidden = !Prefs.isShowHomeTrendCard(fragment.requireContext())
            )
        }
    }

    internal fun toggleBookCollapsed(bookName: String) {
        val target = BookAccountManager.normalizeBookName(bookName)
        val defaultBook = BookAccountManager.getDefaultBook(fragment.requireContext())
        if (target == BookAccountManager.ALL_BOOK || target == BookAccountManager.COLLAPSED_BOOK_GROUP) {
            Toast.makeText(fragment.requireContext(), "该入口不能收纳", Toast.LENGTH_SHORT).show()
            return
        }
        if (target == defaultBook) {
            Toast.makeText(fragment.requireContext(), "默认账本不能收纳", Toast.LENGTH_SHORT).show()
            return
        }

        val nextCollapsed = !BookAccountManager.isBookCollapsed(fragment.requireContext(), target)
        val wasSelected = getSelectedBookName() == target
        BookAccountManager.setBookCollapsed(fragment.requireContext(), target, nextCollapsed)
        if (nextCollapsed && wasSelected) {
            setSelectedBookName(defaultBook)
            BookAccountManager.setSelectedBook(fragment.requireContext(), defaultBook)
        }
        val tip = if (nextCollapsed) "已将「$target」移入收纳账本" else "已将「$target」移出收纳账本"
        Toast.makeText(fragment.requireContext(), tip, Toast.LENGTH_SHORT).show()
        refreshBookAccounts(reloadTransactions = nextCollapsed && wasSelected)
    }

    internal fun setDefaultBook(bookName: String) {
        val target = BookAccountManager.normalizeBookName(bookName)
        if (target == BookAccountManager.ALL_BOOK || target == BookAccountManager.COLLAPSED_BOOK_GROUP) return
        BookAccountManager.setDefaultBook(fragment.requireContext(), target)
        BookAccountManager.setBookCollapsed(fragment.requireContext(), target, collapsed = false)
        Toast.makeText(fragment.requireContext(), "已将「$target」设为默认账本", Toast.LENGTH_SHORT).show()
        refreshBookAccounts(reloadTransactions = false)
    }

    internal fun startInlineRenameBook(bookName: String) {
        hideInlineAddBookInput(clearText = true)
        bookAccountAdapter.startInlineRename(bookName)
    }

    /**
     * 列表里的「当前」只能落在一行上；合并查看多个账本时没有哪一行能代表当前范围，
     * 这时由下方的查看行写明范围，列表不再标「当前」。
     */
    private fun drawerSelectedBook(): String =
        if (viewScopeSpansMultipleBooks) "" else getSelectedBookName()

    private fun applyViewScopeRow(resolved: ResolvedLedgerViewScope) {
        viewScopeSpansMultipleBooks = !resolved.isAllBooks && resolved.singleBook == null
        val plainAllBooks = resolved.isAllBooks && resolved.scope.members == LedgerMemberScope.EVERYONE
        val plainSingleBook = resolved.singleBook?.let { book ->
            !(book.isShared && resolved.scope.members == LedgerMemberScope.MINE)
        } == true
        if (plainAllBooks || plainSingleBook) {
            btnViewScope.text = "合并查看多个账本"
            btnViewScope.setTextColor(android.graphics.Color.parseColor("#6E7D94"))
            btnViewScope.setTypeface(null, android.graphics.Typeface.NORMAL)
        } else {
            btnViewScope.text = "正在查看：${resolved.displayLabel}"
            btnViewScope.setTextColor(fragment.requireContext().getColor(R.color.brand_primary))
            btnViewScope.setTypeface(null, android.graphics.Typeface.BOLD)
        }
    }

    private fun refreshBookSummaries() {
        if (!fragment.isAdded) return
        val context = fragment.requireContext().applicationContext
        val rows = drawerDisplayBooks.map(BookAccountManager::normalizeBookName)
        val allBooks = getAvailableBookNames()
            .map(BookAccountManager::normalizeBookName)
            .filter { it != BookAccountManager.ALL_BOOK && it != BookAccountManager.COLLAPSED_BOOK_GROUP }
            .toSet()
        val collapsed = BookAccountManager.getCollapsedBookAccounts(context)
            .mapTo(hashSetOf(), BookAccountManager::normalizeBookName)
        fragment.lifecycleScope.launch {
            val summaries = withContext(Dispatchers.IO) {
                val (start, end) = HomeBookDrawerHelpers.currentMonthRange()
                val bills = AppDatabase.getDatabase(context).billDao().getBillsBetweenTimesList(start, end)
                rows.associateWith { row ->
                    val targets = when (row) {
                        BookAccountManager.ALL_BOOK -> allBooks - collapsed
                        BookAccountManager.COLLAPSED_BOOK_GROUP -> collapsed
                        else -> setOf(row)
                    }
                    HomeBookDrawerHelpers.formatBookSummary(BookPeriodTotals.of(bills, targets))
                }
            }
            if (!fragment.isAdded) return@launch
            bookAccountAdapter.submitSummaries(summaries)
        }
    }
}
