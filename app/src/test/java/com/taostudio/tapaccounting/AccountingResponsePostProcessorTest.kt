package com.taostudio.tapaccounting

import com.taostudio.tapaccounting.capture.rules.RuleMatch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slice 1：AI 响应后处理单测。
 * 锁定管线顺序不变量：`parseAnalyzeResult` → `enforceExpenseForReceiptSummaries`
 * →（`normalizeAccountingWithLocalRules`）→ `applyLocalRuleOverrideOnResult`，
 * 并锁定 `requires_review` / `source_kind` 标记。
 *
 * 说明：`normalizeAccountingWithLocalRules` 的完整 suspend 链需要 Context/DB，
 * 此处用 JSON 输入模拟“小票强制支出 + 本地规则覆盖”的交互，
 * 验证顺序语义（强制支出先把收入压成支出，最终本地规则覆盖说了算）。
 */
class AccountingResponsePostProcessorTest {

    // ---- extractAccountingAssistantReply ----

    @Test
    fun reply_prefersAssistantReply() {
        assertEquals(
            "记好了",
            AccountingResponsePostProcessor.extractAccountingAssistantReply(
                JSONObject().put("assistant_reply", "记好了").put("reply", "备用")
            )
        )
        assertEquals(
            "备用",
            AccountingResponsePostProcessor.extractAccountingAssistantReply(JSONObject().put("reply", "备用"))
        )
        assertEquals(
            "",
            AccountingResponsePostProcessor.extractAccountingAssistantReply(JSONObject())
        )
    }

    // ---- parseAnalyzeResult ----

    @Test
    fun parse_objectWithBillsPassesThrough() {
        val root = AccountingResponsePostProcessor.parseAnalyzeResult(
            """{"bills":[{"amount":10.0,"type":0}]}"""
        )!!
        assertEquals(1, root.getJSONArray("bills").length())
    }

    @Test
    fun parse_singleAmountWrapped() {
        val root = AccountingResponsePostProcessor.parseAnalyzeResult(
            """{"amount":10.0,"type":0}"""
        )!!
        assertEquals(10.0, root.getJSONArray("bills").getJSONObject(0).getDouble("amount"), 0.0)
    }

    @Test
    fun parse_arrayWrapped() {
        val root = AccountingResponsePostProcessor.parseAnalyzeResult(
            """[{"amount":10.0}]"""
        )!!
        assertEquals(1, root.getJSONArray("bills").length())
    }

