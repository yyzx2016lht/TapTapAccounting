package com.taostudio.tapaccounting.ui.main.home

import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.lifecycleScope
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.BookAccountManager
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Book
import com.taostudio.tapaccounting.logic.BookPeriodTotals
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

internal enum class BookDeleteMode {
    MOVE_TO_OTHER_BOOK,
    REMOVE_FROM_BOOK_MOVE_TO_DEFAULT,
    DELETE_BILLS_KEEP_ASSETS,
    DELETE_BILLS_AND_REVERT_ASSETS
}

internal data class ManageOption(
    val title: String,
    val desc: String,
    val highRisk: Boolean = false,
    val enabled: Boolean = true,
    val onClick: () -> Unit
)

internal data class DeleteOption(
    val title: String,
    val desc: String,
    val highRisk: Boolean = false,
    val onClick: () -> Unit
)

/**
 * 账本抽屉里与 Android 无关的纯计算。
 *
 * 抽屉排序必须和 [BookAccountManager.getDisplayBookAccounts] 保持同一口径：
 * 默认账本打头，收纳账本收进分组，其余账本按传入顺序，最后才是「全部账本」。
 * 这里不读 Context，便于在 JVM 单测里锁住顺序规则。
 */
internal object HomeBookDrawerHelpers {
    fun buildDisplayBooks(
        books: List<String>,
        collapsedBooks: Collection<String>,
        collapsedGroupExpanded: Boolean,
        defaultBookName: String,
        includeAllBook: Boolean = true
    ): List<String> {
        val defaultBook = BookAccountManager.normalizeBookName(defaultBookName)
        val normalizedBooks = books
            .map { BookAccountManager.normalizeBookName(it) }
            .filter {
                it.isNotBlank() &&
                    it != BookAccountManager.ALL_BOOK &&
                    it != BookAccountManager.COLLAPSED_BOOK_GROUP
            }
            .distinct()
        val collapsed = collapsedBooks
            .mapTo(linkedSetOf()) { BookAccountManager.normalizeBookName(it) }
        val result = linkedSetOf<String>()
        result.add(defaultBook)
        normalizedBooks
            .filter { it != defaultBook && it !in collapsed }
            .forEach { result.add(it) }
        if (collapsed.isNotEmpty()) {
            result.add(BookAccountManager.COLLAPSED_BOOK_GROUP)
            if (collapsedGroupExpanded) {
                normalizedBooks
                    .filter { it in collapsed }
                    .forEach { result.add(it) }
            }
        }
        if (includeAllBook) {
            val hasSelectableBook = result.any {
                it != defaultBook && it != BookAccountManager.COLLAPSED_BOOK_GROUP
            }
            if (hasSelectableBook) result.add(BookAccountManager.ALL_BOOK)
        }
        return result.toList()
    }

    fun formatBookSummary(totals: BookPeriodTotals): String = when {
        totals.count == 0 -> "本月暂无记账"
        totals.expense == 0.0 && totals.income > 0.0 ->
            "本月收入 ¥${AmountFormatHelper.formatAmount(totals.income)} · ${totals.count} 笔"
        else -> "本月支出 ¥${AmountFormatHelper.formatAmount(totals.expense)} · ${totals.count} 笔"
    }

    fun currentMonthRange(now: Calendar = Calendar.getInstance()): Pair<Long, Long> {
        val cal = now.clone() as Calendar
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)
        val start = cal.timeInMillis
        cal.add(Calendar.MONTH, 1)
        return start to cal.timeInMillis - 1
    }
}

internal fun HomeBookDrawerController.buildDrawerDisplayBooks(
    books: List<String>,
    defaultBook: String
): List<String> {
    val context = fragment.requireContext()
    return HomeBookDrawerHelpers.buildDisplayBooks(
        books = books,
        collapsedBooks = BookAccountManager.getCollapsedBookAccounts(context, books),
        collapsedGroupExpanded = collapsedBooksExpanded,
        defaultBookName = defaultBook
    )
}

