package com.taostudio.tapaccounting.capture.refund

import com.taostudio.tapaccounting.capture.contract.CaptureStatus
import com.taostudio.tapaccounting.capture.contract.LocalBillType
import com.taostudio.tapaccounting.capture.data.PaymentCapture
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RefundSignalDetectorTest {

    private fun capture(
        billType: Int?,
        ruleName: String? = null,
        channel: String? = null,
        merchant: String? = null,
        rawJson: String? = null,
    ): PaymentCapture = PaymentCapture(
        id = "c",
        source = "WECHAT",
        amountCents = 1000L,
        paidAt = 100L,
        capturedAt = 100L,
        bookName = "日常账本",
        billType = billType,
        subType = null,
        needsRefundLink = false,
        status = CaptureStatus.PENDING,
        ruleName = ruleName,
        channel = channel,
        merchant = merchant,
        rawJson = rawJson,
        createdAt = 100L,
        updatedAt = 100L,
    )

    @Test
    fun `income with refund words becomes refund`() {
        val result = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_INCOME, rawJson = """{"title":"退款到账通知"}""")
        )
        assertEquals(LocalBillType.SUBTYPE_REFUND, result.subType)
        assertTrue(result.needsRefundLink)
    }

    @Test
    fun `refund english word is recognized`() {
        val result = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_INCOME, merchant = "Refund from shop")
        )
        assertEquals(LocalBillType.SUBTYPE_REFUND, result.subType)
    }

    @Test
    fun `rebate cashback and red packet are not refunds`() {
        listOf("返利到账", "返现奖励", "收到红包").forEach { text ->
            val result = RefundSignalDetector.apply(
                capture(LocalBillType.TYPE_INCOME, merchant = text)
            )
            assertEquals(text, null, result.subType)
            assertFalse(result.needsRefundLink)
        }
    }

    @Test
    fun `expense is never upgraded to refund by text`() {
        val result = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_EXPENSE, merchant = "退款")
        )
        assertEquals(null, result.subType)
    }

    @Test
    fun `wechat remittance detail with refund_bank_type key is not treated as refund`() {
        val rawJson = """
            {"trans_status":2001,"retcode":"0","retmsg":"ok","fee":14100,"fee_type":"1","refund_bank_type":"BANK","payer_name":"wxid_wfwaijtrjv9h22","receiver_name":"wxid_jbq2932imzyt22","status_desc":"你已收款，资金已存入零钱","status_supplementary":"<_wc_custom_link_ href=\"weixin://wcpay/transfer/watchbalance\">零钱余额</_wc_custom_link_>","delay_confirm_flag":0,"is_payer":false,"desc_item_list":[{"key":"转账说明","value":"gpt plus 续费","item_type":2}]}
        """.trimIndent()

        val result = RefundSignalDetector.apply(
            capture(
                billType = LocalBillType.TYPE_INCOME,
                ruleName = "微信收款",
                channel = "微信[转账收款]",
                merchant = "微信好友",
                rawJson = rawJson,
            )
        )

        assertEquals(null, result.subType)
        assertFalse(result.needsRefundLink)
    }

    @Test
    fun `nested json string containing refund key name is not treated as refund`() {
        val rawJson = """
            {"payload":"{\"refund_bank_type\":\"BANK\",\"refund_status\":\"none\",\"desc\":\"正常收款\"}","items":["{\"refund_id\":\"123\"}"]}
        """.trimIndent()

        val result = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_INCOME, rawJson = rawJson)
        )

        assertEquals(null, result.subType)
        assertFalse(result.needsRefundLink)
    }

    @Test
    fun `pure url or href attribute containing refund is not treated as refund`() {
        val rawJson = """
            {"detailUrl":"https://pay.example.com/refund?id=1","wxUrl":"weixin://wcpay/refund/detail","aliUrl":"alipays://platformapi/startapp?page=refund","httpUrl":"http://example.com/refund","linkHtml":"<_wc_custom_link_ href=\"weixin://wcpay/refund\">查看详情</_wc_custom_link_>","singleQuoteHtml":"<a href='https://example.com/refund'>零钱余额</a>"}
        """.trimIndent()

        val result = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_INCOME, rawJson = rawJson)
        )

        assertEquals(null, result.subType)
        assertFalse(result.needsRefundLink)
    }

    @Test
    fun `nested real refund json and plain text refund still match`() {
        val mMapResult = RefundSignalDetector.apply(
            capture(
                LocalBillType.TYPE_INCOME,
                rawJson = """{"mMap":{"description":"退款金额¥55.00，已退回原支付方式"}}""",
            )
        )
        assertEquals(LocalBillType.SUBTYPE_REFUND, mMapResult.subType)
        assertTrue(mMapResult.needsRefundLink)

        val nestedStringRefund = RefundSignalDetector.apply(
            capture(
                LocalBillType.TYPE_INCOME,
                rawJson = """{"payload":"{\"description\":\"Order refund completed\"}"}""",
            )
        )
        assertEquals(LocalBillType.SUBTYPE_REFUND, nestedStringRefund.subType)
        assertTrue(nestedStringRefund.needsRefundLink)

        val plainTextFallback = RefundSignalDetector.apply(
            capture(
                LocalBillType.TYPE_INCOME,
                rawJson = "非JSON纯文本：商户退款到账 12.00 元",
            )
        )
        assertEquals(LocalBillType.SUBTYPE_REFUND, plainTextFallback.subType)
        assertTrue(plainTextFallback.needsRefundLink)
    }

    @Test
    fun `english refund uses word boundary and ignores underscore identifiers`() {
        val identifierResult = RefundSignalDetector.apply(
            capture(LocalBillType.TYPE_INCOME, rawJson = """{"status":"refund_bank_type"}""")
        )
        assertEquals(null, identifierResult.subType)
        assertFalse(identifierResult.needsRefundLink)
    }
}
