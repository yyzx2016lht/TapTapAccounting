package com.taostudio.tapaccounting

import android.graphics.Color
import android.graphics.Paint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.bumptech.glide.load.engine.DiskCacheStrategy
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.repository.CategoryRepository
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import com.taostudio.tapaccounting.logic.BillMutationService
import com.taostudio.tapaccounting.ui.chat.ChatTypingDotsView
import com.taostudio.tapaccounting.ui.dialog.OverlayDialogs
import com.taostudio.tapaccounting.ui.main.home.BillDetailSheetHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.abs

/**
 * AI 文本气泡：流式加载（打字点/状态文案）与 Markdown 正文。
 * 原为 ChatAdapter 的 inner class，这里改为接收 adapter 的顶层类，逻辑逐行保留。
 */
internal class AiTextVH(
    private val adapter: ChatAdapter,
    v: View
) : RecyclerView.ViewHolder(v) {
    private val context = adapter.context
    private val tvText: TextView = v.findViewById(R.id.tv_ai_text)
    private val tvTime: TextView = v.findViewById(R.id.tv_ai_time)
    private val loadingRow: LinearLayout = v.findViewById(R.id.layout_ai_loading_row)
    private val loading: LinearLayout = v.findViewById(R.id.layout_ai_loading)
    private val typingDots: ChatTypingDotsView = v.findViewById(R.id.typing_dots)
    private val tvLoading: TextView = v.findViewById(R.id.tv_ai_loading_text)
    private val ivAvatar: ImageView = v.findViewById(R.id.iv_ai_avatar_msg)
    private val cbSelect: android.widget.CheckBox = v.findViewById(R.id.cb_ai_text_select)
    private val contentColumn: LinearLayout = v.findViewById(R.id.layout_ai_text_content)
    private val nudgeRow: LinearLayout = v.findViewById(R.id.layout_conversation_mode_nudge)
    private val tvNudge: TextView = v.findViewById(R.id.tv_conversation_mode_nudge)
    private val btnSwitchConversationMode: TextView = v.findViewById(R.id.btn_switch_conversation_mode)

    fun bind(item: ChatDisplayItem) {
        val grouped = item.groupedWithBillReply
        val density = itemView.resources.displayMetrics.density
        val avatarSlot = (38 * density).toInt()
        val avatarGap = (10 * density).toInt()
        ivAvatar.visibility = if (grouped) View.GONE else View.VISIBLE
        (contentColumn.layoutParams as ViewGroup.MarginLayoutParams).marginStart =
            if (grouped) avatarSlot + avatarGap else 0
        val verticalPad = context.resources.getDimensionPixelSize(R.dimen.chat_msg_spacing_vertical)
        val compactTop = (2 * density).toInt()
        val topPad = if (item.compactGroupedLayout) compactTop else verticalPad
        itemView.setPadding(itemView.paddingLeft, topPad, itemView.paddingRight, verticalPad)
        tvTime.text = adapter.formatChatMessageTime(item.timestamp)
        tvTime.visibility = if (!grouped && adapter.shouldShowTimestamp(adapterPosition, item.timestamp)) {
            View.VISIBLE
        } else {
            View.GONE
        }
        adapter.loadAiAvatar(ivAvatar)
        cbSelect.visibility = if (adapter.isVoiceSelectionMode() && !item.isLoading && item.content.isNotBlank()) View.VISIBLE else View.GONE
        cbSelect.isChecked = adapter.isMessageSelected(item)
        if (item.isLoading) {
            loadingRow.visibility = View.VISIBLE
            tvText.visibility = View.GONE
            nudgeRow.visibility = View.GONE
            updateLoadingText(item.content)
        } else {
            loadingRow.visibility = View.GONE
            tvText.visibility = View.VISIBLE
            ChatMarkdownFormatter.applyTo(tvText, item.content)
            if (item.showConversationModeNudge && item.content.isNotBlank()) {
                // nudge 指向「另一个模式」：对话模式 → 提示去记账；记账模式 → 提示去对话
                val conversationMode = adapter.isConversationMode()
                tvNudge.text = context.getString(
                    if (conversationMode) R.string.chat_accounting_mode_nudge
                    else R.string.chat_conversation_mode_nudge
                )
                btnSwitchConversationMode.text = context.getString(
                    if (conversationMode) R.string.chat_switch_accounting_mode
                    else R.string.chat_switch_conversation_mode
                )
                nudgeRow.visibility = View.VISIBLE
                btnSwitchConversationMode.setOnClickListener { adapter.onSwitchConversationModeClick() }
                nudgeRow.setOnClickListener { adapter.onSwitchConversationModeClick() }
            } else {
                nudgeRow.visibility = View.GONE
                btnSwitchConversationMode.setOnClickListener(null)
                nudgeRow.setOnClickListener(null)
            }
        }
        tvText.setTextIsSelectable(false)
        tvText.alpha = if (adapter.isVoiceSelectionMode() && adapter.isMessageSelected(item)) 0.8f else 1f
        itemView.setOnClickListener {
            if (adapter.isVoiceSelectionMode() && !item.isLoading && item.content.isNotBlank()) {
                adapter.onToggleVoiceSelection(item)
            }
        }
        val aiLongClick = View.OnLongClickListener {
            if (item.isLoading || item.content.isBlank()) return@OnLongClickListener false
            adapter.onShowTextMessageMenu(tvText, item)
            true
        }
        tvText.setTag(R.id.tv_ai_text, aiLongClick)
        tvText.setOnLongClickListener(aiLongClick)
        itemView.setOnLongClickListener(aiLongClick)
    }

    fun updateLoadingText(text: String) {
        val display = text.trim()
        if (isTransientStatusText(display)) {
            // 状态阶段：小气泡 = 打字点 + 状态文案（同一气泡内展示进度）
            loadingRow.visibility = View.VISIBLE
            tvText.visibility = View.GONE
            typingDots.visibility = View.VISIBLE
            tvLoading.visibility = if (display.isEmpty()) View.GONE else View.VISIBLE
            if (display.isNotEmpty()) tvLoading.text = display
            return
        }
        // 流式正文阶段：直接使用与最终消息完全相同的气泡和 Markdown 渲染（字号/颜色/边距/宽度一致），
        // 边接收边排版，`**加粗**` 这类标记不再以原文裸露；链接等定稿后再启用交互。
        loadingRow.visibility = View.GONE
        tvText.visibility = View.VISIBLE
        typingDots.visibility = View.GONE
        tvLoading.visibility = View.GONE
        ChatMarkdownFormatter.applyTo(tvText, display)
        tvText.linksClickable = false
        tvText.movementMethod = null
    }
}

