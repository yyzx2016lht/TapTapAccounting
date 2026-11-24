package com.taostudio.tapaccounting.logic

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar

/**
 * Slice 1：转账约束守卫与表单纯决策单测。
 * 被测对象全部为纯函数；[AccountingFormController] 侧仅做委托，
 * 既有 `AccountingFormKeypadActionTest` / `RefundSaveInterceptTest` /
 * `DirectResultBarPolicyTest` 保持原样全绿。
 */
class TransferConstraintGuardTest {

    // ---- 币种换算 ----

    @Test
    fun convert_sameCurrencyReturnsAmountIgnoringCase() {
        val rates = mapOf("CNY" to 7.2, "USD" to 1.0)
        assertEquals(
            100.0,
            TransferConstraintGuard.convertAmountBetweenCurrencies(100.0, "USD", "usd", rates::get),
            0.0
        )
    }

    @Test
    fun convert_usesRateRatio() {
        val rates = mapOf("USD" to 1.0, "CNY" to 7.2)
        // (100 / 1.0) * 7.2
        assertEquals(
            720.0,
            TransferConstraintGuard.convertAmountBetweenCurrencies(100.0, "USD", "CNY", rates::get),
            1e-9
        )
    }

    @Test
    fun convert_missingRatesFallBackToOne() {
        assertEquals(
            50.0,
            TransferConstraintGuard.convertAmountBetweenCurrencies(50.0, "XXX", "YYY") { null },
            0.0
        )
    }

    @Test
    fun convert_zeroFromRateReturnsAmount() {
        assertEquals(
            50.0,
            TransferConstraintGuard.convertAmount(50.0, 0.0, 7.2),
            0.0
        )
    }

    // ---- 转账约束门控 ----

    @Test
    fun gate_featureDisabled_skips() {
        assertFalse(
            TransferConstraintGuard.shouldEnforceTransferConstraint(
                isAssetFeatureEnabled = false,
                type = Bill.TYPE_TRANSFER,
                subType = Bill.SUBTYPE_NORMAL
            )
        )
    }

    @Test
    fun gate_nonTransferOrRepayment_skips() {
        assertFalse(
            TransferConstraintGuard.shouldEnforceTransferConstraint(true, Bill.TYPE_EXPENSE, Bill.SUBTYPE_NORMAL)
        )
        assertFalse(
            TransferConstraintGuard.shouldEnforceTransferConstraint(true, Bill.TYPE_TRANSFER, Bill.SUBTYPE_REPAYMENT)
        )
    }

    @Test
    fun gate_plainTransfer_enforces() {
        assertTrue(
            TransferConstraintGuard.shouldEnforceTransferConstraint(true, Bill.TYPE_TRANSFER, Bill.SUBTYPE_NORMAL)
        )
    }

    @Test
    fun names_assetNameWinsOverAccountWithTrim() {
        val json = JSONObject()
            .put("asset_name", "  招商银行  ")
            .put("account", "微信")
            .put("to_asset_name", "支付宝")
            .put("to_account", "现金")
        assertEquals(
            "招商银行" to "支付宝",
            TransferConstraintGuard.transferAssetNames(json)
        )
    }

    @Test
    fun names_fallsBackToAccount() {
        val json = JSONObject().put("account", "微信").put("to_account", "现金")
        assertEquals("微信" to "现金", TransferConstraintGuard.transferAssetNames(json))
    }

    @Test
    fun pair_onlyKnownBothSidesIsValid() {
        assertTrue(TransferConstraintGuard.isKnownTransferPair("微信", "支付宝", true, true))
        assertFalse(TransferConstraintGuard.isKnownTransferPair("", "支付宝", false, true))
        assertFalse(TransferConstraintGuard.isKnownTransferPair("微信", "", true, false))
        assertFalse(TransferConstraintGuard.isKnownTransferPair("微信", "支付宝", true, false))
        assertFalse(TransferConstraintGuard.isKnownTransferPair("微信", "支付宝", false, true))
    }

    // ---- 搬迁的 companion 纯决策（与 AFC 委托前行为一致） ----

    @Test
    fun keypad_delegatedLogic() {
        assertTrue(TransferConstraintGuard.isKeypadEqualsAction("12+8"))
        assertFalse(TransferConstraintGuard.isKeypadEqualsAction("28.50"))
        assertFalse(TransferConstraintGuard.isKeypadEqualsAction(""))
        // 经由 AFC 的映射与旧行为一致。
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.EQUALS,
            AccountingFormController.resolveKeypadConfirmAction("12+8")
        )
        assertEquals(
            AccountingFormController.Companion.KeypadConfirmAction.CONFIRM,
            AccountingFormController.resolveKeypadConfirmAction("28.50")
        )
    }

    @Test
    fun quickDate_delegatedLogic() {
        val nowCal = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 23, 14, 30, 0) }
        val today = Calendar.getInstance().apply { set(2026, Calendar.NOVEMBER, 23, 8, 0, 0) }
        assertEquals(
            TransferConstraintGuard.QuickDateChip.TODAY,
            TransferConstraintGuard.resolveQuickDateChip(today.timeInMillis, nowCal.timeInMillis)
        )
        assertEquals(
            TransferConstraintGuard.QuickDateChip.NONE,
            TransferConstraintGuard.resolveQuickDateChip(0L, nowCal.timeInMillis)
        )
        // 经由 AFC 的映射与旧行为一致。
        assertEquals(
            AccountingFormController.Companion.QuickDateChip.TODAY,
            AccountingFormController.resolveQuickDateChip(today.timeInMillis, nowCal.timeInMillis)
        )
    }

    @Test
    fun intercept_unlinkedRefund() {
        assertTrue(TransferConstraintGuard.shouldInterceptUnlinkedRefund(true, false))
        assertFalse(TransferConstraintGuard.shouldInterceptUnlinkedRefund(true, true))
        assertFalse(TransferConstraintGuard.shouldInterceptUnlinkedRefund(false, false))
    }

    @Test
    fun intercept_missingCategory() {
        assertTrue(
            TransferConstraintGuard.isPendingSaveBlockedByCategory("cap-1", 0, false, false, "")
        )
        assertFalse(
            TransferConstraintGuard.isPendingSaveBlockedByCategory("cap-1", 0, false, true, "")
        )
        assertFalse(
            TransferConstraintGuard.isPendingSaveBlockedByCategory("cap-1", 2, false, false, "")
        )
        assertFalse(
            TransferConstraintGuard.isPendingSaveBlockedByCategory(null, 0, false, false, "")
        )
    }

    @Test
    fun directBar_andText() {
        assertTrue(
            TransferConstraintGuard.shouldShowDirectResultBar(
                pendingCaptureId = "cap-1",
                finalCategory = "餐饮",
                source = "AI",
                type = 0,
                aiMode = "DIRECT",
                hasPendingQueue = false
            )
        )
        assertFalse(
            TransferConstraintGuard.shouldShowDirectResultBar(
                pendingCaptureId = null,
                finalCategory = "餐饮",
                source = "AI",
                type = 0,
                aiMode = "DIRECT",
                hasPendingQueue = false
            )
        )
        assertEquals(
            "已记入 餐饮 ￥12.50",
            TransferConstraintGuard.directResultText("餐饮", 12.5, "￥")
        )
    }
}
