package com.taostudio.tapaccounting.capture.refund

import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/**
 * 规则未识别退款时的原文兜底。
 *
 * 只在 `billType == 收入` 且文案明确出现「退款 / 退回 / 退还 / refund」时升级为退款；
 * 「返利 / 返现 / 红包」是营销或人情收入，绝不自动当退款。
 */
object RefundSignalDetector {

    private val CHINESE_REFUND_WORDS = listOf("退款", "退回", "退还")
    private val ENGLISH_REFUND_REGEX = Regex("""\brefund\b""", RegexOption.IGNORE_CASE)
    private val NON_REFUND_WORDS = listOf("返利", "返现", "红包")
    private val URL_PREFIXES = listOf("http://", "https://", "weixin://", "alipays://")
    private val HREF_ATTR_REGEX = Regex("""\bhref\s*=\s*("[^"]*"|'[^']*')""", RegexOption.IGNORE_CASE)
    private const val MAX_JSON_DEPTH = 16

    fun isRefundSignal(
        billType: Int?,
        ruleName: String?,
        channel: String?,
        merchant: String?,
        rawJson: String?,
    ): Boolean = shouldMarkRefund(
        billType = billType,
        text = combine(ruleName, channel, merchant, extractRawJsonText(rawJson)),
    )

    fun shouldMarkRefund(billType: Int?, text: String?): Boolean {
        if (billType != LocalBillType.TYPE_INCOME) return false
        val normalized = text?.trim().orEmpty()
        if (normalized.isEmpty()) return false
        val lower = normalized.lowercase()
        if (NON_REFUND_WORDS.any { lower.contains(it) }) return false
        return CHINESE_REFUND_WORDS.any { lower.contains(it) } ||
            ENGLISH_REFUND_REGEX.containsMatchIn(normalized)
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

    private fun extractRawJsonText(rawJson: String?): String? {
        val trimmed = rawJson?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        val values = mutableListOf<String>()
        collectTextFromMaybeJson(trimmed, values, depth = 0)
        return values.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }

    private fun collectTextFromMaybeJson(text: String, out: MutableList<String>, depth: Int) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        if (depth < MAX_JSON_DEPTH) {
            if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
                try {
                    collectFromJsonObject(JSONObject(trimmed), out, depth + 1)
                    return
                } catch (_: JSONException) {
                    // 非合法 JSON 对象时退回按普通文本处理。
                }
            } else if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
                try {
                    collectFromJsonArray(JSONArray(trimmed), out, depth + 1)
                    return
                } catch (_: JSONException) {
                    // 非合法 JSON 数组时退回按普通文本处理。
                }
            }
        }
        sanitizePlainText(trimmed)?.let(out::add)
    }

    private fun collectFromJsonObject(obj: JSONObject, out: MutableList<String>, depth: Int) {
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            collectJsonValue(obj.opt(key), out, depth)
        }
    }

    private fun collectFromJsonArray(arr: JSONArray, out: MutableList<String>, depth: Int) {
        for (i in 0 until arr.length()) {
            collectJsonValue(arr.opt(i), out, depth)
        }
    }

    private fun collectJsonValue(value: Any?, out: MutableList<String>, depth: Int) {
        when (value) {
            is JSONObject -> collectFromJsonObject(value, out, depth)
            is JSONArray -> collectFromJsonArray(value, out, depth)
            is String -> collectTextFromMaybeJson(value, out, depth)
        }
    }

    private fun sanitizePlainText(text: String): String? {
        if (isPureUrl(text)) return null
        val stripped = HREF_ATTR_REGEX.replace(text, " ").trim()
        if (stripped.isEmpty() || isPureUrl(stripped)) return null
        return stripped
    }

    private fun isPureUrl(value: String): Boolean {
        if (value.any { it.isWhitespace() }) return false
        return URL_PREFIXES.any { value.startsWith(it, ignoreCase = true) }
    }
}
