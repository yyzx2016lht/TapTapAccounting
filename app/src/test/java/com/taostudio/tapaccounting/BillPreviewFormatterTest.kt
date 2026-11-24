package com.taostudio.tapaccounting

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Slice 1：悬浮账单预览文案单测。
 * 覆盖整数/小数/负数/空币种、差额三分支与摘要构建器。
 */
class BillPreviewFormatterTest {

    private fun bill(
        remark: String = "午餐",
        category: String = "餐饮",
        amount: Double? = 25.5,
        currency: String = "CNY",
        asset: String = "",
        toAsset: String = ""
    ): JSONObject = JSONObject()
        .put("remarks", remark)
        .put("category_name", category)
        .put("currency", currency)
        .put("asset_name", asset)
        .put("to_asset_name", toAsset)
        .apply { if (amount != null) put("amount", amount) else remove("amount") }

    // ---- formatMoneyWithSymbol（SL-02 已修复：epsilon 判整） ----

    @Test
    fun money_epsilonBoundary() {
        assertEquals("￥50", BillPreviewFormatter.formatMoneyWithSymbol(50.0000000001, "CNY"))
        assertEquals("￥50", BillPreviewFormatter.formatMoneyWithSymbol(50.0, "CNY"))
        assertEquals("￥50.50", BillPreviewFormatter.formatMoneyWithSymbol(50.5, "CNY"))
        assertEquals("￥-12.34", BillPreviewFormatter.formatMoneyWithSymbol(-12.34, "CNY"))
        assertEquals("￥0", BillPreviewFormatter.formatMoneyWithSymbol(0.0, "CNY"))
        assertEquals("￥0", BillPreviewFormatter.formatMoneyWithSymbol(-0.0, "CNY"))
    }

    @Test
    fun money_integersDropDecimals() {
        assertEquals("￥100", BillPreviewFormatter.formatMoneyWithSymbol(100.0, "CNY"))
        assertEquals("$100", BillPreviewFormatter.formatMoneyWithSymbol(100.0, "USD"))
        assertEquals("zł100", BillPreviewFormatter.formatMoneyWithSymbol(100.0, "PLN"))
    }

    @Test
    fun money_decimalsKeepTwoDigits() {
        assertEquals("￥99.50", BillPreviewFormatter.formatMoneyWithSymbol(99.5, "CNY"))
        assertEquals("HK$10.10", BillPreviewFormatter.formatMoneyWithSymbol(10.1, "HKD"))
    }

    @Test
    fun money_negatives() {
        assertEquals("￥-5", BillPreviewFormatter.formatMoneyWithSymbol(-5.0, "CNY"))
        assertEquals("￥-5.25", BillPreviewFormatter.formatMoneyWithSymbol(-5.25, "CNY"))
    }

    @Test
    fun money_emptyAndUnknownCurrency() {
        assertEquals("100", BillPreviewFormatter.formatMoneyWithSymbol(100.0, ""))
        assertEquals("XYZ 10.50", BillPreviewFormatter.formatMoneyWithSymbol(10.5, "xyz"))
        assertEquals("￥10.50", BillPreviewFormatter.formatMoneyWithSymbol(10.5, "RMB"))
    }

    // ---- captureTotalDiffCents / captureTotalPreviewLine ----

    private val twoBills = JSONArray().put(bill(amount = 60.0)).put(bill(amount = 40.0))

    @Test
    fun diff_exactMatch() {
        assertEquals("付款 ￥100 · 识别合计 ￥100", BillPreviewFormatter.captureTotalPreviewLine(twoBills, 10000L, "CNY"))
    }

    @Test
    fun diff_shortageFillsOther() {
        assertEquals(
            "付款 ￥120 · 识别合计 ￥100 · 差额 ￥20 将补入「其他」",
            BillPreviewFormatter.captureTotalPreviewLine(twoBills, 12000L, "CNY")
        )
    }

    @Test
    fun diff_exceededRefuses() {
        assertEquals(
            "付款 ￥80 · 识别合计 ￥100 · 已超出，无法入账",
            BillPreviewFormatter.captureTotalPreviewLine(twoBills, 8000L, "CNY")
        )
    }

    @Test
    fun diff_noExpectationReturnsNull() {
        assertNull(BillPreviewFormatter.captureTotalPreviewLine(twoBills, null, "CNY"))
        assertNull(BillPreviewFormatter.captureTotalPreviewLine(twoBills, 0L, "CNY"))
        assertNull(BillPreviewFormatter.captureTotalDiffCents(twoBills, null))
    }