/**
 * AI 账单卡片：批量摘要、展开/收起、单笔分类编辑、内联金额编辑、删除与撤销。
 * 原为 ChatAdapter 的 inner class，这里改为接收 adapter 的顶层类，逻辑逐行保留。
 */
internal class AiBillVH(
    private val adapter: ChatAdapter,
    v: View
) : RecyclerView.ViewHolder(v) {
    private val context = adapter.context
    private val tvTime: TextView = v.findViewById(R.id.tv_ai_bill_time)
    private val container: LinearLayout = v.findViewById(R.id.container_bills)
    private val ivAvatar: ImageView = v.findViewById(R.id.iv_ai_avatar_bill)
    private val tvHint: TextView = v.findViewById(R.id.tv_ai_bill_hint)
    private val tvBillBatchSummary: TextView = v.findViewById(R.id.tv_bill_batch_summary)
    private val btnExpandBills: TextView = v.findViewById(R.id.btn_expand_bills)
    private val layoutBillBatchActions: LinearLayout = v.findViewById(R.id.layout_bill_batch_actions)
    private val btnConfirmAll: TextView = v.findViewById(R.id.btn_confirm_all_bills)
    private val btnDeleteAll: TextView = v.findViewById(R.id.btn_delete_all_bills)

    fun bind(item: ChatDisplayItem) {
        tvTime.text = adapter.formatChatMessageTime(item.timestamp)
        tvTime.visibility = if (adapter.shouldShowTimestamp(adapterPosition, item.timestamp)) View.VISIBLE else View.GONE
        adapter.loadAiAvatar(ivAvatar)
        tvHint.visibility = if (item.billHint.isBlank()) View.GONE else View.VISIBLE
        if (item.billHint.isBlank()) {
            tvHint.text = ""
        } else {
            ChatMarkdownFormatter.applyTo(tvHint, item.billHint)
        }

        val expanded = adapter.isBillMessageExpanded(item)
        val summary = ChatBillUiHelper.buildBatchSummaryText(item.bills, item.deprecatedBillIds)
        if (item.bills.size >= 2 && summary.isNotBlank()) {
            tvBillBatchSummary.visibility = View.VISIBLE
            tvBillBatchSummary.text = summary
        } else {
            tvBillBatchSummary.visibility = View.GONE
            tvBillBatchSummary.text = ""
        }

        val hiddenCount = ChatBillUiHelper.hiddenBillCount(item, expanded)
        when {
            hiddenCount > 0 -> {
                btnExpandBills.visibility = View.VISIBLE
                btnExpandBills.text = context.getString(R.string.chat_bill_expand_more_fmt, hiddenCount)
                btnExpandBills.setOnClickListener { adapter.onToggleBillExpand(item) }
            }
            expanded && item.bills.size > ChatBillUiHelper.COLLAPSED_BILL_VISIBLE_COUNT -> {
                btnExpandBills.visibility = View.VISIBLE
                btnExpandBills.text = context.getString(R.string.chat_bill_collapse)
                btnExpandBills.setOnClickListener { adapter.onToggleBillExpand(item) }
            }
            else -> {
                btnExpandBills.visibility = View.GONE
                btnExpandBills.setOnClickListener(null)
            }
        }

        container.removeAllViews()
        val displayBills = ChatBillUiHelper.billsForDisplay(item, expanded)

        displayBills.forEach { bill ->
            val deprecated = item.isDeprecated || item.deprecatedBillIds.contains(bill.id)
            val card = LayoutInflater.from(itemView.context)
                .inflate(R.layout.item_chat_bill_card, container, false)
            val tvCat = card.findViewById<TextView>(R.id.tv_chat_bill_category)
            val tvDetail = card.findViewById<TextView>(R.id.tv_chat_bill_detail)
            val tvAmount = card.findViewById<TextView>(R.id.tv_chat_bill_amount)
            val etAmount = card.findViewById<EditText>(R.id.et_chat_bill_amount)
            val tvBillTime = card.findViewById<TextView>(R.id.tv_chat_bill_time)
            val ivIcon = card.findViewById<ImageView>(R.id.iv_chat_bill_icon)
            val iconContainer = card.findViewById<View>(R.id.layout_chat_bill_icon_container)
            val btnEdit = card.findViewById<TextView>(R.id.btn_chat_bill_edit_category)
            val btnDelete = card.findViewById<TextView>(R.id.btn_chat_bill_delete)
            val tvEditedTag = card.findViewById<TextView>(R.id.tv_chat_bill_edited_tag)
            val isEdited = item.editedBillIds.contains(bill.id)
            val isTransfer = bill.type == Bill.TYPE_TRANSFER
            val showCategoryIcon = Prefs.isShowBillCategoryIcon(context)
            val showFullCategory = Prefs.isShowBillFullCategory(context)
            val remarkPriority = Prefs.isBillRemarkPriority(context)

            val categoryText = when (bill.type) {
                Bill.TYPE_TRANSFER -> context.getString(R.string.transfer)
                else -> BillDisplayFormatter.formatCategoryByPreference(bill.categoryName, showFullCategory).ifBlank { context.getString(R.string.uncategorized) }
            }
            val (primaryText, secondaryText) = BillDisplayFormatter.resolvePrimarySecondaryText(
                categoryText = categoryText,
                remarkText = bill.remark,
                suffixText = bill.accountName,
                remarkPriority = remarkPriority
            )
            tvCat.text = primaryText
            tvDetail.text = secondaryText
            tvDetail.visibility = if (secondaryText.isBlank()) View.GONE else View.VISIBLE
            val sign = when (bill.type) {
                Bill.TYPE_INCOME -> "+"
                Bill.TYPE_TRANSFER -> ""
                else -> "-"
            }
            val formattedAbs = AmountFormatHelper.formatAmount(abs(bill.amount))
            val amountText = String.format(Locale.getDefault(), "%.2f", bill.amount)
            tvAmount.text = "${sign}¥$formattedAbs"
            val amountColor = when (bill.type) {
                Bill.TYPE_INCOME -> ContextCompat.getColor(context, R.color.income_color)
                Bill.TYPE_TRANSFER -> ContextCompat.getColor(context, R.color.text_tertiary)
                else -> ContextCompat.getColor(context, R.color.expense_color)
            }
            val amountBgRes = when (bill.type) {
                Bill.TYPE_INCOME -> R.drawable.bg_chat_bill_amount_tag_income
                Bill.TYPE_TRANSFER -> R.drawable.bg_chat_bill_amount_tag_transfer
                else -> R.drawable.bg_chat_bill_amount_tag_expense
            }
            val amountBgActiveRes = when (bill.type) {
                Bill.TYPE_INCOME -> R.drawable.bg_chat_bill_amount_tag_income_active
                Bill.TYPE_TRANSFER -> R.drawable.bg_chat_bill_amount_tag_transfer_active
                else -> R.drawable.bg_chat_bill_amount_tag_expense_active
            }
            tvAmount.setTextColor(amountColor)
            etAmount.setTextColor(amountColor)
            tvAmount.setBackgroundResource(amountBgRes)
            etAmount.setBackgroundResource(amountBgActiveRes)
            etAmount.setText(amountText)
            etAmount.setSelection(etAmount.text?.length ?: 0)
            tvAmount.visibility = View.VISIBLE
            etAmount.visibility = View.GONE
            tvBillTime.text = adapter.formatTime(bill.time)
            if (deprecated) {
                val strike = Paint.STRIKE_THRU_TEXT_FLAG
                tvCat.paintFlags = tvCat.paintFlags or strike
                tvDetail.paintFlags = tvDetail.paintFlags or strike
                tvAmount.paintFlags = tvAmount.paintFlags or strike
                tvBillTime.paintFlags = tvBillTime.paintFlags or strike
                card.alpha = 0.55f
                btnEdit.visibility = View.GONE
                btnDelete.visibility = View.GONE
                etAmount.isEnabled = false
            } else if (isEdited) {
                // 已编辑状态：显示标签，保留正常卡片信息，但隐藏操作入口
                tvEditedTag.visibility = View.VISIBLE
                card.alpha = 1f
                btnEdit.visibility = View.GONE
                btnDelete.visibility = View.GONE
                etAmount.isEnabled = true
            } else {
                card.alpha = 1f
                tvEditedTag.visibility = View.GONE
                btnEdit.visibility = if (isTransfer) View.GONE else View.VISIBLE
                btnDelete.visibility = View.VISIBLE
                etAmount.isEnabled = true
            }
            val iconTint = when (bill.type) {
                0 -> ContextCompat.getColor(context, R.color.expense_color)
                1 -> ContextCompat.getColor(context, R.color.income_color)
                else -> ContextCompat.getColor(context, R.color.text_tertiary)
            }
            if (!showCategoryIcon) {
                iconContainer.setBackgroundColor(Color.TRANSPARENT)
                iconContainer.layoutParams = iconContainer.layoutParams.apply {
                    val widthPx = (iconContainer.resources.displayMetrics.density * 10).toInt()
                    val heightPx = (iconContainer.resources.displayMetrics.density * 38).toInt()
                    width = widthPx
                    height = heightPx
                }
                ivIcon.clearColorFilter()
                ivIcon.layoutParams = ivIcon.layoutParams.apply {
                    val px = (ivIcon.resources.displayMetrics.density * 6).toInt()
                    width = px
                    height = px
                }
                val dotRes = when (bill.type) {
                    Bill.TYPE_EXPENSE -> R.drawable.bg_bill_dot_expense
                    Bill.TYPE_INCOME -> R.drawable.bg_bill_dot_income
                    else -> R.drawable.bg_bill_dot_neutral
                }
                ivIcon.setImageResource(dotRes)
            } else {
                iconContainer.setBackgroundResource(R.drawable.bg_chat_bill_icon_container)
                iconContainer.layoutParams = iconContainer.layoutParams.apply {
                    val widthPx = (iconContainer.resources.displayMetrics.density * 38).toInt()
                    val heightPx = (iconContainer.resources.displayMetrics.density * 38).toInt()
                    width = widthPx
                    height = heightPx
                }
                ivIcon.layoutParams = ivIcon.layoutParams.apply {
                    val px = (ivIcon.resources.displayMetrics.density * 26).toInt()
                    width = px
                    height = px
                }
                ivIcon.setImageResource(android.R.drawable.ic_menu_info_details)
                ivIcon.setColorFilter(iconTint)
                adapter.lifecycleScope.launch {
                    val iconUrl = withContext(Dispatchers.IO) {
                        CategoryIconHelper.findCategoryIcon(context, bill.categoryName, bill.type)
                    }
                    if (iconUrl.isNotBlank()) {
                        Glide.with(ivIcon.context)
                            .load(iconUrl)
                            .diskCacheStrategy(DiskCacheStrategy.DATA)
                            .into(ivIcon)
                    }
                }
            }

            btnEdit.setOnClickListener {
                if (deprecated) return@setOnClickListener
                val pickerType = if (bill.type == Bill.TYPE_INCOME) Prefs.TYPE_INCOME else Prefs.TYPE_EXPENSE
                val categoryDbType = if (bill.type == Bill.TYPE_INCOME) 1 else 0
                OverlayDialogs.showGridCategoryPicker(context, bill.categoryName, pickerType) { selected ->
                    val originalBill = bill.copy()
                    adapter.lifecycleScope.launch {
                        try {
                            val updated = withContext(Dispatchers.IO) {
                                val categoryEntity = CategoryRepository(adapter.db.categoryDao()).findCategoryByDisplayName(
                                    categoryDbType,
                                    selected
                                )
                                BillMutationService.replaceBill(
                                    db = adapter.db,
                                    oldBill = bill,
                                    newBill = bill.copy(categoryName = selected, categoryId = categoryEntity?.id)
                                )
                            }
                            val msgIdx = adapter.displayMessages.indexOfFirst { it.dbId == item.dbId }
                            if (msgIdx >= 0) {
                                val rowIdx = adapter.displayMessages[msgIdx].bills.indexOfFirst { it.id == bill.id }
                                if (rowIdx >= 0) {
                                    adapter.displayMessages[msgIdx].bills[rowIdx] = updated
                                    adapter.notifyItemChanged(msgIdx)
                                }
                            }
                            adapter.onMaybeShowRuleDialogForChatBillCategoryEdit(item, originalBill, updated)
                        } catch (e: Exception) {
                            Utils.toast(context, context.getString(R.string.toast_save_failed))
                        }
                    }
                }
            }
            var savingAmount = false
            fun closeInlineAmountEdit(hideKeyboardNow: Boolean) {
                if (hideKeyboardNow) adapter.hideSoftKeyboard(etAmount)
                etAmount.clearFocus()
                etAmount.visibility = View.GONE
                tvAmount.visibility = View.VISIBLE
                tvAmount.setBackgroundResource(amountBgRes)
                if (adapter.getInlineAmountEditingBillId() == bill.id) {
                    adapter.setInlineAmountEditingBillId(null)
                }
            }
            fun startInlineAmountEdit() {
                if (deprecated || savingAmount) return
                if (adapter.getInlineAmountEditingBillId() != null && adapter.getInlineAmountEditingBillId() != bill.id) {
                    Utils.toast(context, context.getString(R.string.toast_finish_amount_edit))
                    return
                }
                adapter.setInlineAmountEditingBillId(bill.id)
                tvAmount.visibility = View.GONE
                etAmount.visibility = View.VISIBLE
                tvAmount.setBackgroundResource(amountBgRes)
                etAmount.setBackgroundResource(amountBgActiveRes)
                etAmount.setText(String.format(Locale.getDefault(), "%.2f", bill.amount))
                etAmount.setSelection(etAmount.text?.length ?: 0)
                etAmount.requestFocus()
                adapter.showSoftKeyboard(etAmount)
            }
            fun commitInlineAmountEdit() {
                if (deprecated || savingAmount || etAmount.visibility != View.VISIBLE) return
                val value = etAmount.text?.toString().orEmpty().trim()
                val editedAmount = value.toDoubleOrNull()
                if (editedAmount == null || !editedAmount.isFinite() || editedAmount <= 0.0) {
                    Utils.toast(context, context.getString(R.string.toast_invalid_amount))
                    etAmount.requestFocus()
                    return
                }
                val changed = abs(editedAmount - bill.amount) > 0.000001
                if (!changed) {
                    closeInlineAmountEdit(hideKeyboardNow = true)
                    return
                }
                savingAmount = true
                adapter.lifecycleScope.launch {
                    try {
                        val updated = withContext(Dispatchers.IO) {
                            val updatedBill = when {
                                bill.subType == Bill.SUBTYPE_REFUND -> bill.copy(amount = editedAmount)
                                bill.type == Bill.TYPE_EXPENSE -> bill.copy(amount = editedAmount, originalAmount = editedAmount)
                                else -> bill.copy(amount = editedAmount)
                            }
                            BillMutationService.replaceBill(
                                db = adapter.db,
                                oldBill = bill,
                                newBill = updatedBill
                            )
                        }
                        closeInlineAmountEdit(hideKeyboardNow = true)
                        val msgIdx = adapter.displayMessages.indexOfFirst { it.dbId == item.dbId }
                        if (msgIdx >= 0) {
                            val rowIdx = adapter.displayMessages[msgIdx].bills.indexOfFirst { it.id == bill.id }
                            if (rowIdx >= 0) {
                                adapter.displayMessages[msgIdx].bills[rowIdx] = updated
                                adapter.notifyItemChanged(msgIdx)
                            }
                        }
                    } catch (e: Exception) {
                        Utils.toast(context, context.getString(R.string.toast_save_failed))
                    } finally {
                        savingAmount = false
                    }
                }
            }
            tvAmount.setOnClickListener { startInlineAmountEdit() }
            card.setOnClickListener {
                if (deprecated || savingAmount || etAmount.visibility == View.VISIBLE) return@setOnClickListener
                if (bill.id > 0L) {
                    BillDetailSheetHelper.showBillDetailSheet(
                        context = context,
                        lifecycleOwner = context,
                        bill = bill,
                        onBillChanged = {
                            adapter.lifecycleScope.launch {
                                adapter.markBillCardsDeleted(item.dbId, listOf(bill.id))
                            }
                        }
                    )
                }
            }
            etAmount.setOnEditorActionListener { _, actionId, event ->
                val imeDone = actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                val enterDown = event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                    event.action == android.view.KeyEvent.ACTION_DOWN
                if (imeDone || enterDown) {
                    commitInlineAmountEdit()
                    true
                } else {
                    false
                }
            }
            etAmount.setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus && !savingAmount && etAmount.visibility == View.VISIBLE) {
                    closeInlineAmountEdit(hideKeyboardNow = false)
                }
            }
            btnDelete.setOnClickListener {
                if (deprecated) return@setOnClickListener
                adapter.showCustomConfirmDialog(
                    context.getString(R.string.confirm_delete),
                    context.getString(R.string.chat_bill_delete_confirm),
                    context.getString(R.string.confirm_delete),
                    true
                ) {
                    adapter.lifecycleScope.launch {
                        val result = ChatBillMessageActions.deleteBillsFromMessage(
                            db = adapter.db,
                            displayMessages = adapter.displayMessages,
                            messageDbId = item.dbId,
                            billsToDelete = listOf(bill),
                            formatTime = adapter.formatTime
                        )
                        val msgIdx = adapter.displayMessages.indexOfFirst { it.dbId == item.dbId }
                        if (msgIdx >= 0) {
                            adapter.notifyItemChanged(msgIdx)
                        }
                        result?.deletedBillIds?.let { adapter.onBillsDeleted(it, item.dbId) }
                    }
                }
            }

            container.addView(card)
        }
        container.alpha = if (item.isDeprecated) 0.55f else 1f

        val deletableBills = ChatBillUiHelper.deletableBills(item)
        val confirmableCount = ChatBillUiHelper.confirmableBills(item).size
        val showBatchActions = deletableBills.size >= 2 || confirmableCount > 0
        layoutBillBatchActions.visibility = if (showBatchActions) View.VISIBLE else View.GONE
        if (deletableBills.size >= 2) {
            btnDeleteAll.visibility = View.VISIBLE
            btnDeleteAll.text = context.getString(R.string.chat_bill_delete_all_fmt, deletableBills.size)
            btnDeleteAll.setOnClickListener {
                val count = deletableBills.size
                adapter.showCustomConfirmDialog(
                    context.getString(R.string.confirm_delete),
                    context.getString(R.string.chat_bill_delete_all_confirm, count),
                    context.getString(R.string.confirm_delete),
                    true
                ) {
                    adapter.lifecycleScope.launch {
                        val result = ChatBillMessageActions.deleteBillsFromMessage(
                            db = adapter.db,
                            displayMessages = adapter.displayMessages,
                            messageDbId = item.dbId,
                            billsToDelete = deletableBills,
                            formatTime = adapter.formatTime
                        )
                        val msgIdx = adapter.displayMessages.indexOfFirst { it.dbId == item.dbId }
                        if (msgIdx >= 0) {
                            adapter.notifyItemChanged(msgIdx)
                        }
                        result?.deletedBillIds?.let { adapter.onBillsDeleted(it, item.dbId) }
                    }
                }
            }
        } else {
            btnDeleteAll.visibility = View.GONE
            btnDeleteAll.setOnClickListener(null)
        }
        if (confirmableCount > 0) {
            btnConfirmAll.visibility = View.VISIBLE
            btnConfirmAll.text = context.getString(R.string.chat_bill_confirm_all_fmt, confirmableCount)
            btnConfirmAll.setOnClickListener { adapter.onConfirmAllBills(item) }
        } else {
            btnConfirmAll.visibility = View.GONE
            btnConfirmAll.setOnClickListener(null)
        }

        itemView.setOnLongClickListener {
            adapter.onShowBillMessageMenu(container, item)
            true
        }
    }
}
