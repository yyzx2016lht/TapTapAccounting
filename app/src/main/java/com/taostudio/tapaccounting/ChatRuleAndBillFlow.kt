package com.taostudio.tapaccounting

import android.content.Intent
import android.text.Selection
import android.util.Log
import android.view.ActionMode
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuItem
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.AiRule
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillRestoreHelper
import com.taostudio.tapaccounting.logic.RuleCorrectionCoordinator
import com.taostudio.tapaccounting.logic.RuleDialogHelper
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.ui.main.home.CalendarActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.coroutines.resume

// ---------------------------------------------------------------------------
// 习惯/规则编辑器与冲突覆盖 / 可视化草稿 / 账单消息动作与撤销 / TTS 与选区分享
// 从 ChatActivity 原样搬出，仅把 private 成员改为同包 internal 访问。
// ---------------------------------------------------------------------------

/**
 * 从单笔账单 JSON 构建摘要文本，用于草稿 naturalSummary 显示。
 * 纯函数，便于 JVM 单测；[ChatActivity.buildSingleBillSummary] 保持原入口。
 */
internal fun buildSingleBillSummaryText(billJson: JSONObject): String {
    val category = billJson.optString("category_name", billJson.optString("categoryName", ""))
    val remark = billJson.optString("remarks", billJson.optString("remark", ""))
    val amount = billJson.optDouble("amount", 0.0)
    val currency = billJson.optString("currency", "CNY")
    val account = billJson.optString("asset_name", billJson.optString("accountName", ""))
    val parts = mutableListOf<String>()
    if (remark.isNotBlank()) parts.add(remark)
    if (category.isNotBlank()) parts.add(category)
    if (amount > 0) parts.add("${String.format("%.2f", amount)} $currency")
    if (account.isNotBlank()) parts.add(account)
    return parts.joinToString(" · ").take(120)
}

/**
 * 从单笔账单 JSON 构建摘要文本，用于草稿 naturalSummary 显示。
 */
fun ChatActivity.buildSingleBillSummary(billJson: JSONObject): String =
    buildSingleBillSummaryText(billJson)

/**
 * 账单时间字符串解析（纯函数，便于 JVM 单测）。
 */
internal fun parseChatTimeToMillis(
    timeStr: String,
    locale: Locale = Locale.getDefault(),
    currentYearProvider: () -> Int = { Calendar.getInstance(locale).get(Calendar.YEAR) },
    nowProvider: () -> Long = { System.currentTimeMillis() }
): Long {
    if (timeStr.isBlank()) return nowProvider()
    val fullFormats = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd HH:mm")
    for (pattern in fullFormats) {
        val parsed = runCatching { SimpleDateFormat(pattern, locale).parse(timeStr)?.time }.getOrNull()
        if (parsed != null) return parsed
    }
    val partialFormats = listOf("MM-dd HH:mm", "MM-dd HH:mm:ss")
    for (pattern in partialFormats) {
        val parsedDate = runCatching { SimpleDateFormat(pattern, locale).parse(timeStr) }.getOrNull() ?: continue
        return Calendar.getInstance(locale).apply {
            val currentYear = currentYearProvider()
            time = parsedDate
            set(Calendar.YEAR, currentYear)
        }.timeInMillis
    }
    return nowProvider()
}

internal fun ChatActivity.parseTimeToMillis(timeStr: String): Long = parseChatTimeToMillis(timeStr)

internal fun ChatActivity.consumePendingHabitSuggestionReply(text: String): Boolean {
    val pending = pendingHabitSuggestion ?: return false
    val normalized = text.trim().lowercase(Locale.getDefault())
    val acceptWords = listOf("是", "好", "好的", "行", "可以", "记住", "加入", "添加", "那就记入记账界面")
    val rejectWords = listOf("不", "不用", "不要", "算了", "否", "不需要")

    return when {
        acceptWords.any { normalized.contains(it) } -> {
            lifecycleScope.launch {
                val outcome = saveRuleWithKeywordConflictPrompt(
                    AiRule(
                        keyword = pending.keyword,
                        targetType = pending.targetType,
                        targetCategory = pending.targetCategory,
                        targetAccount1 = pending.targetAccount1,
                        targetAccount2 = pending.targetAccount2,
                        isEnabled = true
                    )
                )
                when (outcome) {
                    ChatActivity.RuleSaveOutcome.SAVED ->
                        appendAiTextMessage("好呀，已经帮你记成一条记账习惯啦 ${pending.summaryText}", isLoading = false)
                    ChatActivity.RuleSaveOutcome.OVERWRITTEN ->
                        appendAiTextMessage("好呀，检测到同关键词规则，我已用这次内容覆盖旧规则 ${pending.summaryText}", isLoading = false)
                    ChatActivity.RuleSaveOutcome.CANCELED ->
                        appendAiTextMessage("检测到同关键词旧规则，你取消了覆盖，这次就先不保存啦~", isLoading = false)
                }
            }
            pendingHabitSuggestion = null
            true
        }
        rejectWords.any { normalized.contains(it) } -> {
            pendingHabitSuggestion = null
            appendAiTextMessage("好哒，那这次我先不记进习惯里~", isLoading = false)
            true
        }
        else -> false
    }
}

