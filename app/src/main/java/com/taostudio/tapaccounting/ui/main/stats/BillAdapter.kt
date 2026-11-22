package com.taostudio.tapaccounting.ui.main.stats

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.Prefs
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.logic.BillDisplayFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class BillAdapter(private val bills: List<Bill>) : RecyclerView.Adapter<BillAdapter.ViewHolder>() {

    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        val tvCategory: TextView = view.findViewById(R.id.tv_bill_category)
        val tvDetail: TextView = view.findViewById(R.id.tv_bill_detail)
        val tvAmount: TextView = view.findViewById(R.id.tv_bill_amount)
        val tvTime: TextView = view.findViewById(R.id.tv_bill_time)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context).inflate(R.layout.item_home_transaction, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        val bill = bills[position]
        val isTransfer  = bill.type == Bill.TYPE_TRANSFER
        val isRepayment = isTransfer && bill.subType == Bill.SUBTYPE_REPAYMENT
        val isRefund = bill.subType == Bill.SUBTYPE_REFUND
        val categoryText = when {
            isRepayment -> "还款"
            isTransfer  -> "转账"
            else        -> BillDisplayFormatter.formatCategoryByPreference(
                categoryName = bill.categoryName,
                showFullCategory = Prefs.isShowBillFullCategory(holder.itemView.context)
            ).ifBlank { "未分类" }
        }
        val detailSuffix = if (isTransfer) {
            buildString {
                append(bill.accountName)
                if (bill.toAccountName.isNotEmpty()) {
                    append(" -> ")
                    append(bill.toAccountName)
                }
            }
        } else {
            bill.accountName
        }
        val (primary, secondaryBase) = BillDisplayFormatter.resolvePrimarySecondaryText(
            categoryText = categoryText,
            remarkText = bill.remark,
            suffixText = detailSuffix,
            remarkPriority = Prefs.isBillRemarkPriority(holder.itemView.context)
        )
        val secondary = if (isRefund && bill.relatedBillId != null && bill.relatedBillId > 0L) {
            if (secondaryBase.isNotEmpty()) "$secondaryBase · 原账单 #${bill.relatedBillId}"
            else "原账单 #${bill.relatedBillId}"
        } else {
            secondaryBase
        }
        holder.tvCategory.text = primary
        holder.tvDetail.text = secondary.ifBlank { bill.accountName }
        
        val refundAmount = BillDisplayFormatter.refundAmountOfExpenseBill(bill)
        holder.tvAmount.text = if (!isRefund && bill.type == Bill.TYPE_EXPENSE && refundAmount > 0.0) {
            BillDisplayFormatter.buildRefundedExpenseAmountText(
                netAmount = bill.amount,
                originalAmount = BillDisplayFormatter.originalAmountOfExpenseBill(bill),
                currency = bill.currency
            )
        } else {
            val prefix = when (bill.type) {
                Bill.TYPE_EXPENSE -> "-"
                Bill.TYPE_INCOME -> "+"
                else -> ""
            }
            val symbol = com.taostudio.tapaccounting.logic.CurrencyManager.getSymbol(bill.currency)
            "$prefix$symbol${AmountFormatHelper.formatAmount(bill.amount)}"
        }

        val ctx = holder.itemView.context
        if (bill.type == Bill.TYPE_EXPENSE) {
            holder.tvAmount.setTextColor(ContextCompat.getColor(ctx, R.color.expense_color))
        } else if (bill.type == Bill.TYPE_INCOME) {
            holder.tvAmount.setTextColor(ContextCompat.getColor(ctx, R.color.income_color))
        } else {
            holder.tvAmount.setTextColor(ContextCompat.getColor(ctx, R.color.text_tertiary))
        }

        holder.tvTime.visibility = View.VISIBLE
        holder.tvTime.text = dateFormat.format(Date(bill.time))
    }

    override fun getItemCount() = bills.size
}

