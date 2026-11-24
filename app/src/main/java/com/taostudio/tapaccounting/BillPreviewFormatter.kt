package com.taostudio.tapaccounting

import org.json.JSONArray
import java.util.Locale

/**
 * 悬浮账单预览文案的纯归口（纯 Kotlin/JVM，可直接单测）。
 *
 * 由 `AiAssistant` 抽取，金额口径与文案一字不差平移；
 * 需要 `Context.getString(...)` 的文案由调用方先行解析后传入，
 * 本文件只做纯格式化与纯拼接。
 *
 * 注意（SL-02 原样保留）：[formatMoneyWithSymbol] 用
 * `amount % 1.0 == 0.0` 决定整数/两位小数展示，含已知浮点边界，
 * 仅影响预览文案，不影响记账金额。
 */
object BillPreviewFormatter {

    /**
     * capture 模式付款/识别差额（分）。
     * `expectedTotalCents` 非正或缺失时返回 null（调用方据此隐藏差额行）。
     */
    fun captureTotalDiffCents(bills: JSONArray, expectedTotalCents: Long?): Long? {
        val totalCents = expectedTotalCents?.takeIf { it > 0L } ?: return null
        var recognizedCents = 0L
        for (i in 0 until bills.length()) {
            val bill = bills.optJSONObject(i) ?: continue
            val amount = bill.optDouble("amount", Double.NaN)
            if (!amount.isNaN() && amount > 0.0) {
                recognizedCents += Math.round(amount * 100.0)
            }
        }
        return totalCents - recognizedCents
    }

    /** capture 模式的结果页顶部：付款 / 识别合计 / 差额（补“其他”或超出拒绝）。 */
    fun captureTotalPreviewLine(
        bills: JSONArray,
        expectedTotalCents: Long?,
        expectedCurrency: String,
    ): String? {
        val totalCents = expectedTotalCents?.takeIf { it > 0L } ?: return null
        val diff = captureTotalDiffCents(bills, expectedTotalCents) ?: return null
        var recognizedCents = 0L
        for (i in 0 until bills.length()) {
            val bill = bills.optJSONObject(i) ?: continue
            val amount = bill.optDouble("amount", Double.NaN)
            if (!amount.isNaN() && amount > 0.0) {
                recognizedCents += Math.round(amount * 100.0)
            }
        }
        val currency = expectedCurrency
        val totalText = formatMoneyWithSymbol(totalCents / 100.0, currency)
        val recognizedText = formatMoneyWithSymbol(recognizedCents / 100.0, currency)
        return when {
            diff == 0L -> "付款 $totalText · 识别合计 $recognizedText"
            diff > 0L -> "付款 $totalText · 识别合计 $recognizedText · 差额 ${formatMoneyWithSymbol(diff / 100.0, currency)} 将补入「其他」"
            else -> "付款 $totalText · 识别合计 $recognizedText · 已超出，无法入账"
        }
    }

    /**
     * 悬浮窗最终账单预览（多行 + 计数行）。
     * 非展开态最多 8 行；`unnamedBillText`/`recognizingText` 由调用方按
     * `R.string.unnamed_bill` / `R.string.category_recognizing` 传入。
     */
    fun formatOverlayFinalBillPreview(
        bills: JSONArray,
        expanded: Boolean = false,
        unnamedBillText: String,
        recognizingText: String,
        recognizedCountText: (Int) -> String,
    ): String {
        val lines = mutableListOf<String>()
        val limit = if (expanded) bills.length() else 8
        for (i in 0 until minOf(bills.length(), limit)) {
            val bill = bills.optJSONObject(i) ?: continue
            val remark = bill.optString("remarks", bill.optString("remark", "")).ifBlank { unnamedBillText }
            val category = bill.optString("category_name", "")
            val amount = bill.optDouble("amount", Double.NaN).takeUnless { it.isNaN() }
            val currency = bill.optString("currency", "")
            lines += formatOverlayBillPreviewLine(
                remark = remark,
                category = category,
                amount = amount,
                currency = currency,
                recognizingText = recognizingText,
            )
        }
        lines += recognizedCountText(bills.length())
        return lines.joinToString("\n")
    }

