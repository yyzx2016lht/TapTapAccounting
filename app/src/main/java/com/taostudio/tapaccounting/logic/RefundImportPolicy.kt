package com.taostudio.tapaccounting.logic

/**
 * 退款入账的显式决策。
 *
 * 退款没有关联原账单时，绝不能静默降级成普通收入；只有用户明确选择
 * 「按普通收入记」才允许走普通收入分支。
 */
enum class RefundImportAction {
    /** 不是退款，按普通账单处理。 */
    NORMAL,

    /** 退款且已有关联原账单，走 saveRefundBill。 */
    LINKED_REFUND,

    /** 退款但缺原账单：保留待记，返回 needs_refund_link。 */
    NEEDS_REFUND_LINK,

    /** 用户显式选择按普通收入记。 */
    AS_NORMAL_INCOME,
}

object RefundImportPolicy {

    fun decide(
        isRefund: Boolean,
        needsRefundLink: Boolean,
        relatedBillId: Long?,
        asNormalIncome: Boolean,
    ): RefundImportAction {
        if (!isRefund && !needsRefundLink) return RefundImportAction.NORMAL
        if (asNormalIncome) return RefundImportAction.AS_NORMAL_INCOME
        if (relatedBillId != null && relatedBillId > 0L) return RefundImportAction.LINKED_REFUND
        return RefundImportAction.NEEDS_REFUND_LINK
    }
}