    @Test
    fun diff_ignoresNonPositiveAndMissingAmounts() {
        val bills = JSONArray()
            .put(bill(amount = -5.0))
            .put(JSONObject().put("remarks", "无金额"))
        assertEquals(5000L, BillPreviewFormatter.captureTotalDiffCents(bills, 5000L))
    }

    // ---- formatOverlayFinalBillPreview / Line ----

    @Test
    fun previewLine_blankCategoryFallsBack() {
        assertEquals(
            "午餐  分类识别中  ￥25.50",
            BillPreviewFormatter.formatOverlayBillPreviewLine("午餐", "", 25.5, "CNY", "分类识别中")
        )
        assertEquals(
            "午餐  餐饮",
            BillPreviewFormatter.formatOverlayBillPreviewLine("午餐", "餐饮", null, "CNY", "分类识别中")
        )
    }

    @Test
    fun finalPreview_limitsToEightUnlessExpanded() {
        val many = JSONArray()
        repeat(10) { many.put(bill(remark = "第${it + 1}笔", amount = 10.0)) }
        val collapsed = BillPreviewFormatter.formatOverlayFinalBillPreview(
            many, expanded = false, unnamedBillText = "未命名账单",
            recognizingText = "分类识别中", recognizedCountText = { n -> "共识别到 $n 条账单" }
        )
        val collapsedLines = collapsed.lines()
        assertEquals(9, collapsedLines.size) // 8 行 + 计数行
        assertEquals("共识别到 10 条账单", collapsedLines.last())

        val expanded = BillPreviewFormatter.formatOverlayFinalBillPreview(
            many, expanded = true, unnamedBillText = "未命名账单",
            recognizingText = "分类识别中", recognizedCountText = { n -> "共识别到 $n 条账单" }
        )
        assertEquals(11, expanded.lines().size)
    }

    @Test
    fun finalPreview_blankRemarkUsesUnnamed() {
        val bills = JSONArray().put(JSONObject().put("remarks", "").put("category_name", "").put("amount", 5.0).put("currency", "CNY"))
        val text = BillPreviewFormatter.formatOverlayFinalBillPreview(
            bills, expanded = false, unnamedBillText = "未命名账单",
            recognizingText = "分类识别中", recognizedCountText = { n -> "共识别到 $n 条账单" }
        )
        assertEquals("未命名账单  分类识别中  ￥5\n共识别到 1 条账单", text)
    }

    // ---- buildMultiBillSummary / AssetSummary ----

    @Test
    fun multiBillSummary_firstPlusRemaining() {
        val bills = JSONArray().put(bill()).put(bill()).put(bill())
        assertEquals(
            "首笔：火锅  ¥99.00\n其余 2 笔会在确认后继续处理。",
            BillPreviewFormatter.buildMultiBillSummary(
                bills, 99.0, "火锅",
                firstBillLine = { remark, amountText -> "首笔：$remark  $amountText" },
                remainingHint = { count -> "其余 $count 笔会在确认后继续处理。" }
            )
        )
    }

    @Test
    fun multiBillSummary_singleBillHasNoRemaining() {
        val bills = JSONArray().put(bill())
        assertEquals(
            "首笔：火锅  ¥99.00",
            BillPreviewFormatter.buildMultiBillSummary(
                bills, 99.0, "火锅",
                firstBillLine = { remark, amountText -> "首笔：$remark  $amountText" },
                remainingHint = { count -> "其余 $count 笔" }
            )
        )
    }

    @Test
    fun assetSummary_transferAndSingleAndEmpty() {
        val transfer = JSONArray().put(bill(asset = "微信", toAsset = "支付宝"))
        assertEquals(
            "账户：微信  ->  支付宝",
            BillPreviewFormatter.buildMultiBillAssetSummary(
                transfer,
                transferLabel = { assets, targets -> "账户：$assets  ->  $targets" },
                accountLabel = { assets -> "账户：$assets" },
                emptyText = "确认后将继续逐条处理"
            )
        )
        val single = JSONArray().put(bill(asset = "微信")).put(bill(asset = "微信"))
        assertEquals(
            "账户：微信",
            BillPreviewFormatter.buildMultiBillAssetSummary(
                single,
                transferLabel = { assets, targets -> "账户：$assets  ->  $targets" },
                accountLabel = { assets -> "账户：$assets" },
                emptyText = "确认后将继续逐条处理"
            )
        )
        assertEquals(
            "确认后将继续逐条处理",
            BillPreviewFormatter.buildMultiBillAssetSummary(
                JSONArray().put(bill()),
                transferLabel = { assets, targets -> "账户：$assets  ->  $targets" },
                accountLabel = { assets -> "账户：$assets" },
                emptyText = "确认后将继续逐条处理"
            )
        )
    }
}