internal fun ChatActivity.buildBillSummary(bills: List<Bill>): String {
    return billCorrectionService.buildBillSummary(bills)
}

internal suspend fun ChatActivity.processBillResult(
    result: JSONObject,
    userText: String,
    bookName: String,
    conversationId: String
): List<Bill> {
    return billCorrectionService.processBillResult(result, userText, bookName, conversationId)
}

internal suspend fun ChatActivity.confirmVisualAccountingDraftInChat(
    summary: String,
    bookName: String,
    conversationId: String
): String? {
    val initialDraft = summary.trim()
    if (initialDraft.isBlank()) return null
    return withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            if (isFinishing || isDestroyed) {
                cont.resume(null)
                return@suspendCancellableCoroutine
            }

            val themeContext = ContextThemeWrapper(this@confirmVisualAccountingDraftInChat, R.style.Theme_TapAccounting)
            val view = LayoutInflater.from(themeContext).inflate(R.layout.dialog_visual_accounting_draft, null)
            val etDraft = view.findViewById<EditText>(R.id.et_visual_draft)
            val btnCancel = view.findViewById<TextView>(R.id.btn_visual_draft_cancel)
            val btnConfirm = view.findViewById<TextView>(R.id.btn_visual_draft_confirm)

            etDraft.setText(initialDraft)
            etDraft.setSelection(initialDraft.length)

            val dialog = AlertDialog.Builder(themeContext)
                .setView(view)
                .create()

            var completed = false
            fun finish(value: String?) {
                if (completed) return
                completed = true
                dialog.setOnDismissListener(null)
                if (cont.isActive) cont.resume(value)
                if (dialog.isShowing) dialog.dismiss()
            }

            btnCancel.setOnClickListener { finish(null) }

            btnConfirm.setOnClickListener {
                val edited = etDraft.text?.toString().orEmpty().trim()
                if (edited.isBlank()) {
                    Utils.toast(this@confirmVisualAccountingDraftInChat, getString(R.string.keep_recognizable_bill_content))
                    return@setOnClickListener
                }
                finish(edited)
            }
            dialog.setOnCancelListener { finish(null) }
            dialog.setOnDismissListener { finish(null) }
            cont.invokeOnCancellation {
                runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                }
            }

            OverlayDialogs.showPageCenterDialog(
                dialog = dialog,
                ctx = this@confirmVisualAccountingDraftInChat,
                widthRatio = 0.92f,
                cancelOnTouchOutside = false,
                useSolidPanelBackground = false
            )
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            if (!dialog.isShowing) finish(null)
        }
    }
}

internal fun ChatActivity.formatBillBrief(bill: Bill): String {
    val typeLabel = when (bill.type) {
        Bill.TYPE_INCOME -> getString(R.string.income)
        Bill.TYPE_TRANSFER -> if (bill.subType == Bill.SUBTYPE_REPAYMENT) getString(R.string.repayment) else getString(R.string.transfer)
        else -> getString(R.string.expense)
    }
    val amountText = String.format(Locale.getDefault(), "%.2f", bill.amount)
    val category = bill.categoryName.ifBlank { getString(R.string.uncategorized) }
    val main = bill.remark.ifBlank { category }
    return "$typeLabel $amountText ${bill.currency} · $main"
}

internal fun ChatActivity.onInteractiveBillAction(item: ChatDisplayItem, bill: Bill, action: Int) {
    // No interactive bill actions remain after agent mode removal.
}

internal fun ChatActivity.maybeShowRuleDialogForChatBillCategoryEdit(
    item: ChatDisplayItem,
    originalBill: Bill,
    updatedBill: Bill
) {
    // 分类或备注变化都走统一修正协调器；没有 provenance 时仍可按备注新建规则。
    RuleCorrectionCoordinator.onUserEditedBill(
        ctx = this,
        billId = updatedBill.id,
        oldCategory = originalBill.categoryName,
        newCategory = updatedBill.categoryName,
        oldRemark = originalBill.remark,
        newRemark = updatedBill.remark,
        onFinished = {},
    )
}