internal fun HomeBookDrawerController.showBookManageDialog(bookName: String) {
    val target = BookAccountManager.normalizeBookName(bookName)
    val defaultBook = BookAccountManager.getDefaultBook(fragment.requireContext())
    if (target == BookAccountManager.ALL_BOOK || target == BookAccountManager.COLLAPSED_BOOK_GROUP) return

    dismissKeyboardForDialog()

    val isDefault = target == defaultBook
    val isCollapsed = BookAccountManager.isBookCollapsed(fragment.requireContext(), target)
    val options = buildList {
        add(
            ManageOption(
                title = if (isDefault) "已是默认账本" else "设为默认账本",
                desc = if (isDefault) "默认账本会固定保留在日常列表" else "新账单没有指定账本时会进入这里",
                enabled = !isDefault,
                onClick = { setDefaultBook(target) }
            )
        )
        add(
            ManageOption(
                title = "重命名",
                desc = "回到列表中直接编辑名称，历史账单会同步更新",
                onClick = { startInlineRenameBook(target) }
            )
        )
        add(
            ManageOption(
                title = if (isCollapsed) "移出收纳账本" else "移入收纳账本",
                desc = if (isCollapsed) "重新显示在日常账本列表" else "从日常记账入口收起，仍可展开访问",
                enabled = !isDefault,
                onClick = { toggleBookCollapsed(target) }
            )
        )
        add(
            ManageOption(
                title = "共享账本",
                desc = "创建共享或查看成员、邀请与同步状态",
                onClick = { showSharedLedgerAction(target) }
            )
        )
        add(
            ManageOption(
                title = "删除账本",
                desc = if (isDefault) "默认账本不能删除" else "删除前可选择迁移或处理账单",
                highRisk = true,
                enabled = !isDefault,
                onClick = { deleteBook(target) }
            )
        )
    }

    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_book_delete_options, null, false)
    panel.findViewById<TextView>(R.id.tv_delete_book_title).text = "管理账本「$target」"
    panel.findViewById<TextView>(R.id.tv_delete_book_desc).text =
        if (isCollapsed) "这个账本当前位于收纳账本中" else "选择要执行的整理操作"
    val optionsContainer = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
    val themeCtx = ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting)
    val dialog = AlertDialog.Builder(themeCtx)
        .setView(panel)
        .create()
    options.forEach { opt ->
        val item = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.item_book_delete_option, optionsContainer, false)
        item.findViewById<TextView>(R.id.tv_delete_option_title).text = opt.title
        item.findViewById<TextView>(R.id.tv_delete_option_desc).text = opt.desc
        item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility =
            if (opt.highRisk && opt.enabled) View.VISIBLE else View.GONE
        item.isEnabled = opt.enabled
        item.alpha = if (opt.enabled) 1f else 0.45f
        item.setOnClickListener {
            if (!opt.enabled) return@setOnClickListener
            dialog.dismiss()
            opt.onClick()
        }
        optionsContainer.addView(item)
    }
    panel.findViewById<TextView>(R.id.btn_delete_book_cancel).setOnClickListener { dialog.dismiss() }

    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.86f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}

internal fun HomeBookDrawerController.renameBook(oldName: String, inputName: String) {
    val oldNorm = BookAccountManager.normalizeBookName(oldName)
    val newNorm = BookAccountManager.normalizeBookName(inputName)
    if (newNorm == oldNorm) return
    if (getAvailableBookNames().any { it == newNorm }) {
        Toast.makeText(fragment.requireContext(), "账户名已存在", Toast.LENGTH_SHORT).show()
        return
    }

    fragment.lifecycleScope.launch(Dispatchers.IO) {
        val context = fragment.requireContext().applicationContext
        val db = AppDatabase.getDatabase(context)
        val wasDefault = BookAccountManager.getDefaultBook(context) == oldNorm
        db.bookScopeDao().renameBookReferences(BookAccountManager.rawAliases(oldNorm), newNorm)
        val success = BookAccountManager.renameBookAccount(context, oldNorm, newNorm)
        withContext(Dispatchers.Main) {
            if (!fragment.isAdded) return@withContext
            if (!success) {
                Toast.makeText(fragment.requireContext(), "重命名失败", Toast.LENGTH_SHORT).show()
                return@withContext
            }
            if (getSelectedBookName() == oldNorm) {
                setSelectedBookName(newNorm)
            }
            if (wasDefault) {
                BookAccountManager.setDefaultBook(fragment.requireContext(), newNorm)
            }
            BookAccountManager.setSelectedBook(fragment.requireContext(), getSelectedBookName())
            refreshBookAccounts(reloadTransactions = true)
        }
    }
}

internal fun HomeBookDrawerController.deleteBook(bookName: String) {
    fragment.lifecycleScope.launch {
        val ledger = withContext(Dispatchers.IO) {
            AppDatabase.getDatabase(fragment.requireContext().applicationContext)
                .sharedLedgerDao().getByBookName(BookAccountManager.normalizeBookName(bookName))
        }
        if (ledger != null) showSharedLedgerDetails(bookName, ledger.id) else deleteRegularBook(bookName)
    }
}

