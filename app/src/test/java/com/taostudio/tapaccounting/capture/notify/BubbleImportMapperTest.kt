package com.taostudio.tapaccounting.capture.notify

import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Slice 1：气泡落账映射与错误文案单测。
 * 覆盖完整字段映射、`asNormalIncome` 独立分支与全部文案分支。
 */
class BubbleImportMapperTest {

    private fun capture(
        id: String = "cap-1",
        billType: Int? = LocalBillType.TYPE_EXPENSE,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        amountCents: Long? = 12345L,
        currency: String = "CNY",
        assetName: String? = "微信",
        paymentMethodRaw: String? = "微信支付",
        toAssetName: String? = null,
        categoryName: String? = "餐饮",
        note: String? = "午餐",
        bookName: String? = null,
        needsRefundLink: Boolean = false,
        refundSourceBillId: Long? = null,
        excludeFromStats: Boolean = false,
        paidAt: Long = 1_764_000_000_000L,
    ) = PaymentCapture(
        id = id,
        source = "test",
        amountCents = amountCents,
        currency = currency,
        categoryName = categoryName,
        paymentMethodRaw = paymentMethodRaw,
        assetName = assetName,
        toAssetName = toAssetName,
        paidAt = paidAt,
        capturedAt = paidAt,
        bookName = bookName,
        note = note,
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        refundSourceBillId = refundSourceBillId,
        excludeFromStats = excludeFromStats,
        createdAt = paidAt,
        updatedAt = paidAt,
    )

    // ---- buildPrefill ----

    @Test
    fun prefill_fullMapping() {
        val json = BubbleImportMapper.buildPrefill(capture(), defaultBookForRepayment = null, feeCents = 0L)
        assertEquals(0, json.getInt("type"))
        assertEquals(0, json.getInt("subType"))
        assertEquals(123.45, json.getDouble("amount"), 0.0)
        assertEquals("CNY", json.getString("currency"))
        assertEquals("微信", json.getString("asset_name"))
        assertEquals("餐饮", json.getString("category_name"))
        assertEquals("午餐", json.getString("remarks"))
        assertEquals(false, json.getBoolean("exclude_from_stats"))
        assertTrue(json.getString("time").isNotBlank())
        assertFalse(json.has("book_name"))
        assertFalse(json.has("fee"))
        assertFalse(json.has("refund_mode"))
    }

    @Test
    fun prefill_defaultsAndFallbacks() {
        val json = BubbleImportMapper.buildPrefill(
            capture(
                billType = null,
                subType = null,
                amountCents = null,
                assetName = null,
                paymentMethodRaw = null,
                categoryName = null,
                note = "   "
            ),
            defaultBookForRepayment = null,
            feeCents = 0L
        )
        assertEquals(LocalBillType.TYPE_EXPENSE, json.getInt("type"))
        assertEquals(LocalBillType.SUBTYPE_NORMAL, json.getInt("subType"))
        assertEquals(0.0, json.getDouble("amount"), 0.0)
        assertEquals("", json.getString("remarks"))
        assertFalse(json.has("asset_name"))
        assertFalse(json.has("category_name"))
    }