internal fun ChatActivity.openChatRuleEditor(referenceText: String, updatedBill: Bill) {
    RuleDialogHelper.showDialog(
        ctx = this,
        rule = null,
        referenceText = referenceText,
        defaultType = updatedBill.type,
        defaultCat = updatedBill.categoryName,
        defaultAcc1 = null,
        defaultAcc2 = null,
        isOverlay = false,
        categoryOnlyLearnMode = true,
        onSave = { newRule ->
            lifecycleScope.launch {
                when (saveRuleWithKeywordConflictPrompt(newRule)) {
                    ChatActivity.RuleSaveOutcome.SAVED -> Utils.toast(this@openChatRuleEditor, getString(R.string.rule_saved))
                    ChatActivity.RuleSaveOutcome.OVERWRITTEN -> Utils.toast(this@openChatRuleEditor, getString(R.string.rule_overwritten))
                    ChatActivity.RuleSaveOutcome.CANCELED -> Utils.toast(this@openChatRuleEditor, getString(R.string.rule_save_canceled))
                }
            }
        },
        onDelete = null
    )
}

internal suspend fun ChatActivity.saveRuleWithKeywordConflictPrompt(
    newRule: AiRule
): ChatActivity.RuleSaveOutcome = withContext(Dispatchers.IO) {
    val dao = db.accountingRuleDao()
    val keyword = newRule.keyword.trim()
    val conflicts = dao.findAllByKeyword(keyword)

    if (conflicts.isEmpty()) {
        upsertUserAccountingRule(newRule)
        return@withContext ChatActivity.RuleSaveOutcome.SAVED
    }

    val shouldOverwrite = withContext(Dispatchers.Main) {
        promptKeywordOverwrite(keyword = keyword, existingCount = conflicts.size)
    }
    if (!shouldOverwrite) {
        return@withContext ChatActivity.RuleSaveOutcome.CANCELED
    }

    val target = conflicts.first()
    upsertUserAccountingRule(newRule, preferredId = target.id)
    conflicts.drop(1).forEach { duplicate ->
        if (duplicate.id != target.id) dao.deleteById(duplicate.id)
    }
    ChatActivity.RuleSaveOutcome.OVERWRITTEN
}

/** 记账习惯规则统一写入 accounting_rules；旧 ai_rule 只读兼容，不再双写。 */
internal suspend fun ChatActivity.upsertUserAccountingRule(newRule: AiRule, preferredId: Long? = null) {
    val dao = db.accountingRuleDao()
    val keyword = newRule.keyword.trim()
    val now = System.currentTimeMillis()
    val existing = preferredId
        ?.let { id -> dao.findAllByKeyword(keyword).firstOrNull { it.id == id } }
        ?: dao.findAllByKeyword(keyword).firstOrNull()
    val accRule = if (existing != null) {
        existing.copy(
            keyword = keyword,
            targetCategory = newRule.targetCategory,
            targetType = newRule.targetType ?: existing.targetType,
            targetAccount1 = newRule.targetAccount1 ?: existing.targetAccount1,
            targetAccount2 = newRule.targetAccount2 ?: existing.targetAccount2,
            source = AccountingRule.Source.USER,
            enabled = newRule.isEnabled,
            updatedAt = now
        )
    } else {
        AccountingRule(
            id = 0L,
            keyword = keyword,
            matchField = AccountingRule.MatchField.REMARK,
            matchMode = AccountingRule.MatchMode.ALL_TOKENS,
            targetCategory = newRule.targetCategory,
            targetType = newRule.targetType,
            targetAccount1 = newRule.targetAccount1,
            targetAccount2 = newRule.targetAccount2,
            source = AccountingRule.Source.USER,
            enabled = newRule.isEnabled,
            createdAt = now,
            updatedAt = now
        )
    }
    dao.upsert(accRule)
}

internal suspend fun ChatActivity.promptKeywordOverwrite(
    keyword: String,
    existingCount: Int
): Boolean = suspendCancellableCoroutine { cont ->
    if (isFinishing || isDestroyed) {
        cont.resume(false)
        return@suspendCancellableCoroutine
    }
    val dialog = AlertDialog.Builder(ContextThemeWrapper(this, R.style.Theme_TapAccounting))
        .setTitle(getString(R.string.duplicate_rule_dialog_title))
        .setMessage(getString(R.string.duplicate_rule_dialog_message, keyword, existingCount.toString()))
        .setPositiveButton(getString(R.string.continue_and_overwrite)) { d, _ ->
            d.dismiss()
            if (cont.isActive) cont.resume(true)
        }
        .setNegativeButton(getString(R.string.cancel_save)) { d, _ ->
            d.dismiss()
            if (cont.isActive) cont.resume(false)
        }
        .setOnCancelListener {
            if (cont.isActive) cont.resume(false)
        }
        .create()
    OverlayDialogs.showPageCenterDialog(
        dialog = dialog,
        ctx = this,
        cancelOnTouchOutside = true,
        useSolidPanelBackground = true
    )
}

