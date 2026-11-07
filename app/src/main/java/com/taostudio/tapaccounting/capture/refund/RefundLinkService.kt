package com.taostudio.tapaccounting.capture.refund

import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.Bill

/**
 * 退款手动关联落库。
 *
 * 自动匹配已取消：退款关联全部由用户显式选择。
 * 真正的退款账单仍在入账时
 * 由 [com.taostudio.tapaccounting.logic.BillMutationService.saveRefundBill] 生成。
 */
object RefundLinkService {

    suspend fun link(
        db: AppDatabase,
        captureId: String,
        billId: Long?,
    ): PaymentCapture? {
        val existing = db.paymentCaptureDao().findById(captureId) ?: return null
        db.paymentCaptureDao().updateRefundSourceBillId(
            id = captureId,
            billId = billId,
            needsLink = billId == null,
            updatedAt = System.currentTimeMillis(),
        )
        return existing.copy(
            refundSourceBillId = billId,
            needsRefundLink = billId == null,
        )
    }

    fun isRefund(capture: PaymentCapture): Boolean =
        capture.subType == LocalBillType.SUBTYPE_REFUND || capture.needsRefundLink

    fun normalizeMillis(value: Long): Long =
        if (value in 1..9_999_999_999L) value * 1000L else value
}