internal fun HomeBookDrawerController.deleteRegularBook(bookName: String) {
    val target = BookAccountManager.normalizeBookName(bookName)
    val defaultBook = BookAccountManager.getDefaultBook(fragment.requireContext())
    if (target == BookAccountManager.ALL_BOOK) {
        Toast.makeText(fragment.requireContext(), "「全部账本」是系统入口，不能删除", Toast.LENGTH_SHORT).show()
        return
    }
    if (target == defaultBook) {
        Toast.makeText(fragment.requireContext(), "默认账本不能删除，请先切换默认账本", Toast.LENGTH_SHORT).show()
        return
    }

    val transferCandidates = getAvailableBookNames()
        .map { BookAccountManager.normalizeBookName(it) }
        .filter { it != BookAccountManager.ALL_BOOK && it != target }
        .distinct()

    fragment.lifecycleScope.launch(Dispatchers.IO) {
        val ctx = fragment.requireContext().applicationContext
        val db = AppDatabase.getDatabase(ctx)
        val billCount = BookAccountManager.rawAliases(target).sumOf { alias ->
            db.billDao().countBillsByBookName(alias)
        }
        withContext(Dispatchers.Main) {
            if (billCount == 0) {
                performDeleteBook(
                    target = target,
                    mode = BookDeleteMode.REMOVE_FROM_BOOK_MOVE_TO_DEFAULT,
                    hadBillsBeforeDelete = false
                )
            } else {
                showDeleteBookOptions(target, transferCandidates)
            }
        }
    }
}

internal fun HomeBookDrawerController.showDeleteBookOptions(target: String, transferCandidates: List<String>) {
    dismissKeyboardForDialog()

    val options = listOf(
        DeleteOption(
            title = "迁移到账本后删除",
            desc = "先把账单迁移到其他账本，再删除当前账本",
            onClick = {
                if (transferCandidates.isEmpty()) {
                    Toast.makeText(fragment.requireContext(), "没有可迁移的目标账本", Toast.LENGTH_SHORT).show()
                } else {
                    showTransferTargetPickerAndDelete(target, transferCandidates)
                }
            }
        ),
        DeleteOption(
            title = "仅删除账本",
            desc = "账单迁移到“${BookAccountManager.getDefaultBook(fragment.requireContext())}”，不会丢失记录",
            onClick = {
                showDeleteFollowupConfirmDialog(
                    title = "确认删除账本",
                    message = "删除后，「$target」内账单会迁移到「${BookAccountManager.getDefaultBook(fragment.requireContext())}」。",
                    confirmText = "确认删除",
                    isDanger = false
                ) {
                    performDeleteBook(target, BookDeleteMode.REMOVE_FROM_BOOK_MOVE_TO_DEFAULT)
                }
            }
        ),
        DeleteOption(
            title = "删除账本和账单",
            desc = "删除账单，但不回退资产余额",
            highRisk = true,
            onClick = {
                showDeleteFollowupConfirmDialog(
                    title = "高风险操作确认",
                    message = "将永久删除「$target」内所有账单，且不会回退资产余额。",
                    confirmText = "仍要删除",
                    isDanger = true
                ) {
                    performDeleteBook(target, BookDeleteMode.DELETE_BILLS_KEEP_ASSETS)
                }
            }
        ),
        DeleteOption(
            title = "删除账本并回退资产",
            desc = "删除账单并回退相关资产余额",
            highRisk = true,
            onClick = {
                showDeleteFollowupConfirmDialog(
                    title = "高风险操作确认",
                    message = "将删除「$target」内所有账单并回退资产余额，此操作不可撤销。",
                    confirmText = "仍要删除",
                    isDanger = true
                ) {
                    performDeleteBook(target, BookDeleteMode.DELETE_BILLS_AND_REVERT_ASSETS)
                }
            }
        )
    )

    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_book_delete_options, null, false)
    panel.findViewById<TextView>(R.id.tv_delete_book_title).text = "删除账本「$target」"
    panel.findViewById<TextView>(R.id.tv_delete_book_desc).text = "请选择删除方式"
    val optionsContainer = panel.findViewById<LinearLayout>(R.id.layout_delete_book_options)
    val themeCtx = ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting)
    val popupDialog = AlertDialog.Builder(themeCtx)
        .setView(panel)
        .create()
    options.forEach { opt ->
        val item = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.item_book_delete_option, optionsContainer, false)
        item.findViewById<TextView>(R.id.tv_delete_option_title).text = opt.title
        item.findViewById<TextView>(R.id.tv_delete_option_desc).text = opt.desc
        item.findViewById<TextView>(R.id.tv_delete_option_risk).visibility =
            if (opt.highRisk) View.VISIBLE else View.GONE
        item.setOnClickListener {
            popupDialog.dismiss()
            opt.onClick()
        }
        optionsContainer.addView(item)
    }
    panel.findViewById<TextView>(R.id.btn_delete_book_cancel).setOnClickListener { popupDialog.dismiss() }

    OverlayDialogs.showPageCenterDialog(
        dialog = popupDialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.86f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}

