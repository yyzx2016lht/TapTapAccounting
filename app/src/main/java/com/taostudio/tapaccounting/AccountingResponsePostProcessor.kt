package com.taostudio.tapaccounting

import android.content.Context
import com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine
import com.taostudio.tapaccounting.capture.rules.RuleMatch
import com.taostudio.tapaccounting.data.local.entity.Bill
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * AI 记账响应后处理的纯归口（JSON 变换集中地，可直接单测纯部分）。
 *
 * 由 `AIService` 抽取，解析口径与覆盖语义一字不差平移；
 * `AIService` 保留同名方法仅做委托转发，外部调用方与既有单测零感知。
 *
 * 调用管线顺序铁律（禁碰区 5，不可调换）：
 * `parseAnalyzeResult` → `enforceExpenseForReceiptSummaries` →
 * `normalizeAccountingWithLocalRules` → `applyLocalRuleOverrideOnResult`
 * （后两者嵌套：normalize 内按开关调用 override 后再 normalize 一次）。
 * `markVisualAccountingReviewDraft` 的 `requires_review` / `source_kind`
 * 标记缺一不可（下游待记/气泡依赖）。
 */
object AccountingResponsePostProcessor {

    /** 助手回复正文：优先 `assistant_reply`，回退 `reply`。 */
    fun extractAccountingAssistantReply(root: JSONObject): String {
        return root.optString("assistant_reply", "").trim()
            .ifBlank { root.optString("reply", "").trim() }
    }

    /**
     * 解析模型原文为标准结构（`{bills:[...]}`）。
     * 数组原文直接包一层；单体含 `amount` 包一层；`no_bill` 原样返回。
     */
    fun parseAnalyzeResult(finalContent: String): JSONObject? {
        val cleaned = cleanJsonString(finalContent)
        val json = try {
            if (cleaned.startsWith("[")) {
                val array = org.json.JSONArray(cleaned)
                JSONObject().apply { put("bills", array) }
            } else {
                JSONObject(cleaned)
            }
        } catch (e: Exception) {
            throw IllegalArgumentException("AI响应非JSON: ${cleaned.take(50)}...")
        }
        if (json.optBoolean("no_bill", false)) {
            return json
        }
        return when {
            json.has("bills") -> json
            json.has("amount") -> JSONObject().apply { put("bills", JSONArray().put(json)) }
            else -> throw IllegalArgumentException("AI 返回的数据缺少关键字段 'bills' 或 'amount'")
        }
    }

    /**
     * 小票强制支出：疑似小票/消费汇总输入时，把 `type ∈ {0,1}` 的账单
     * 一律按支出（`type = 0`）落账；转账/还款不动。
     */
    fun enforceExpenseForReceiptSummaries(root: JSONObject, userInput: String) {
        if (!looksLikeReceiptExpenseSummary(userInput)) return
        if (root.has("bills")) {
            val billsArr = root.getJSONArray("bills")
            for (i in 0 until billsArr.length()) {
                val bill = billsArr.getJSONObject(i)
                if (bill.optInt("type", 0) in 0..1) bill.put("type", 0)
            }
        } else if (root.has("amount")) {
            if (root.optInt("type", 0) in 0..1) root.put("type", 0)
        }
    }

    /** 疑似小票/消费汇总：消费信号 ≥2 且无收入信号。 */
    fun looksLikeReceiptExpenseSummary(text: String): Boolean {
        val normalized = text.lowercase()
        val expenseSignals = listOf("购买", "花了", "总计花费", "小票", "receipt", "discount", "visa",
            "mastercard", "刷卡", "支付", "超市", "商店", "biedronka", "pln", "eur")
        val incomeSignals = listOf("工资", "收入", "收款", "收到", "到账", "退款到账", "报销到账", "转入", "打款给我")
        return expenseSignals.count { normalized.contains(it) } >= 2 && incomeSignals.none { normalized.contains(it) }
    }

