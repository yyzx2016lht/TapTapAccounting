package com.taostudio.tapaccounting.ui.recurring

import android.content.res.ColorStateList
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.recyclerview.widget.RecyclerView
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.RecurringFrequency
import com.taostudio.tapaccounting.data.local.entity.RecurringPattern
import com.taostudio.tapaccounting.data.local.entity.RecurringStatus
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class RecurringPatternAdapter(
    private val onConfirm: (RecurringPattern) -> Unit,
    private val onDismiss: (RecurringPattern) -> Unit,
    private val onRestorePending: (RecurringPattern) -> Unit,
    private val onEdit: (RecurringPattern) -> Unit,
    private val onSelectionChanged: (Int) -> Unit
) : RecyclerView.Adapter<RecurringPatternAdapter.ViewHolder>() {

    private val items = mutableListOf<RecurringPattern>()
    private val selectedIds = mutableSetOf<Long>()
    private var selectionMode = false
    private val df = SimpleDateFormat("MM-dd", Locale.getDefault())
    private val fullDf = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    fun submitList(newItems: List<RecurringPattern>) {
        items.clear()
        items.addAll(newItems)
        selectedIds.retainAll(newItems.map { it.id }.toSet())
        if (selectedIds.isEmpty()) selectionMode = false
        onSelectionChanged(selectedIds.size)
        notifyDataSetChanged()
    }

    fun selectedItems(): List<RecurringPattern> = items.filter { selectedIds.contains(it.id) }

    fun clearSelection() {
        selectionMode = false
        selectedIds.clear()
        onSelectionChanged(0)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_recurring_pattern, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    override fun getItemCount() = items.size

    inner class ViewHolder(itemView: View) : RecyclerView.ViewHolder(itemView) {
        private val tvMerchant: TextView = itemView.findViewById(R.id.tv_merchant_key)
        private val tvAmount: TextView = itemView.findViewById(R.id.tv_amount_approx)
        private val tvStatus: TextView = itemView.findViewById(R.id.tv_recurring_status)
        private val tvSubtitle: TextView = itemView.findViewById(R.id.tv_recurring_subtitle)
        private val ivSelected: ImageView = itemView.findViewById(R.id.iv_recurring_selected)
        private val layoutActions: View = itemView.findViewById(R.id.layout_actions)
        private val btnConfirm: TextView = itemView.findViewById(R.id.btn_confirm)
        private val btnDismiss: TextView = itemView.findViewById(R.id.btn_dismiss)

        fun bind(pattern: RecurringPattern) {
            val context = itemView.context
            tvMerchant.text = pattern.merchantKey
            tvAmount.text = context.getString(
                R.string.recurring_amount_approx,
                AmountFormatHelper.formatAmount(pattern.amountApprox)
            )
            tvAmount.setTextColor(
                ContextCompat.getColor(
                    context,
                    when (pattern.billType) {
                        Bill.TYPE_INCOME -> R.color.income_color
                        Bill.TYPE_TRANSFER -> R.color.text_primary
                        else -> R.color.expense_color
                    }
                )
            )

            val frequencyText = when (pattern.frequency) {
                RecurringFrequency.WEEKLY -> context.getString(R.string.recurring_frequency_weekly)
                RecurringFrequency.MONTHLY -> context.getString(R.string.recurring_frequency_monthly)
                RecurringFrequency.YEARLY -> context.getString(R.string.recurring_frequency_yearly)
            }
            val dateText = pattern.nextExpectedAt?.let { expectedAt ->
                "下次 ${formatShortDate(expectedAt)}"
            } ?: "上次 ${formatShortDate(pattern.lastSeenAt)}"

            val categoryOrType = pattern.categoryName
                ?.let { BillDisplayFormatter.normalizeCategoryDisplayName(it) }
                ?.ifBlank { null }
                ?: typeLabel(pattern)
            val metaText = if (pattern.toAccountName.isNotBlank()) {
                val from = pattern.accountName?.trim().orEmpty()
                if (from.isNotEmpty()) "$from -> ${pattern.toAccountName}" else pattern.toAccountName
            } else {
                categoryOrType
            }
            tvSubtitle.text = listOf(frequencyText, dateText, metaText)
                .filter { it.isNotBlank() }
                .joinToString(" · ")

            val now = System.currentTimeMillis()
            val dueSoonAt = now + 3L * 24L * 3600_000L
            val (statusText, statusColorRes) = when {
                pattern.nextExpectedAt != null && pattern.nextExpectedAt < now ->
                    context.getString(R.string.recurring_status_overdue) to R.color.expense_color
                pattern.nextExpectedAt != null && pattern.nextExpectedAt <= dueSoonAt ->
                    context.getString(R.string.recurring_status_due_soon) to R.color.warning_color
                pattern.status == RecurringStatus.SUGGESTED ->
                    context.getString(R.string.recurring_status_suggested) to R.color.brand_primary
                pattern.status == RecurringStatus.CONFIRMED ->
                    context.getString(R.string.recurring_status_tracking) to R.color.income_color
                pattern.status == RecurringStatus.DISMISSED ->
                    context.getString(R.string.recurring_status_muted) to R.color.text_tertiary
                else -> context.getString(R.string.recurring_status_suggested) to R.color.brand_primary
            }
            val statusColor = ContextCompat.getColor(context, statusColorRes)
            tvStatus.text = statusText
            tvStatus.setTextColor(statusColor)
            tvStatus.setBackgroundResource(R.drawable.bg_budget_status_pill)
            tvStatus.backgroundTintList = ColorStateList.valueOf(
                ColorUtils.setAlphaComponent(statusColor, 0x1F)
            )

            val selected = selectedIds.contains(pattern.id)
            ivSelected.visibility = if (selectionMode) View.VISIBLE else View.GONE
            if (selected) {
                ivSelected.setBackgroundResource(R.drawable.bg_recurring_checkbox_checked)
                ivSelected.setImageResource(R.drawable.ic_check)
                ivSelected.imageTintList = ColorStateList.valueOf(
                    ContextCompat.getColor(context, android.R.color.white)
                )
            } else {
                ivSelected.setBackgroundResource(R.drawable.bg_recurring_checkbox_unchecked)
                ivSelected.setImageDrawable(null)
            }
            itemView.alpha = if (selectionMode && !selected) 0.72f else 1f
            itemView.setOnClickListener {
                if (selectionMode) {
                    toggleSelection(pattern)
                } else {
                    onEdit(pattern)
                }
            }
            itemView.setOnLongClickListener {
                selectionMode = true
                toggleSelection(pattern)
                true
            }

            when (pattern.status) {
                RecurringStatus.SUGGESTED -> {
                    layoutActions.visibility = View.VISIBLE
                    btnConfirm.visibility = View.VISIBLE
                    btnDismiss.visibility = View.VISIBLE
                    btnConfirm.text = context.getString(R.string.recurring_add_to_mine)
                    btnDismiss.text = context.getString(R.string.recurring_stop_reminding)
                    btnConfirm.setOnClickListener { onConfirm(pattern) }
                    btnDismiss.setOnClickListener { onDismiss(pattern) }
                }
                RecurringStatus.CONFIRMED -> {
                    layoutActions.visibility = View.GONE
                    btnConfirm.visibility = View.GONE
                    btnDismiss.visibility = View.GONE
                }
                RecurringStatus.DISMISSED -> {
                    layoutActions.visibility = View.VISIBLE
                    btnConfirm.visibility = View.VISIBLE
                    btnDismiss.visibility = View.GONE
                    btnConfirm.text = context.getString(R.string.recurring_restore_pending)
                    btnConfirm.setOnClickListener { onRestorePending(pattern) }
                }
            }
        }

        private fun toggleSelection(pattern: RecurringPattern) {
            if (selectedIds.contains(pattern.id)) {
                selectedIds.remove(pattern.id)
            } else {
                selectedIds.add(pattern.id)
            }
            if (selectedIds.isEmpty()) selectionMode = false
            onSelectionChanged(selectedIds.size)
            notifyDataSetChanged()
        }

        private fun formatShortDate(timeMillis: Long): String {
            val nowCal = Calendar.getInstance()
            val targetCal = Calendar.getInstance().apply { timeInMillis = timeMillis }
            return if (nowCal.get(Calendar.YEAR) == targetCal.get(Calendar.YEAR)) {
                df.format(Date(timeMillis))
            } else {
                fullDf.format(Date(timeMillis))
            }
        }

        private fun typeLabel(pattern: RecurringPattern): String {
            val context = itemView.context
            return when {
                pattern.billType == com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_INCOME ->
                    context.getString(R.string.income)
                pattern.billType == com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_TRANSFER &&
                    pattern.billSubType == com.taostudio.tapaccounting.data.local.entity.Bill.SUBTYPE_REPAYMENT ->
                    context.getString(R.string.repayment)
                pattern.billType == com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_TRANSFER ->
                    context.getString(R.string.transfer)
                else -> context.getString(R.string.expense)
            }
        }
    }
}
