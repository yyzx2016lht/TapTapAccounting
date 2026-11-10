package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.capture.data.CapturePrefs
import com.taostudio.tapaccounting.data.local.entity.BillRuleProvenance
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * R08：DIRECT 结果条出现条件与文案（纯函数）。
 */
class DirectResultBarPolicyTest {

    @Test
    fun shouldShow_whenAiDirectPending() {
        assertTrue(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "餐饮 - 午餐",
                source = BillRuleProvenance.Source.AI,
                type = 0,
                aiMode = CapturePrefs.AI_CATEGORY_DIRECT,
                hasPendingQueue = false,
            )
        )
        assertTrue(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "工资",
                source = BillRuleProvenance.Source.AI,
                type = 1,
                aiMode = CapturePrefs.AI_CATEGORY_DIRECT,
                hasPendingQueue = false,
            )
        )
    }

    @Test
    fun shouldNotShow_whenConfirmMode() {
        assertFalse(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "餐饮",
                source = BillRuleProvenance.Source.AI,
                type = 0,
                aiMode = CapturePrefs.AI_CATEGORY_CONFIRM,
                hasPendingQueue = false,
            )
        )
    }

    @Test
    fun shouldNotShow_whenNotAiOrNotPending() {
        assertFalse(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = null,
                finalCategory = "餐饮",
                source = BillRuleProvenance.Source.AI,
                type = 0,
                aiMode = CapturePrefs.AI_CATEGORY_DIRECT,
                hasPendingQueue = false,
            )
        )
        assertFalse(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "餐饮",
                source = BillRuleProvenance.Source.MANUAL,
                type = 0,
                aiMode = CapturePrefs.AI_CATEGORY_DIRECT,
                hasPendingQueue = false,
            )
        )
        assertFalse(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "餐饮",
                source = BillRuleProvenance.Source.RULE,
                type = 0,
                aiMode = CapturePrefs.AI_CATEGORY_DIRECT,
                hasPendingQueue = false,
            )
        )
    }

    @Test
    fun shouldNotShow_whenTransferOrQueueOrBlank() {
        assertFalse(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "转账",
                source = BillRuleProvenance.Source.AI,
                type = 2,
                aiMode = CapturePrefs.AI_CATEGORY_DIRECT,
                hasPendingQueue = false,
            )
        )
        assertFalse(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "餐饮",
                source = BillRuleProvenance.Source.AI,
                type = 0,
                aiMode = CapturePrefs.AI_CATEGORY_DIRECT,
                hasPendingQueue = true,
            )
        )
        assertFalse(
            AccountingFormController.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "   ",
                source = BillRuleProvenance.Source.AI,
                type = 0,
                aiMode = CapturePrefs.AI_CATEGORY_DIRECT,
                hasPendingQueue = false,
            )
        )
    }

    @Test
    fun directResultText_containsCategoryAndAmount() {
        val info = AccountingFormController.DirectResultInfo(
            billId = 7L,
            captureId = "cap-1",
            categoryName = "餐饮 - 午餐",
            amount = 25.5,
            currency = "CNY",
            type = 0,
            note = "黄焖鸡饭",
            ruleId = null,
            keyword = null,
            source = BillRuleProvenance.Source.AI,
        )
        val text = AccountingFormController.directResultTextFor(info)
        assertTrue(text.contains("餐饮 - 午餐"))
        assertTrue(text.contains("25.50"))
        assertEquals(0, text.indexOf("已记入"))
    }

    @Test
    fun directResultText_updatesAfterRecategorize() {
        val before = AccountingFormController.DirectResultInfo(
            billId = 7L,
            captureId = "cap-1",
            categoryName = "餐饮 - 午餐",
            amount = 10.0,
            currency = "CNY",
            type = 0,
            note = "咖啡",
            ruleId = null,
            keyword = null,
            source = BillRuleProvenance.Source.AI,
        )
        val after = before.copy(categoryName = "饮料 - 咖啡")
        val beforeText = AccountingFormController.directResultTextFor(before)
        val afterText = AccountingFormController.directResultTextFor(after)
        assertTrue(beforeText != afterText)
        assertTrue(afterText.contains("饮料 - 咖啡"))
    }
}
