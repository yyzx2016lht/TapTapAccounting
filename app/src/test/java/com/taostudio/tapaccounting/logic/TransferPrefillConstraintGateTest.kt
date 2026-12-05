package com.taostudio.tapaccounting.logic

import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 表单预填转账资产降级门控单测（纯函数）。
 * 只有非待记（captureId == null）的自然语言 AI 预填（带 original_text_from_user）才允许
 * 在缺少转入资产时自动降级为支出；待记与显式/编辑预填应保留转账形态。
 */
class TransferPrefillConstraintGateTest {

    @Test
    fun aiNaturalLanguageTransferPrefill_allowsAutoDowngrade() {
        val aiJson = JSONObject()
            .put("type", 2)
            .put("asset_name", "微信")
            .put("original_text_from_user", "微信转账100")

        assertTrue(shouldAutoDowngradeTransferPrefill(captureId = null, json = aiJson))
    }

    @Test
    fun pendingCaptureTransferPrefill_skipsAutoDowngrade() {
        val pendingJson = JSONObject()
            .put("type", 2)
            .put("asset_name", "微信")
            .put("original_text_from_user", "即使带了文本也不降级待记")

        assertFalse(shouldAutoDowngradeTransferPrefill(captureId = "cap-1", json = pendingJson))
    }

    @Test
    fun explicitOrEditTransferPrefill_skipsAutoDowngrade() {
        val explicitJson = JSONObject()
            .put("type", 2)
            .put("asset_name", "招商银行")

        assertFalse(shouldAutoDowngradeTransferPrefill(captureId = null, json = explicitJson))
    }
}
