package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 切片 2：退款链判定（已链 / 未链 / 普通收入三态）。
 *
 * 口径与 `PendingListActivity` 原实现、`directImport` L4368 守卫、
 * `BubbleRecordPolicy` 未链退款拦截语义一字对齐。手写假数据，不包含真实账单。
 */
class RefundLinkControllerTest {

    private fun capture(
        billType: Int? = LocalBillType.TYPE_INCOME,
        subType: Int? = LocalBillType.SUBTYPE_NORMAL,
        needsRefundLink: Boolean = false,
        refundSourceBillId: Long? = null,
        toAssetName: String? = null,
    ): PaymentCapture = PaymentCapture(
        id = "capture-1",
        source = "WECHAT",
        sourceTxnId = null,
        amountCents = 1000L,
        currency = "CNY",
        merchant = "退款商户",
        categoryName = null,
        paymentMethodRaw = null,
        assetName = "微信零钱",
        toAssetName = toAssetName,
        billType = billType,
        subType = subType,
        needsRefundLink = needsRefundLink,
        refundSourceBillId = refundSourceBillId,
        paidAt = 100000L,
        capturedAt = 100000L,
        bookName = "日常账本",
        note = null,
        status = CaptureStatus.PENDING,
        needsAmount = false,
        rawJson = null,
        ruleVersion = null,
        sourceAppVersion = null,
        excludeFromStats = false,
        groupId = null,
        channel = "微信支付",
        createdAt = 100000L,
        updatedAt = 100000L,
    )

    @Test
    fun `normal income is not a refund capture`() {
        val item = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_NORMAL,
        )
        assertFalse(RefundLinkController.isRefundCapture(item))
        assertFalse(RefundLinkController.isLinkedRefund(item))
        assertFalse(RefundLinkController.requiresRefundSource(item))
        assertFalse(RefundLinkController.shouldBlockUnlinkedRefundImport(item, asNormalIncome = false))
        assertFalse(RefundLinkController.canConvertToNormalIncome(item))
    }

    @Test
    fun `normal expense is not a refund capture`() {
        val item = capture(
            billType = LocalBillType.TYPE_EXPENSE,
            subType = LocalBillType.SUBTYPE_NORMAL,
        )
        assertFalse(RefundLinkController.isRefundCapture(item))
        assertFalse(RefundLinkController.isLinkedRefund(item))
        assertFalse(RefundLinkController.requiresRefundSource(item))
    }

    @Test
    fun `unlinked refund requires source and blocks import`() {
        val item = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true,
            refundSourceBillId = null,
        )
        assertTrue(RefundLinkController.isRefundCapture(item))
        assertFalse(RefundLinkController.isLinkedRefund(item))
        assertTrue(RefundLinkController.requiresRefundSource(item))
        // P0-4：未链退款禁止按普通收入落账。
        assertTrue(RefundLinkController.shouldBlockUnlinkedRefundImport(item, asNormalIncome = false))
        // 显式转普通收入后不再按退款拦截（后续仍走普通收入分类校验）。
        assertFalse(RefundLinkController.shouldBlockUnlinkedRefundImport(item, asNormalIncome = true))
        assertTrue(RefundLinkController.canConvertToNormalIncome(item))
    }

    @Test
    fun `needsRefundLink alone counts as refund capture`() {
        val item = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_NORMAL,
            needsRefundLink = true,
            refundSourceBillId = null,
        )
        assertTrue(RefundLinkController.isRefundCapture(item))
        assertFalse(RefundLinkController.isLinkedRefund(item))
        assertTrue(RefundLinkController.requiresRefundSource(item))
        assertTrue(RefundLinkController.shouldBlockUnlinkedRefundImport(item, asNormalIncome = false))
    }

    @Test
    fun `linked refund is ready and never blocked`() {
        val item = capture(
            billType = LocalBillType.TYPE_INCOME,
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true,
            refundSourceBillId = 99L,
        )
        assertTrue(RefundLinkController.isRefundCapture(item))
        assertTrue(RefundLinkController.isLinkedRefund(item))
        assertFalse(RefundLinkController.requiresRefundSource(item))
        assertFalse(RefundLinkController.shouldBlockUnlinkedRefundImport(item, asNormalIncome = false))
        assertFalse(RefundLinkController.shouldBlockUnlinkedRefundImport(item, asNormalIncome = true))
    }

    @Test
    fun `zero or negative source id counts as unlinked`() {
        val zero = capture(
            subType = LocalBillType.SUBTYPE_REFUND,
            needsRefundLink = true,
            refundSourceBillId = 0L,
        )
        assertFalse(RefundLinkController.isLinkedRefund(zero))
        assertTrue(RefundLinkController.requiresRefundSource(zero))
        assertTrue(RefundLinkController.shouldBlockUnlinkedRefundImport(zero, asNormalIncome = false))
    }

    @Test
    fun `transfer is never a refund and never blocked`() {
        val item = capture(
            billType = LocalBillType.TYPE_TRANSFER,
            subType = LocalBillType.SUBTYPE_NORMAL,
            toAssetName = "招商银行",
        )
        assertFalse(RefundLinkController.isRefundCapture(item))
        assertFalse(RefundLinkController.isLinkedRefund(item))
        assertFalse(RefundLinkController.requiresRefundSource(item))
        assertFalse(RefundLinkController.shouldBlockUnlinkedRefundImport(item, asNormalIncome = false))
        assertFalse(RefundLinkController.canConvertToNormalIncome(item))
    }
}