internal fun HomeBookDrawerController.showTransferTargetPickerAndDelete(
    target: String,
    transferCandidates: List<String>
) {
    dismissKeyboardForDialog()
    val themeCtx = ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting)
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_delete_followup_picker, null, false)
    val dialog = AlertDialog.Builder(themeCtx)
        .setView(panel)
        .create()
    panel.findViewById<TextView>(R.id.tv_followup_picker_title).text = "选择迁移目标"
    val optionsContainer = panel.findViewById<LinearLayout>(R.id.layout_followup_picker_options)
    transferCandidates.forEach { candidate ->
        val item = LayoutInflater.from(fragment.requireContext())
            .inflate(R.layout.item_delete_followup_picker_option, optionsContainer, false)
        item.findViewById<TextView>(R.id.tv_followup_picker_option).text = "迁移到「$candidate」"
        item.setOnClickListener {
            dialog.dismiss()
            showDeleteFollowupConfirmDialog(
                title = "确认迁移并删除",
                message = "删除后，「$target」账本内的所有账单将迁移到「$candidate」。",
                confirmText = "迁移并删除",
                isDanger = false
            ) {
                performDeleteBook(
                    target = target,
                    mode = BookDeleteMode.MOVE_TO_OTHER_BOOK,
                    transferToBook = candidate
                )
            }
        }
        optionsContainer.addView(item)
    }
    panel.findViewById<TextView>(R.id.btn_followup_picker_cancel).setOnClickListener { dialog.dismiss() }
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.86f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = false
    )
}

internal fun HomeBookDrawerController.showDeleteFollowupConfirmDialog(
    title: String,
    message: String,
    confirmText: String,
    isDanger: Boolean,
    onConfirm: () -> Unit
) {
    dismissKeyboardForDialog()
    val themeCtx = ContextThemeWrapper(fragment.requireContext(), R.style.Theme_TapAccounting)
    val panel = LayoutInflater.from(fragment.requireContext())
        .inflate(R.layout.dialog_delete_followup_confirm, null, false)
    val dialog = AlertDialog.Builder(themeCtx)
        .setView(panel)
        .create()
    panel.findViewById<TextView>(R.id.tv_followup_confirm_title).text = title
    panel.findViewById<TextView>(R.id.tv_followup_confirm_message).text = message
    panel.findViewById<TextView>(R.id.btn_followup_confirm_cancel).setOnClickListener {
        dialog.dismiss()
    }
    panel.findViewById<TextView>(R.id.btn_followup_confirm_ok).apply {
        text = confirmText
        setBackgroundResource(
            if (isDanger) R.drawable.bg_delete_followup_danger_btn
            else R.drawable.bg_delete_followup_primary_btn
        )
        setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }
    }
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = fragment.requireContext(),
        widthRatio = 0.86f,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = false
    )
}