internal fun ChatActivity.billExpandKey(item: ChatDisplayItem): String =
    if (item.dbId > 0L) "db:${item.dbId}" else item.uiKey

internal fun ChatActivity.isBillMessageExpanded(item: ChatDisplayItem): Boolean =
    expandedBillMessageKeys.contains(billExpandKey(item))

internal fun ChatActivity.toggleBillMessageExpand(item: ChatDisplayItem) {
    val key = billExpandKey(item)
    if (key in expandedBillMessageKeys) {
        expandedBillMessageKeys.remove(key)
    } else {
        expandedBillMessageKeys.add(key)
    }
    val idx = displayMessages.indexOfFirst { billExpandKey(it) == key }
    if (idx >= 0) adapter.notifyItemChanged(idx)
}

internal fun ChatActivity.syncBillReplyGrouping() {
    val previous = displayMessages.associate { item ->
        item.uiKey to (item.groupedWithBillReply to item.compactGroupedLayout)
    }
    ChatDisplayLinkHelper.applyBillReplyGrouping(displayMessages)
    displayMessages.forEachIndexed { index, item ->
        val now = item.groupedWithBillReply to item.compactGroupedLayout
        if (previous[item.uiKey] != now) {
            adapter.notifyItemChanged(index)
        }
    }
}

internal fun ChatActivity.showBillDeleteUndo(deletedBillIds: List<Long>, messageDbId: Long) {
    if (deletedBillIds.isEmpty()) return
    Snackbar.make(chatRoot, getString(R.string.chat_bill_deleted_undo_fmt, deletedBillIds.size), Snackbar.LENGTH_LONG)
        .setAction(R.string.undo) {
            lifecycleScope.launch {
                val records = withContext(Dispatchers.IO) {
                    db.deletedBillDao().getByOriginalBillIds(deletedBillIds)
                }
                if (records.isEmpty()) return@launch
                withContext(Dispatchers.IO) {
                    BillRestoreHelper.restoreBills(db, records)
                }
                refreshBillMessageItem(messageDbId)
                syncBillReplyGrouping()
            }
        }
        .show()
}

internal suspend fun ChatActivity.refreshBillMessageItem(messageDbId: Long) {
    val idx = displayMessages.indexOfFirst { it.dbId == messageDbId }
    if (idx < 0) return
    val msg = withContext(Dispatchers.IO) { db.chatMessageDao().getById(messageDbId) } ?: return
    val billIds = parseBillIds(msg.billIds)
    val bills = withContext(Dispatchers.IO) { billIds.mapNotNull { db.billDao().getBillById(it) } }
    val billSnapshots = parseBillsFromMessageContent(msg.content)
    val deprecatedBillIds = parseDeprecatedBillIdsFromContent(msg.content)
    val editedBillIds = parseEditedBillIdsFromContent(msg.content)
    val snapshotOnly = parseSnapshotOnlyFromContent(msg.content)
    val displayBills = if (bills.isNotEmpty()) {
        mergeChatBillSnapshots(bills, billSnapshots)
    } else {
        billSnapshots
    }
    displayMessages[idx] = displayMessages[idx].copy(
        content = msg.content,
        bills = displayBills.toMutableList(),
        isDeprecated = isDeprecatedBillMessage(msg.billIds) || (bills.isEmpty() && !snapshotOnly),
        deprecatedBillIds = deprecatedBillIds.toMutableSet(),
        editedBillIds = editedBillIds.toMutableSet()
    )
    adapter.notifyItemChanged(idx)
}

internal fun ChatActivity.confirmAllBillsInMessage(item: ChatDisplayItem) {
    lifecycleScope.launch {
        val count = withContext(Dispatchers.IO) {
            ChatBillMessageActions.confirmBillsInMessage(
                db = db,
                displayMessages = displayMessages,
                messageDbId = item.dbId,
                formatTime = { ms -> uiHelperController.formatTime(ms) }
            )
        }
        if (count > 0) {
            val idx = displayMessages.indexOfFirst { it.dbId == item.dbId }
            if (idx >= 0) adapter.notifyItemChanged(idx)
            Utils.toast(this@confirmAllBillsInMessage, getString(R.string.toast_bill_confirmed_fmt, count))
        }
    }
}

