package com.taostudio.tapaccounting.capture.refund

import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture

/**
 * 规则未识别退款时的原文兜底。
 *
 * 只在 `billType == 收入` 且文案明确出现「退款 / 退回 / 退还 / refund」时升级为退款；
 * 「返利 / 返现 / 红包」是营销或人情收入，绝不自动当退款。
 */
object RefundSignalDetector {

    private val REFUND_WORDS = listOf("退款", "退回", "退还", "refund")
    private val NON_REFUND_WORDS = listOf("返利", "返现", "红包")

    fun isRefundSignal(
        billType: Int?,
        ruleName: String?,
        channel: String?,
        merchant: String?,
        rawJson: String?,
    ): Boolean = shouldMarkRefund(billType, combine(ruleName, channel, merchant, rawJson))

    fun shouldMarkRefund(billType: Int?, text: String?): Boolean {
        if (billType != LocalBillType.TYPE_INCOME) return false
        val normalized = text?.trim().orEmpty()
        if (normalized.isEmpty()) return false
        val lower = normalized.lowercase()
        if (NON_REFUND_WORDS.any { lower.contains(it) }) return false
        return REFUND_WORDS.any { lower.contains(it) }
    }

    fun apply(capture: PaymentCapture): PaymentCapture {
        if (capture.subType == LocalBillType.SUBTYPE_REFUND || capture.needsRefundLink) {
            return capture
        }
        val isSignal = isRefundSignal(
            billType = capture.billType,
            ruleName = capture.ruleName,
            channel = capture.channel,
            merchant = capture.merchant,
            rawJson = capture.rawJson,
        )
        return if (isSignal) {
            capture.copy(
                subType = LocalBillType.SUBTYPE_REFUND,
                needsRefundLink = true,
            )
        } else {
            capture
        }
    }

    /** 入库前的 [CapturePayload] 版本；规则名单独传入，避免先落库再改。 */
    fun apply(
        payload: com.taostudio.tapaccounting.capture.contract.CapturePayload,
        ruleName: String? = null,
    ): com.taostudio.tapaccounting.capture.contract.CapturePayload {
        if (payload.subType == LocalBillType.SUBTYPE_REFUND || payload.needsRefundLink) {
            return payload
        }
        val isSignal = isRefundSignal(
            billType = payload.billType,
            ruleName = ruleName,
            channel = payload.channel,
            merchant = payload.merchant,
            rawJson = payload.rawJson,
        )
        return if (isSignal) {
            payload.copy(
                subType = LocalBillType.SUBTYPE_REFUND,
                needsRefundLink = true,
            )
        } else {
            payload
        }
    }

    private fun combine(vararg parts: String?): String = parts
        .mapNotNull { it?.takeIf { value -> value.isNotBlank() } }
        .joinToString(" ")
}