internal fun HomeBookDrawerController.performDeleteBook(
    target: String,
    mode: BookDeleteMode,
    transferToBook: String? = null,
    hadBillsBeforeDelete: Boolean = true
) {
    fragment.lifecycleScope.launch(Dispatchers.IO) {
        val ctx = fragment.requireContext().applicationContext
        val db = AppDatabase.getDatabase(ctx)
        val aliases = BookAccountManager.rawAliases(target).toSet()

        when (mode) {
            BookDeleteMode.MOVE_TO_OTHER_BOOK -> {
                val destination = transferToBook?.let { BookAccountManager.normalizeBookName(it) }
                if (destination.isNullOrBlank() || destination == target || destination == BookAccountManager.ALL_BOOK) {
                    withContext(Dispatchers.Main) {
                        if (fragment.isAdded) Toast.makeText(fragment.requireContext(), "迁移目标无效", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }
                aliases.forEach { alias ->
                    db.billDao().renameBookName(alias, destination)
                    db.chatMessageDao().renameBookName(alias, destination)
                }
            }
            BookDeleteMode.REMOVE_FROM_BOOK_MOVE_TO_DEFAULT -> {
                val defaultBook = BookAccountManager.getDefaultBook(ctx)
                aliases.forEach { alias ->
                    db.billDao().renameBookName(alias, defaultBook)
                    db.chatMessageDao().renameBookName(alias, defaultBook)
                }
            }
            BookDeleteMode.DELETE_BILLS_KEEP_ASSETS -> {
                aliases.forEach { alias ->
                    db.billDao().deleteAllByBookName(alias)
                    db.chatMessageDao().deleteAllByBookName(alias)
                }
            }
            BookDeleteMode.DELETE_BILLS_AND_REVERT_ASSETS -> {
                db.billDao().backfillAssetLinksByName()
                for (bill in db.billDao().getBillsByBookNamesList(aliases.toList())) {
                    if (!com.taostudio.tapaccounting.logic.deleteBillAndRevertBalanceSafe(db, bill)) return@launch
                }
                aliases.forEach { alias ->
                    db.chatMessageDao().deleteAllByBookName(alias)
                }
            }
        }

        val fallback = transferToBook
            ?.let { BookAccountManager.normalizeBookName(it) }
            ?.takeIf { it != BookAccountManager.ALL_BOOK }
            ?: getAvailableBookNames()
                .map { BookAccountManager.normalizeBookName(it) }
                .firstOrNull { it != BookAccountManager.ALL_BOOK && it != target }

        val removed = BookAccountManager.removeBookAccount(ctx, target, fallback)
        if (removed) {
            cleanupDeletedBookRows(db, target)
        }

        withContext(Dispatchers.Main) {
            if (!fragment.isAdded) return@withContext
            if (!removed) {
                Toast.makeText(fragment.requireContext(), "删除失败", Toast.LENGTH_SHORT).show()
                return@withContext
            }
            if (getSelectedBookName() == target) {
                setSelectedBookName(fallback ?: BookAccountManager.getDefaultBook(fragment.requireContext()))
            }
            BookAccountManager.setSelectedBook(fragment.requireContext(), getSelectedBookName())
            refreshBookAccounts(reloadTransactions = true)
            val tip = when (mode) {
                BookDeleteMode.MOVE_TO_OTHER_BOOK -> "已删除账本，账单已迁移到「$transferToBook」"
                BookDeleteMode.REMOVE_FROM_BOOK_MOVE_TO_DEFAULT ->
                    if (hadBillsBeforeDelete) "已删除账本，账单已迁移到「${BookAccountManager.getDefaultBook(fragment.requireContext())}」"
                    else "已删除空账本"
                BookDeleteMode.DELETE_BILLS_KEEP_ASSETS -> "已删除账本与所有账单（未回退资产）"
                BookDeleteMode.DELETE_BILLS_AND_REVERT_ASSETS -> "已删除账本与所有账单，并回退资产"
            }
            Toast.makeText(fragment.requireContext(), tip, Toast.LENGTH_SHORT).show()
        }
    }
}

internal suspend fun cleanupDeletedBookRows(db: AppDatabase, bookName: String) {
    cleanupDeletedBookAliases(
        aliases = BookAccountManager.rawAliases(bookName),
        countBills = { alias -> db.billDao().countBillsByBookName(alias) },
        getBookByName = { alias -> db.bookDao().getByName(alias) },
        hasSharedLedger = { bookId -> db.sharedLedgerDao().getByBookId(bookId) != null },
        deleteBudgetsByBookId = { bookId -> db.budgetDao().deleteAllByBookId(bookId) },
        deleteBookByName = { alias -> db.bookDao().deleteByName(alias) },
    )
}

internal suspend fun cleanupDeletedBookAliases(
    aliases: List<String>,
    countBills: suspend (String) -> Int,
    getBookByName: suspend (String) -> Book?,
    hasSharedLedger: suspend (Long) -> Boolean,
    deleteBudgetsByBookId: suspend (Long) -> Unit,
    deleteBookByName: suspend (String) -> Int,
): Int {
    var deletedCount = 0
    val candidates = aliases
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .distinct()
    for (alias in candidates) {
        if (countBills(alias) > 0) continue
        val book = getBookByName(alias) ?: continue
        if (hasSharedLedger(book.id)) continue
        deleteBudgetsByBookId(book.id)
        deletedCount += deleteBookByName(alias)
    }
    return deletedCount
}
