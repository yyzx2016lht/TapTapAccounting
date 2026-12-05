package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.CategorySource
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingCardDraftResolveTest {

    private fun baseCapture(
        categoryName: String? = null,
        categorySource: String? = null,
        assetName: String? = null,
        bookName: String? = null,
        excludeFromStats: Boolean = false,
        note: String? = null,
    ): PaymentCapture = PaymentCapture(
        id = "cap-1",
        source = "WECHAT",
        amountCents = 2_500L,
        currency = "CNY",
        categoryName = categoryName,
        categorySource = categorySource,
        paymentMethodRaw = "零钱",
        assetName = assetName,
        bookName = bookName,
        excludeFromStats = excludeFromStats,
        note = note,
        paidAt = 1_700_000_000_000L,
        capturedAt = 1_700_000_000_000L,
        billType = LocalBillType.TYPE_EXPENSE,
        subType = LocalBillType.SUBTYPE_NORMAL,
        status = CaptureStatus.PENDING,
        createdAt = 1_700_000_000_000L,
        updatedAt = 1_700_000_000_000L,
    )

    @Test
    fun `prefers latest snapshot category asset book and excludeFromStats over stale card render`() {
        val renderedItem = baseCapture(
            categoryName = null,
            assetName = null,
            bookName = null,
            excludeFromStats = false,
            note = "午饭",
        )
        val latestFromSnapshot = renderedItem.copy(
            categoryName = "餐饮",
            categorySource = CategorySource.MANUAL,
            assetName = "招商银行",
            bookName = "家庭账本",
            excludeFromStats = true,
        )

        val draft = resolveLatestPendingDraft(
            item = renderedItem,
            draftNote = "  工作餐  ",
            fallbackAsset = null,
            fallbackBook = "日常账本",
            fallbackCategory = null,
            fallbackExcludeStats = false,
            splitRequested = false,
            latestItem = latestFromSnapshot,
        )

        assertEquals("餐饮", draft.categoryName)
        assertEquals(CategorySource.MANUAL, draft.categorySource)
        assertEquals("招商银行", draft.assetName)
        assertEquals("家庭账本", draft.bookName)
        assertTrue(draft.excludeFromStats)
        assertEquals("工作餐", draft.note)
    }

    @Test
    fun `clearing category in latest snapshot does not resurrect stale fallbackCategory`() {
        val renderedItem = baseCapture(categoryName = "餐饮", categorySource = CategorySource.RULE)
        val clearedInSnapshot = renderedItem.copy(categoryName = null, categorySource = null)

        val draft = resolveLatestPendingDraft(
            item = renderedItem,
            draftNote = "",
            fallbackAsset = "微信零钱",
            fallbackBook = "日常账本",
            fallbackCategory = "餐饮",
            fallbackExcludeStats = false,
            splitRequested = false,
            latestItem = clearedInSnapshot,
        )

        assertNull(draft.categoryName)
        assertNull(draft.categorySource)
        assertEquals("日常账本", draft.bookName)
    }

    @Test
    fun `falls back to local selections when snapshot item is absent`() {
        val renderedItem = baseCapture(note = "原备注")

        val draft = resolveLatestPendingDraft(
            item = renderedItem,
            draftNote = "",
            fallbackAsset = "支付宝余额",
            fallbackBook = "日常账本",
            fallbackCategory = "交通",
            fallbackExcludeStats = true,
            splitRequested = true,
            latestItem = null,
        )

        assertEquals("交通", draft.categoryName)
        assertEquals("支付宝余额", draft.assetName)
        assertEquals("日常账本", draft.bookName)
        assertTrue(draft.excludeFromStats)
        assertTrue(draft.splitRequested)
        assertEquals("原备注", draft.note)
    }
}
