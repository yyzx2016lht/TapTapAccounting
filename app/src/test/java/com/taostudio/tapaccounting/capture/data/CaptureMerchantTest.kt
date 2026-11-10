package com.taostudio.tapaccounting.capture.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureMerchantTest {

    private fun capture(
        merchant: String?,
        rawJson: String?,
    ): PaymentCapture = PaymentCapture(
        id = "c1",
        source = "WECHAT",
        amountCents = 400L,
        currency = "CNY",
        merchant = merchant,
        paidAt = 1_794_000_000_000L,
        capturedAt = 1_794_000_000_000L,
        rawJson = rawJson,
        createdAt = 1_794_000_000_000L,
        updatedAt = 1_794_000_000_000L,
    )

    @Test
    fun `display name wins over stale cached shop`() {
        val item = capture(
            merchant = "付款给从新改变(**锋)",
            rawJson = """{"mMap":{"display_name":"小霞包","cachedPayShop":"付款给从新改变(**锋)"}}""",
        )
        assertEquals("小霞包", CaptureMerchant.preferred(item))
    }

    @Test
    fun `top level display name is also supported`() {
        val item = capture(
            merchant = "旧商户",
            rawJson = """{"display_name":"瑞幸咖啡"}""",
        )
        assertEquals("瑞幸咖啡", CaptureMerchant.preferred(item))
    }

    @Test
    fun `generic display name falls back to merchant`() {
        val item = capture(
            merchant = "瑞幸咖啡",
            rawJson = """{"mMap":{"display_name":"微信支付"}}""",
        )
        assertEquals("瑞幸咖啡", CaptureMerchant.preferred(item))
    }

    @Test
    fun `missing raw json keeps merchant`() {
        assertEquals("瑞幸咖啡", CaptureMerchant.preferred(capture("瑞幸咖啡", null)))
    }

    @Test
    fun `blank everything returns null`() {
        assertNull(CaptureMerchant.preferred(capture(null, null)))
    }
}
