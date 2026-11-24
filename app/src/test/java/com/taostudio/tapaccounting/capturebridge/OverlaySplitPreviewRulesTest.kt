package com.taostudio.tapaccounting.capturebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 拆分预览纯规则：降级、配平与确认前校验文案。 */
class OverlaySplitPreviewRulesTest {

    private fun splitItem(
        name: String,
        amountCents: Long,
        categoryName: String? = "三餐",
    ) = OverlayPendingCaptureController.ParsedSplitItem(
        name = name,
        amountCents = amountCents,
        categoryName = categoryName,
    )

    @Test
    fun singleItemWithExactTotal_degradesToNormalBill() {
        assertTrue(OverlaySplitPreviewRules.isSingleItemDegrade(1, 4000L, 4000L))
        assertFalse(OverlaySplitPreviewRules.isSingleItemDegrade(1, 3900L, 4000L))
        assertFalse(OverlaySplitPreviewRules.isSingleItemDegrade(2, 4000L, 4000L))
    }

    @Test
    fun balanceClassifiesSumAgainstTotal() {
        assertEquals(OverlaySplitBalance.BALANCED, OverlaySplitPreviewRules.balance(4000L, 4000L))
        assertEquals(OverlaySplitBalance.SHORT, OverlaySplitPreviewRules.balance(3000L, 4000L))
        assertEquals(OverlaySplitBalance.OVER, OverlaySplitPreviewRules.balance(4500L, 4000L))
    }

    @Test
    fun validateForCommit_balancedItemsPass() {
        val items = listOf(
            splitItem("可乐", 300L),
            splitItem("西瓜", 1500L),
            splitItem("拉面", 2200L),
        )
        assertNull(OverlaySplitPreviewRules.validateForCommit(items, 4000L))
    }

    @Test
    fun validateForCommit_reportsSameMessagesAsBefore() {
        val short = listOf(splitItem("可乐", 300L))
        assertEquals(
            "金额未配平，还差 ¥37.00，可点击「补差额调整项」",
            OverlaySplitPreviewRules.validateForCommit(short, 4000L),
        )

        val over = listOf(splitItem("可乐", 5000L))
        assertEquals(
            "金额超出付款 ¥10.00，禁止保存",
            OverlaySplitPreviewRules.validateForCommit(over, 4000L),
        )

        val zeroAmount = listOf(splitItem("可乐", 0L))
        assertEquals(
            "所有明细金额必须大于 0",
            OverlaySplitPreviewRules.validateForCommit(zeroAmount, 0L),
        )

        val blankName = listOf(splitItem("", 4000L))
        assertEquals(
            "请补齐所有明细的名称",
            OverlaySplitPreviewRules.validateForCommit(blankName, 4000L),
        )

        val missingCategory = listOf(splitItem("可乐", 4000L, categoryName = " "))
        assertEquals(
            "有条目缺少分类，请先选择分类",
            OverlaySplitPreviewRules.validateForCommit(missingCategory, 4000L),
        )
    }

    @Test
    fun humanizeError_keepsOverlaySpecificWording() {
        assertEquals(
            "没从备注里拆出条目，请补充明细和金额",
            OverlaySplitPreviewRules.humanizeError("split_empty", null),
        )
        assertEquals(
            "转账/还款/退款不支持文字拆分",
            OverlaySplitPreviewRules.humanizeError("split_unsupported_type", ""),
        )
        assertEquals(
            "分类在敲敲记账中不存在",
            OverlaySplitPreviewRules.humanizeError("category_not_found", null),
        )
        assertEquals(
            "自定义错误",
            OverlaySplitPreviewRules.humanizeError("unknown", "自定义错误"),
        )
        assertEquals(
            "raw-code",
            OverlaySplitPreviewRules.humanizeError("raw-code", null),
        )
    }
}