    @Test
    fun prefill_repaymentBookFallbackOnlyWhenProvided() {
        val repayment = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_REPAYMENT,
            bookName = null
        )
        assertEquals(
            "默认账本",
            BubbleImportMapper.buildPrefill(repayment, defaultBookForRepayment = "默认账本", feeCents = 0L)
                .getString("book_name")
        )
        // 未提供回退账本时不写 book_name（调用方仅还款分支才解析传入）。
        assertFalse(
            BubbleImportMapper.buildPrefill(repayment, defaultBookForRepayment = null, feeCents = 0L)
                .has("book_name")
        )
        // 自带账本优先。
        assertEquals(
            "旅行",
            BubbleImportMapper
                .buildPrefill(capture(bookName = "旅行"), defaultBookForRepayment = "默认账本", feeCents = 0L)
                .getString("book_name")
        )
    }

    @Test
    fun prefill_feeAndRefundMarkers() {
        val json = BubbleImportMapper.buildPrefill(
            capture(needsRefundLink = true, refundSourceBillId = 42L),
            defaultBookForRepayment = null,
            feeCents = 150L
        )
        assertEquals(1.5, json.getDouble("fee"), 0.0)
        assertTrue(json.getBoolean("refund_mode"))
        assertEquals(42L, json.getLong("refund_source_bill_id"))
        assertEquals(42L, json.getLong("relatedBillId"))
    }

    @Test
    fun prefill_refundSubTypeSetsRefundMode() {
        val json = BubbleImportMapper.buildPrefill(
            capture(subType = LocalBillType.SUBTYPE_REFUND),
            defaultBookForRepayment = null,
            feeCents = 0L
        )
        assertTrue(json.getBoolean("refund_mode"))
    }

    // ---- toImportBill ----

    @Test
    fun importBill_fullMapping() {
        val bill = BubbleImportMapper.toImportBill(capture(), feeCents = 150L)
        assertEquals("cap-1", bill.captureId)
        assertEquals(0, bill.type)
        assertEquals(0, bill.subType)
        assertEquals(false, bill.needsRefundLink)
        assertEquals(12345L, bill.amountCents)
        assertEquals(150L, bill.feeCents)
        assertEquals("CNY", bill.currency)
        assertEquals("微信", bill.assetName)
        assertEquals("餐饮", bill.categoryName)
        assertEquals("午餐", bill.remarks)
        assertEquals("午餐", bill.note)
        assertEquals(null, bill.relatedBillId)
        assertEquals(false, bill.asNormalIncome)
        assertEquals(false, bill.excludeFromStats)
    }

    @Test
    fun importBill_assetFallsBackToPaymentMethodRaw() {
        val bill = BubbleImportMapper.toImportBill(
            capture(assetName = null, paymentMethodRaw = "招商银行"),
            feeCents = 0L
        )
        assertEquals("招商银行", bill.assetName)
    }

    @Test
    fun importBill_asNormalIncomeBranchIsIndependent() {
        val base = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true,
            refundSourceBillId = 7L
        )
        val normal = BubbleImportMapper.toImportBill(base, feeCents = 0L, asNormalIncome = true)
        assertTrue(normal.asNormalIncome)
        // 除标记位外，其余字段与默认分支一字不差。
        val plain = BubbleImportMapper.toImportBill(base, feeCents = 0L)
        assertFalse(plain.asNormalIncome)
        assertEquals(plain.copy(asNormalIncome = true), normal)
        // 调用方 `importAsNormalIncome` 的归一化 + copy 语义同样成立。
        val normalized = base.copy(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_NORMAL,
            needsRefundLink = false,
            refundSourceBillId = null
        )
        val viaCopy = BubbleImportMapper.toImportBill(normalized, feeCents = 0L).copy(asNormalIncome = true)
        assertTrue(viaCopy.asNormalIncome)
        assertEquals(LocalBillType.TYPE_INCOME, viaCopy.type)
        assertEquals(LocalBillType.SUBTYPE_NORMAL, viaCopy.subType)
    }

    // ---- toImportBill relatedBillId（SL-05：统一 `> 0L` 口径） ----

    @Test
    fun importBill_relatedBillIdOnlyWhenPositive() {
        assertEquals(null, BubbleImportMapper.toImportBill(capture(refundSourceBillId = null), feeCents = 0L).relatedBillId)
        assertEquals(null, BubbleImportMapper.toImportBill(capture(refundSourceBillId = 0L), feeCents = 0L).relatedBillId)
        assertEquals(105L, BubbleImportMapper.toImportBill(capture(refundSourceBillId = 105L), feeCents = 0L).relatedBillId)
    }

    // ---- humanizeSplitError ----

    @Test
    fun splitError_allBranches() {
        assertEquals("没从备注里拆出条目，请补充明细和金额", BubbleImportMapper.humanizeSplitError("split_empty", null))
        assertEquals("自定义", BubbleImportMapper.humanizeSplitError("split_empty", "自定义"))
        assertEquals("明细合计超过付款，请改备注", BubbleImportMapper.humanizeSplitError("split_total_exceeds", ""))
        assertEquals("有多项缺金额，请补金额或改备注", BubbleImportMapper.humanizeSplitError("split_amount_missing", null))
        assertEquals("有条目金额无效，请改备注", BubbleImportMapper.humanizeSplitError("split_amount_invalid", null))
        assertEquals("拆分合计与付款不一致，请重新确认", BubbleImportMapper.humanizeSplitError("split_total_mismatch", null))
        assertEquals("转账/还款/退款不支持文字拆分", BubbleImportMapper.humanizeSplitError("split_unsupported_type", null))
        assertEquals("请先在敲敲记账中配置 AI API Key", BubbleImportMapper.humanizeSplitError("ai_not_configured", null))
        assertEquals("AI 拆分超时，请重试或改备注", BubbleImportMapper.humanizeSplitError("ai_timeout", null))
        assertEquals("AI 拆分失败，请检查 AI 设置或改备注", BubbleImportMapper.humanizeSplitError("split_ai_failed", null))
        assertEquals("暂时无法写入账单，已保留在待记", BubbleImportMapper.humanizeSplitError("bridge_unavailable", "ignored"))
        assertEquals("有条目缺少分类，请改备注或配置 AI/规则", BubbleImportMapper.humanizeSplitError("missing_category", null))
        assertEquals(
            "敲敲记账中不存在分类「餐饮」，请改备注或先建分类",
            BubbleImportMapper.humanizeSplitError("category_not_found:餐饮", null)
        )
        assertEquals(
            "敲敲记账中没有对应分类，请改备注或先建分类",
            BubbleImportMapper.humanizeSplitError("category_not_found", "")
        )
        assertEquals(
            "敲敲记账中没有对应分类，请改备注或先建分类",
            BubbleImportMapper.humanizeSplitError("category_not_found", "透传文案")
        )
        assertEquals(
            "敲敲记账中不存在分类「零食」，请改备注或先建分类",
            BubbleImportMapper.humanizeSplitError("category_not_found", "category_not_found:零食")
        )
        assertEquals(
            "敲敲记账中不存在账户「微信」，请先绑定资产",
            BubbleImportMapper.humanizeSplitError("asset_not_found:微信", null)
        )
        assertEquals(
            "敲敲记账中没有对应账户，请先绑定资产",
            BubbleImportMapper.humanizeSplitError("asset_not_found", "")
        )
        assertEquals(
            "敲敲记账中没有对应账户，请先绑定资产",
            BubbleImportMapper.humanizeSplitError("asset_not_found", "透传文案")
        )
        assertEquals(
            "敲敲记账中不存在账户「招行」，请先绑定资产",
            BubbleImportMapper.humanizeSplitError("asset_not_found", "asset_not_found:招行")
        )
        assertEquals("缺少账户，请先绑定资产", BubbleImportMapper.humanizeSplitError("missing_asset", null))
        assertEquals("透传文案", BubbleImportMapper.humanizeSplitError("unknown_code", "透传文案"))
        assertEquals("raw-code", BubbleImportMapper.humanizeSplitError("raw-code", null))
        assertEquals("请检查分类、账户与备注", BubbleImportMapper.humanizeSplitError(null, null))
    }

    // ---- humanizeImportError ----

    @Test
    fun importError_allBranches() {
        assertEquals("请先选择分类", BubbleImportMapper.humanizeImportError("missing_category"))
        assertEquals(
            "敲敲记账中不存在分类「餐饮」，请点「改」重选",
            BubbleImportMapper.humanizeImportError("category_not_found:餐饮")
        )
        assertEquals(
            "敲敲记账中不存在账户「微信」，请点「改」绑定资产",
            BubbleImportMapper.humanizeImportError("asset_not_found:微信")
        )
        assertEquals("退款账单需在悬浮窗关联原消费账单", BubbleImportMapper.humanizeImportError("needs_refund_link"))
        assertEquals("缺少账户，请在悬浮窗选择", BubbleImportMapper.humanizeImportError("missing_asset"))
        assertEquals("缺少转入账户，请在悬浮窗选择", BubbleImportMapper.humanizeImportError("missing_to_asset"))
        assertEquals("转出与转入账户不能相同", BubbleImportMapper.humanizeImportError("same_asset"))
        assertEquals("敲敲记账未开启资产功能", BubbleImportMapper.humanizeImportError("asset_feature_disabled"))
        assertEquals("raw", BubbleImportMapper.humanizeImportError("raw"))
        assertEquals("请检查分类与账户映射", BubbleImportMapper.humanizeImportError(null))
    }
}