    @Test
    fun parse_noBillPassesThrough() {
        val root = AccountingResponsePostProcessor.parseAnalyzeResult("""{"no_bill":true}""")!!
        assertTrue(root.getBoolean("no_bill"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun parse_missingKeysThrows() {
        AccountingResponsePostProcessor.parseAnalyzeResult("""{"foo":1}""")
    }

    @Test(expected = IllegalArgumentException::class)
    fun parse_nonJsonThrows() {
        AccountingResponsePostProcessor.parseAnalyzeResult("not json at all {{{")
    }

    // ---- looksLikeReceiptExpenseSummary / enforceExpenseForReceiptSummaries ----

    @Test
    fun receipt_twoExpenseSignalsNoIncome() {
        assertTrue(AccountingResponsePostProcessor.looksLikeReceiptExpenseSummary("超市小票，刷卡支付总计花费100"))
        assertFalse(AccountingResponsePostProcessor.looksLikeReceiptExpenseSummary("超市买菜"))
        assertFalse(AccountingResponsePostProcessor.looksLikeReceiptExpenseSummary("超市小票，工资到账了"))
    }

    @Test
    fun enforce_receiptForcesExpenseButKeepsTransfer() {
        val root = JSONObject().put(
            "bills",
            JSONArray()
                .put(JSONObject().put("amount", 10.0).put("type", 1))
                .put(JSONObject().put("amount", 20.0).put("type", 2))
        )
        AccountingResponsePostProcessor.enforceExpenseForReceiptSummaries(root, "超市小票，刷卡支付总计花费30")
        val bills = root.getJSONArray("bills")
        assertEquals(0, bills.getJSONObject(0).getInt("type"))
        assertEquals(2, bills.getJSONObject(1).getInt("type"))
    }

    @Test
    fun enforce_nonReceiptLeavesTypesAlone() {
        val root = JSONObject().put(
            "bills",
            JSONArray().put(JSONObject().put("amount", 10.0).put("type", 1))
        )
        AccountingResponsePostProcessor.enforceExpenseForReceiptSummaries(root, "今天天气不错")
        assertEquals(1, root.getJSONArray("bills").getJSONObject(0).getInt("type"))
    }

    @Test
    fun enforce_singleAmountRoot() {
        val root = JSONObject().put("amount", 10.0).put("type", 1)
        AccountingResponsePostProcessor.enforceExpenseForReceiptSummaries(root, "超市小票，刷卡支付总计花费10")
        assertEquals(0, root.getInt("type"))
    }

    // ---- 管线顺序不变量：小票强制支出 → 本地规则覆盖（覆盖说了算） ----

    @Test
    fun pipeline_receiptEnforceThenLocalRuleOverride() {
        // 模型把小票记成收入；按管线，先强制支出，再被本地规则纠正。
        val root = AccountingResponsePostProcessor.parseAnalyzeResult(
            """{"bills":[{"amount":88.0,"type":1,"remarks":"超市购物"}]}"""
        )!!
        AccountingResponsePostProcessor.enforceExpenseForReceiptSummaries(root, "超市小票，刷卡支付总计花费88")
        assertEquals(0, root.getJSONArray("bills").getJSONObject(0).getInt("type"))

        // 本地规则命中：纠正为收入 + 分类 + 账户（模拟 applyLocalRuleOverrideOnResult 的纯核心）。
        val match = RuleMatch(
            ruleId = 7L,
            keyword = "超市",
            categoryName = "日用",
            targetType = 1,
            targetAccount1 = "微信",
            targetAccount2 = null,
            source = "test",
            matchedText = "超市"
        )
        AccountingResponsePostProcessor.applyRuleMatchToBill(root.getJSONArray("bills").getJSONObject(0), match)

        val bill = root.getJSONArray("bills").getJSONObject(0)
        assertEquals(1, bill.getInt("type"))
        assertEquals("日用", bill.getString("category_name"))
        assertEquals("微信", bill.getString("asset_name"))
        assertEquals(7L, bill.getLong("rule_id"))
    }

    @Test
    fun ruleMatch_repaymentNormalizesToTransferSubtype() {
        val bill = JSONObject().put("amount", 100.0).put("type", 0)
        val match = RuleMatch(
            ruleId = 9L,
            keyword = "还款",
            categoryName = null,
            targetType = 3,
            targetAccount1 = "招商银行",
            targetAccount2 = "支付宝",
            source = "test",
            matchedText = "还款"
        )
        AccountingResponsePostProcessor.applyRuleMatchToBill(bill, match)
        assertEquals(2, bill.getInt("type"))
        assertEquals(1, bill.getInt("subType"))
        assertEquals("还款", bill.getString("category_name"))
        assertEquals("招商银行", bill.getString("asset_name"))
        assertEquals("支付宝", bill.getString("to_asset_name"))
    }

    // ---- markVisualAccountingReviewDraft：requires_review / source_kind ----

    @Test
    fun draft_marksRootAndEveryBill() {
        val root = JSONObject().put(
            "bills",
            JSONArray()
                .put(JSONObject().put("amount", 10.0).put("type", 0))
                .put(JSONObject().put("amount", 20.0).put("type", 0))
        )
        AccountingResponsePostProcessor.markVisualAccountingReviewDraft(
            root,
            sourceKind = "receipt_image",
            naturalSummary = "两笔支出",
            includePaymentMethod = false
        )
        assertEquals("receipt_image", root.getString("source_kind"))
        assertTrue(root.getBoolean("requires_review"))
        assertEquals("两笔支出", root.getString("natural_summary"))
        for (i in 0 until 2) {
            val bill = root.getJSONArray("bills").getJSONObject(i)
            assertEquals("receipt_image", bill.getString("source_kind"))
            assertTrue(bill.getBoolean("requires_review"))
            assertEquals("两笔支出", bill.getString("natural_summary"))
        }
    }

    @Test
    fun draft_noBillWritesNothing() {
        val root = JSONObject().put("no_bill", true)
        AccountingResponsePostProcessor.markVisualAccountingReviewDraft(root, sourceKind = "receipt_image")
        assertFalse(root.has("source_kind"))
        assertFalse(root.has("requires_review"))
    }

    @Test
    fun draft_buildsSummaryAndRiskFlagsWhenMissing() {
        val root = JSONObject().put(
            "bills",
            JSONArray().put(JSONObject().put("amount", 0.0).put("type", 0))
        )
        AccountingResponsePostProcessor.markVisualAccountingReviewDraft(
            root,
            sourceKind = "screen_capture",
            includePaymentMethod = true
        )
        assertTrue(root.getString("natural_summary").isNotBlank())
        val flags = root.getJSONArray("risk_flags")
        val collected = (0 until flags.length()).map { flags.getString(it) }.toSet()
        assertTrue(collected.contains("unclear_amount"))
        assertTrue(collected.contains("missing_asset"))
    }
}