    /**
     * 单条本地规则强覆盖（纯 JSON 变换，可单测）。
     * 直接在已解析的 JSONObject 上原地修改，保证规则的 type / category_name /
     * asset_name / to_asset_name 不会再被后续步骤覆盖。
     * 还款规则（`targetType == 3`）规范化为 `type=2 + subType=1 + 分类“还款”`。
     */
    fun applyRuleMatchToBill(bill: JSONObject, ruleMatch: RuleMatch) {
        ruleMatch.targetType?.takeIf { it in 0..3 }?.let { t ->
            bill.put("type", if (t == 3) 2 else t)
            if (t == 3) {
                bill.put("subType", 1)
                bill.put("category_name", "还款")
            }
        }
        if (!ruleMatch.categoryName.isNullOrEmpty()) {
            bill.put("category_name", ruleMatch.categoryName)
        }
        if (!ruleMatch.targetAccount1.isNullOrEmpty()) {
            bill.put("asset_name", ruleMatch.targetAccount1)
        }
        if (!ruleMatch.targetAccount2.isNullOrEmpty()) {
            bill.put("to_asset_name", ruleMatch.targetAccount2)
        }
        bill.put("rule_id", ruleMatch.ruleId)
    }

    /**
     * 本地规则强覆盖（最终裁决，suspend 外壳：逐条解析规则后走纯 [applyRuleMatchToBill]）。
     */
    suspend fun applyLocalRuleOverrideOnResult(ctx: Context, root: JSONObject, userInput: String) {
        suspend fun applyRulesToBill(bill: JSONObject) {
            val remarks = bill.optString("remarks", "").trim()
                .ifEmpty { bill.optString("remark", "").trim() }
            val ruleMatch = AccountingRuleEngine.matchAiBill(ctx, userInput, remarks) ?: return
            applyRuleMatchToBill(bill, ruleMatch)
        }

        try {
            if (root.has("bills")) {
                val billsArr = root.getJSONArray("bills")
                for (i in 0 until billsArr.length()) {
                    applyRulesToBill(billsArr.getJSONObject(i))
                }
            } else if (root.has("amount")) {
                applyRulesToBill(root)
            }
            android.util.Log.d("AIService", "Local rule override applied")
        } catch (e: Exception) {
            android.util.Log.d("AIService", "applyLocalRuleOverrideOnResult error: ${e.javaClass.simpleName}")
        }
    }

    /**
     * 规范化 AI 记账结果，并在开启本地规则覆盖时按关键词强制纠正。
     * 文字记账与图片直出共用，保证规则行为一致。
     */
    internal suspend fun normalizeAccountingWithLocalRules(
        ctx: Context,
        root: JSONObject,
        promptContext: AIAccountingPromptContext,
        referenceText: String
    ) {
        normalizeAccountingResult(
            root = root,
            expenseCats = promptContext.expenseCats,
            incomeCats = promptContext.incomeCats,
            assetNames = promptContext.assetNames,
            assetFeatureEnabled = promptContext.assetFeatureEnabled,
            referenceText = referenceText,
            assetCurrencyMap = promptContext.assetCurrencyMap,
            availableBooks = promptContext.availableBooks
        )
        if (!Prefs.isLocalRuleOverrideEnabled(ctx)) return

        applyLocalRuleOverrideOnResult(ctx, root, referenceText.trim())
        normalizeAccountingResult(
            root = root,
            expenseCats = promptContext.expenseCats,
            incomeCats = promptContext.incomeCats,
            assetNames = promptContext.assetNames,
            assetFeatureEnabled = promptContext.assetFeatureEnabled,
            referenceText = referenceText,
            assetCurrencyMap = promptContext.assetCurrencyMap,
            availableBooks = promptContext.availableBooks
        )
    }