    /** 悬浮窗单行预览：备注 + 分类 + 金额（空白段自动丢弃）。 */
    fun formatOverlayBillPreviewLine(
        remark: String,
        category: String,
        amount: Double?,
        currency: String,
        recognizingText: String,
    ): String {
        val amountText = amount?.let { formatMoneyWithSymbol(it, currency) }.orEmpty()
        val categoryText = category.ifBlank { recognizingText }
        return listOf(remark, categoryText, amountText)
            .filter { it.isNotBlank() }
            .joinToString("  ")
    }

    /**
     * 金额 + 币种符号（SL-02：`amount % 1.0 == 0.0` 判整原样保留）。
     */
    fun formatMoneyWithSymbol(amount: Double, currency: String): String {
        val code = currency.uppercase(Locale.ROOT)
        val symbol = when (code) {
            "CNY", "RMB", "CNH" -> "￥"
            "USD" -> "$"
            "EUR" -> "€"
            "GBP" -> "£"
            "JPY" -> "¥"
            "HKD" -> "HK$"
            "TWD" -> "NT$"
            "AUD" -> "A$"
            "CAD" -> "C$"
            "SGD" -> "S$"
            "PLN" -> "zł"
            else -> code.takeIf { it.isNotBlank() }?.let { "$it " }.orEmpty()
        }
        val value = if (amount % 1.0 == 0.0) {
            String.format(Locale.US, "%.0f", amount)
        } else {
            String.format(Locale.US, "%.2f", amount)
        }
        return "$symbol$value"
    }

    /**
     * 多笔结果页摘要（首笔 + 其余笔数提示）。
     * 金额按 `¥%.2f` 格式化后连同备注交给 [firstBillLine]（调用方按
     * `R.string.first_bill_preview` 拼装）；[remainingHint] 按
     * `R.string.remaining_bills_hint` 拼装。
     */
    fun buildMultiBillSummary(
        bills: JSONArray,
        firstAmount: Double,
        firstRemark: String,
        firstBillLine: (remark: String, amountText: String) -> String,
        remainingHint: (count: Int) -> String,
    ): String {
        val previewLines = mutableListOf<String>()
        previewLines += firstBillLine(firstRemark, "¥${String.format("%.2f", firstAmount)}")
        val remaining = bills.length() - 1
        if (remaining > 0) {
            previewLines += remainingHint(remaining)
        }
        return previewLines.joinToString("\n")
    }

    /**
     * 多笔结果页资产摘要（转入/转出账户）。
     * [transferLabel]/[accountLabel]/[emptyText] 由调用方按
     * `R.string.account_transfer_label` / `R.string.account_label_fmt` /
     * `R.string.confirm_then_process` 拼装。
     */
    fun buildMultiBillAssetSummary(
        bills: JSONArray,
        transferLabel: (assets: String, targets: String) -> String,
        accountLabel: (assets: String) -> String,
        emptyText: String,
    ): String {
        val assets = linkedSetOf<String>()
        val targets = linkedSetOf<String>()
        for (i in 0 until bills.length()) {
            val bill = bills.getJSONObject(i)
            bill.optString("asset_name", "").takeIf { it.isNotBlank() }?.let { assets += it }
            bill.optString("to_asset_name", "").takeIf { it.isNotBlank() }?.let { targets += it }
        }
        return when {
            targets.isNotEmpty() && assets.isNotEmpty() ->
                transferLabel(assets.joinToString("、"), targets.joinToString("、"))
            assets.isNotEmpty() ->
                accountLabel(assets.joinToString("、"))
            else ->
                emptyText
        }
    }
}