internal fun ChatActivity.deleteBillsFromMenu(item: ChatDisplayItem) {
    val deletableBills = ChatBillUiHelper.deletableBills(item)
    if (deletableBills.isEmpty()) return
    val message = if (deletableBills.size >= 2) {
        getString(R.string.chat_bill_delete_all_confirm, deletableBills.size)
    } else {
        getString(R.string.chat_bill_delete_confirm)
    }
    uiHelperController.showCustomConfirmDialog(
        getString(R.string.confirm_delete),
        message,
        getString(R.string.confirm_delete),
        true
    ) {
        lifecycleScope.launch {
            val result = ChatBillMessageActions.deleteBillsFromMessage(
                db = db,
                displayMessages = displayMessages,
                messageDbId = item.dbId,
                billsToDelete = deletableBills,
                formatTime = { ms -> uiHelperController.formatTime(ms) }
            )
            val idx = displayMessages.indexOfFirst { it.dbId == item.dbId }
            if (idx >= 0) adapter.notifyItemChanged(idx)
            result?.deletedBillIds?.let { showBillDeleteUndo(it, item.dbId) }
        }
    }
}

internal fun ChatActivity.openBillCalendarForItem(item: ChatDisplayItem) {
    startActivity(Intent(this, CalendarActivity::class.java))
}

internal fun ChatActivity.scrollToBottom(force: Boolean = false) {
    if (!force && isInlineAmountEditing()) return
    if (displayMessages.isEmpty()) return
    val last = displayMessages.lastIndex
    rvMessages.post {
        val lm = chatLayoutManager ?: return@post
        lm.scrollToPosition(last)
        rvMessages.post {
            val lastView = lm.findViewByPosition(last) ?: return@post
            val offset = rvMessages.height - rvMessages.paddingBottom - rvMessages.paddingTop - lastView.height
            if (offset < 0) {
                lm.scrollToPositionWithOffset(last, offset)
            }
            updateScrollToLatestButton()
        }
    }
}

// --- 长按菜单新增动作：全选 / 分享 / 朗读 ---

internal fun ChatActivity.ensureTts(): Boolean {
    if (tts == null) {
        tts = android.speech.tts.TextToSpeech(applicationContext, ttsInitListener)
    }
    return ttsReady
}

internal fun ChatActivity.releaseTts() {
    tts?.stop()
    tts?.shutdown()
    tts = null
    ttsReady = false
}

/**
 * 长按菜单"全选"：让目标 TextView 进入系统选区模式并全选内容。
 * 用 Selection.setSelection(Spannable) 拉起选区工具栏；并设置 customSelectionActionModeCallback
 * 保证部分 ROM/版本上能稳定出现浮动 ActionMode 工具栏（含 Copy / Share 等）。
 */
internal fun ChatActivity.startSelectAllInTextView(tv: TextView) {
    val rawText = tv.text
    if (rawText.isNullOrEmpty()) return
    val savedLongClick = tv.getTag(R.id.tv_ai_text) as? android.view.View.OnLongClickListener
    tv.setTextIsSelectable(true)
    if (tv.text !is android.text.Spannable) {
        tv.setText(rawText, TextView.BufferType.SPANNABLE)
    }
    val text = tv.text
    tv.isFocusable = true
    tv.isFocusableInTouchMode = true
    tv.requestFocus()
    if (text is android.text.Spannable) {
        Selection.setSelection(text, 0, text.length)
    }
    val callback = object : ActionMode.Callback2() {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = true
        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = true
        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = false
        override fun onDestroyActionMode(mode: ActionMode) {
            tv.setTextIsSelectable(false)
            tv.linksClickable = true
            if (savedLongClick != null) {
                tv.setOnLongClickListener(savedLongClick)
            }
        }
    }
    tv.setCustomSelectionActionModeCallback(callback)
    tv.startActionMode(callback, ActionMode.TYPE_FLOATING)
}

internal fun ChatActivity.sharePlainText(text: String) {
    val body = text.trim()
    if (body.isEmpty()) return
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, body)
    }
    try {
        startActivity(Intent.createChooser(intent, getString(R.string.share_chooser_title)))
    } catch (e: Exception) {
        Log.w("Chat", "share failed: ${e.message}")
    }
}

internal fun ChatActivity.readAloudText(text: String) {
    val body = text.trim()
    if (body.isEmpty()) return
    if (ensureTts()) {
        tts?.speak(body, android.speech.tts.TextToSpeech.QUEUE_FLUSH, null, "chat_tts")
    } else {
        // 引擎还在异步初始化，提示用户
        Utils.toast(this, getString(R.string.tts_not_ready))
    }
}