    /**
     * 视觉记账待复核标记：根与每条 bill 同步写 `source_kind` / `requires_review`。
     * `no_bill` 直接返回，不写任何标记。
     */
    fun markVisualAccountingReviewDraft(
        root: JSONObject,
        sourceKind: String,
        naturalSummary: String = "",
        includePaymentMethod: Boolean = true
    ): JSONObject {
        if (root.optBoolean("no_bill", false)) return root
        root.put("source_kind", sourceKind)
        root.put("requires_review", true)
        val summary = naturalSummary.trim().ifBlank {
            root.optString("natural_summary", "").trim().ifBlank {
                buildVisualAccountingNaturalSummary(root, includePaymentMethod)
            }
        }
        if (summary.isNotBlank()) root.put("natural_summary", summary)

        val riskFlags = root.optJSONArray("risk_flags") ?: JSONArray()
        collectVisualAccountingRiskFlags(root, includePaymentMethod).forEach { flag ->
            if (!jsonArrayContains(riskFlags, flag)) riskFlags.put(flag)
        }
        root.put("risk_flags", riskFlags)

        if (root.has("bills")) {
            val bills = root.getJSONArray("bills")
            for (i in 0 until bills.length()) {
                val bill = bills.optJSONObject(i) ?: continue
                bill.put("source_kind", sourceKind)
                bill.put("requires_review", true)
                if (summary.isNotBlank()) bill.put("natural_summary", summary)
            }
        }
        return root
    }

    private fun buildVisualAccountingNaturalSummary(root: JSONObject, includePaymentMethod: Boolean): String {
        val bills = root.optJSONArray("bills") ?: JSONArray().put(root)
        if (bills.length() == 0) return ""
        val lines = mutableListOf<String>()
        for (i in 0 until bills.length()) {
            val bill = bills.optJSONObject(i) ?: continue
            val type = bill.optInt("type", 0)
            val subType = bill.optInt("subType", 0)
            val amount = bill.optDouble("amount", 0.0)
            val currency = bill.optString("currency", "CNY").ifBlank { "CNY" }
            val remark = bill.optString("remarks", bill.optString("remark", "")).ifBlank { "待确认" }
            val time = bill.optString("time", "").ifBlank { "待确认" }
            val asset = bill.optString("asset_name", "").ifBlank { "待确认" }
            val toAsset = bill.optString("to_asset_name", "")
            val category = bill.optString("category_name", "").ifBlank { "待确认" }
            val accountText = if (toAsset.isNotBlank()) "$asset -> $toAsset" else asset
            val paymentText = if (includePaymentMethod) "，账户 $accountText" else ""
            lines += "${i + 1}. ${visualTypeLabel(type, subType)} ${formatVisualAmount(amount, currency)}，$remark，时间 $time$paymentText，分类 $category"
        }
        return lines.joinToString("\n")
    }

    private fun collectVisualAccountingRiskFlags(root: JSONObject, includePaymentMethod: Boolean): Set<String> {
        val flags = linkedSetOf<String>()
        val bills = root.optJSONArray("bills") ?: JSONArray().put(root)
        for (i in 0 until bills.length()) {
            val bill = bills.optJSONObject(i) ?: continue
            if (bill.optDouble("amount", 0.0) <= 0.0) flags += "unclear_amount"
            if (includePaymentMethod && bill.optString("asset_name", "").isBlank()) flags += "missing_asset"
            if (bill.optString("remarks", bill.optString("remark", "")).isBlank()) flags += "unclear_item"
            if (bill.optString("category_name", "").isBlank()) flags += "unclear_category"
            if (bill.optString("time", "").isBlank()) flags += "missing_time"
        }
        return flags
    }

    private fun visualTypeLabel(type: Int, subType: Int): String = when {
        type == Bill.TYPE_INCOME -> "收入"
        type == Bill.TYPE_TRANSFER && subType == Bill.SUBTYPE_REPAYMENT -> "还款"
        type == Bill.TYPE_TRANSFER -> "转账"
        else -> "支出"
    }

    private fun formatVisualAmount(amount: Double, currency: String): String {
        val formatted = String.format(Locale.getDefault(), "%.2f", amount)
        val prefix = if (currency.equals("CNY", ignoreCase = true)) "¥" else "$currency "
        return "$prefix$formatted"
    }

    private fun jsonArrayContains(array: JSONArray, value: String): Boolean {
        for (i in 0 until array.length()) {
            if (array.optString(i) == value) return true
        }
        return false
    }
}
