package com.taostudio.tapaccounting.capture.ingest

/**
 * 判断原始报文里是否出现“金额”，用于决定未命中规则的原始数据是否值得进历史。
 *
 * 目的：
 * - 普通聊天/营销文案没有金额 → 不落库，避免把历史塞满；
 * - 银行/通知里的 `交易金额:26.61`、`￥12.34`、`26.61元`、`"money":18.00`
 *   这类插件没解析出金额、但规则仍可能命中的样本 → 保留。
 *
 * 只做“像不像金额”的粗判；真正入库的金额仍以规则/插件解析结果为准。
 */
internal object RawAmountDetector {

    private val PATTERNS = listOf(
        // ￥12.34 / ¥12
        Regex("""[￥¥]\s*\d+(?:,\d{3})*(?:\.\d{1,2})?"""),
        // 12.34元 / 12块 / 12块钱
        Regex("""(?<![\d.])\d+(?:,\d{3})*(?:\.\d{1,2})?\s*(?:元|块钱?)"""),
        // 金额:26.61 / 金额 26.61 / "money":18.0 / "amount":1800
        Regex(
            """(?:金额|money|amount(?:Cents)?|amt)\s*["']?\s*(?:[:：=]\s*)?[￥¥]?\s*\d+(?:,\d{3})*(?:\.\d{1,2})?""",
            RegexOption.IGNORE_CASE,
        ),
    )

    fun hasAmount(raw: String?): Boolean {
        if (raw.isNullOrBlank()) return false
        return PATTERNS.any { it.containsMatchIn(raw) }
    }
}
