package com.taostudio.tapaccounting.ui.budget

import android.content.Context
import android.content.res.ColorStateList
import android.widget.ProgressBar
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import com.taostudio.tapaccounting.AmountFormatHelper
import com.taostudio.tapaccounting.R
import com.taostudio.tapaccounting.logic.BudgetService

/** 预算相关页面共用的配色与格式，阈值与统计页预算概览一致（80% 预警、100% 超支）。 */
internal object BudgetUi {

    /** 单条预算金额上限：拦住误触键盘输入的天文数字，同时远高于日常预算。 */
    const val MAX_BUDGET_AMOUNT = 1_000_000_000.0

    /**
     * 新增/编辑预算共用的金额校验：拒绝空白、非法数字、NaN/Infinity、0 或负值，
     * 以及超过 [MAX_BUDGET_AMOUNT] 的误触输入。
     */
    fun parseAmount(text: CharSequence?): Double? {
        val amount = text?.toString()?.trim()?.toDoubleOrNull() ?: return null
        if (!amount.isFinite()) return null
        if (amount <= 0.0 || amount > MAX_BUDGET_AMOUNT) return null
        return amount
    }

    fun money(amount: Double): String = "¥${AmountFormatHelper.formatAmount(amount)}"

    fun usageColor(context: Context, spent: Double, budget: Double): Int {
        val usedPercent = if (budget > 0.0) spent / budget else 0.0
        return context.getColor(
            when {
                usedPercent >= 1.0 -> R.color.expense_color
                usedPercent >= 0.8 -> R.color.warning_color
                else -> R.color.income_color
            }
        )
    }

    fun statusColor(context: Context, status: BudgetService.BudgetStatus): Int = context.getColor(
        when (status) {
            BudgetService.BudgetStatus.EXCEEDED -> R.color.expense_color
            BudgetService.BudgetStatus.WARNING -> R.color.warning_color
            BudgetService.BudgetStatus.NORMAL -> R.color.income_color
        }
    )

    fun neutralColor(context: Context): Int = context.getColor(R.color.stats_segmented_text_inactive)

    fun bindPill(view: TextView, text: String, color: Int) {
        view.text = text
        view.setTextColor(color)
        view.setBackgroundResource(R.drawable.bg_budget_status_pill)
        view.backgroundTintList = ColorStateList.valueOf(ColorUtils.setAlphaComponent(color, 0x1F))
    }

    fun bindProgress(bar: ProgressBar, spent: Double, budget: Double, color: Int) {
        bar.progress = if (budget > 0.0) ((spent / budget) * 100).toInt().coerceIn(0, 100) else 0
        bar.progressTintList = ColorStateList.valueOf(color)
    }
}
