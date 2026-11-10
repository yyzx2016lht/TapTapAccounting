package com.taostudio.tapaccounting.capture.ingest

import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.capture.dedup.DuplicateDetector
import com.taostudio.tapaccounting.data.local.entity.Bill
import kotlin.math.roundToLong

/**
 * “最近是不是已经记过这笔钱”的纯逻辑。
 *
 * 除了单笔金额相等，还要识别拆分记账：
 * 37.77 被拆成 8 笔后，没有任何单笔是 37.77，但同一 paymentGroupId 的合计仍是 37.77。
 */
internal object CaptureBillMatch {

    /**
     * 已入账的待记里，是否还有可能和本次是同一笔的记录。
     *
     * 判定优先级：
     * 1. 同来源且双方都有流水号：流水号不同 = 明确两笔；相同 = 同一笔。
     * 2. 没有可比较的流水号时，再看商户名：双方商户名明显不同 = 两笔。
     * 3. 信息不足时返回 true，继续按金额提示「可能已记」，保持原有兜底。
     */
    fun hasPossiblySameRecord(
        recorded: List<PaymentCapture>,
        incoming: PaymentCapture,
    ): Boolean {
        if (recorded.isEmpty()) return true
        return recorded.any { record -> isPossiblySame(incoming, record) }
    }

    private fun isPossiblySame(incoming: PaymentCapture, record: PaymentCapture): Boolean {
        if (record.id == incoming.id) return false
        val incomingTxn = incoming.sourceTxnId?.trim().orEmpty()
        val recordTxn = record.sourceTxnId?.trim().orEmpty()
        if (incomingTxn.isNotEmpty() && recordTxn.isNotEmpty() && incoming.source == record.source) {
            return incomingTxn == recordTxn
        }
        return !DuplicateDetector.merchantsConflict(incoming, record)
    }

    fun matches(bills: List<Bill>, amountCents: Long): Boolean {
        if (amountCents <= 0L) return false
        val expenses = bills.filter {
            it.type == Bill.TYPE_EXPENSE && it.subType != Bill.SUBTYPE_REFUND
        }
        if (expenses.any { (it.amount * 100.0).roundToLong() == amountCents }) return true

        return expenses
            .filter { !it.paymentGroupId.isNullOrBlank() }
            .groupBy { it.paymentGroupId }
            .values
            .any { group ->
                group.sumOf { (it.amount * 100.0).roundToLong() } == amountCents
            }
    }
}
