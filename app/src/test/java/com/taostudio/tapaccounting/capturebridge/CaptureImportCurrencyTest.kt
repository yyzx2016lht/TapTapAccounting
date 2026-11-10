package com.taostudio.tapaccounting.capturebridge

import com.taostudio.tapaccounting.data.local.entity.Bill
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureImportCurrencyTest {

    @Test
    fun `validateCurrencyMatch same CNY passes`() {
        assertNull(CaptureImportService.validateCurrencyMatch("CNY", "CNY"))
    }

    @Test
    fun `validateCurrencyMatch same USD passes`() {
        assertNull(CaptureImportService.validateCurrencyMatch("USD", "USD"))
    }

    @Test
    fun `validateCurrencyMatch CNY vs USD fails`() {
        assertEquals(
            "currency_mismatch:CNY:USD",
            CaptureImportService.validateCurrencyMatch("CNY", "USD")
        )
    }

    @Test
    fun `validateCurrencyMatch is case insensitive`() {
        assertNull(CaptureImportService.validateCurrencyMatch("usd", "USD"))
    }

    @Test
    fun `validateCurrencyMatch blank bill currency treated as CNY`() {
        assertNull(CaptureImportService.validateCurrencyMatch("", "CNY"))
    }

    @Test
    fun `validateCurrencyMatch trims surrounding spaces on match`() {
        assertNull(CaptureImportService.validateCurrencyMatch(" USD ", "USD"))
    }

    @Test
    fun `validateCurrencyMatch trims surrounding spaces on mismatch`() {
        assertEquals(
            "currency_mismatch:CNY:USD",
            CaptureImportService.validateCurrencyMatch(" CNY ", "USD")
        )
    }

    @Test
    fun `validateCurrencyMatch transfer all same passes`() {
        assertNull(CaptureImportService.validateCurrencyMatch("CNY", "CNY", "CNY"))
    }

    @Test
    fun `validateCurrencyMatch transfer target mismatch fails`() {
        assertEquals(
            "currency_mismatch:CNY:CNY:USD",
            CaptureImportService.validateCurrencyMatch("CNY", "CNY", "USD")
        )
    }

    @Test
    fun `validateCurrencyMatch transfer source mismatch fails`() {
        assertEquals(
            "currency_mismatch:CNY:USD:CNY",
            CaptureImportService.validateCurrencyMatch("CNY", "USD", "CNY")
        )
    }

    @Test
    fun `validateCurrencyMatch transfer bill mismatch fails`() {
        assertEquals(
            "currency_mismatch:USD:CNY:CNY",
            CaptureImportService.validateCurrencyMatch("USD", "CNY", "CNY")
        )
    }

    @Test
    fun `validateCurrencyMatch target null same as single asset`() {
        assertEquals(
            CaptureImportService.validateCurrencyMatch("CNY", "USD"),
            CaptureImportService.validateCurrencyMatch("CNY", "USD", null)
        )
    }

    @Test
    fun `normalizeLegacyType repayment maps to transfer repayment`() {
        assertEquals(
            Bill.TYPE_TRANSFER to Bill.SUBTYPE_REPAYMENT,
            CaptureImportService.normalizeLegacyType(Bill.TYPE_REPAYMENT, Bill.SUBTYPE_NORMAL)
        )
    }

    @Test
    fun `normalizeLegacyType leaves expense unchanged`() {
        assertEquals(
            Bill.TYPE_EXPENSE to Bill.SUBTYPE_NORMAL,
            CaptureImportService.normalizeLegacyType(Bill.TYPE_EXPENSE, Bill.SUBTYPE_NORMAL)
        )
    }

    @Test
    fun `normalizeLegacyType leaves income refund unchanged`() {
        assertEquals(
            Bill.TYPE_INCOME to Bill.SUBTYPE_REFUND,
            CaptureImportService.normalizeLegacyType(Bill.TYPE_INCOME, Bill.SUBTYPE_REFUND)
        )
    }

    @Test
    fun `normalizeLegacyType leaves transfer unchanged`() {
        assertEquals(
            Bill.TYPE_TRANSFER to Bill.SUBTYPE_REPAYMENT,
            CaptureImportService.normalizeLegacyType(Bill.TYPE_TRANSFER, Bill.SUBTYPE_REPAYMENT)
        )
    }

    @Test
    fun `parseImportBill normalizes legacy repayment type`() {
        val obj = JSONObject()
            .put("captureId", "cap-legacy")
            .put("amountCents", 1000L)
            .put("type", Bill.TYPE_REPAYMENT)
        val parsed = CaptureImportService.parseImportBill(obj)
        assertEquals(Bill.TYPE_TRANSFER, parsed.type)
        assertEquals(Bill.SUBTYPE_REPAYMENT, parsed.subType)
    }

    @Test
    fun `parseImportBill normalizes legacy repayment with explicit subType`() {
        val obj = JSONObject()
            .put("captureId", "cap-legacy-explicit")
            .put("amountCents", 1000L)
            .put("type", Bill.TYPE_REPAYMENT)
            .put("subType", Bill.SUBTYPE_NORMAL)
        val parsed = CaptureImportService.parseImportBill(obj)
        assertEquals(Bill.TYPE_TRANSFER, parsed.type)
        assertEquals(Bill.SUBTYPE_REPAYMENT, parsed.subType)
    }

    @Test
    fun `parseImportBill leaves expense unchanged`() {
        val obj = JSONObject()
            .put("captureId", "cap-expense")
            .put("amountCents", 1000L)
            .put("type", Bill.TYPE_EXPENSE)
        val parsed = CaptureImportService.parseImportBill(obj)
        assertEquals(Bill.TYPE_EXPENSE, parsed.type)
        assertEquals(Bill.SUBTYPE_NORMAL, parsed.subType)
    }

    @Test
    fun `parseImportBill leaves transfer repayment unchanged`() {
        val obj = JSONObject()
            .put("captureId", "cap-transfer")
            .put("amountCents", 1000L)
            .put("type", Bill.TYPE_TRANSFER)
            .put("subType", Bill.SUBTYPE_REPAYMENT)
        val parsed = CaptureImportService.parseImportBill(obj)
        assertEquals(Bill.TYPE_TRANSFER, parsed.type)
        assertEquals(Bill.SUBTYPE_REPAYMENT, parsed.subType)
    }
}
