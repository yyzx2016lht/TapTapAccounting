package com.taostudio.tapaccounting.capture.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleDataConvertTest {

    @Test
    fun `flattens wechat mMap and removes newlines`() {
        val raw = """
            {"mMap":{"description":"退款金额¥0.95\n商户名称美团平台商户\n退款方式退回支付卡(农业银行3077)\n到账时间2026年11月6日 22:30:43","title":"亲属卡退款到账通知","source":"微信支付","t":1793975451384}}
        """.trimIndent()

        val converted = RuleDataConvert.convert(raw)

        assertFalse(converted.contains("\n"))
        assertTrue(converted.contains("mMap:【"))
        assertTrue(converted.contains("description:退款金额¥0.95商户名称美团平台商户"))
        assertTrue(converted.contains("title:亲属卡退款到账通知"))
    }

    @Test
    fun `flattens nested json string`() {
        val raw = """{"content":"{\"content\":\"付款成功￥12.34\",\"title\":\"付款成功\"}","t":1}"""
        val converted = RuleDataConvert.convert(raw)
        assertTrue(converted.contains("content:【content:付款成功￥12.34,title:付款成功】"))
        assertTrue(converted.contains("t:1"))
    }

    @Test
    fun `prompt example regex matches converted refund text`() {
        val raw = """{"mMap":{"description":"退款金额¥0.95\n商户名称美团平台商户\n退款方式退回支付卡(农业银行3077)\n到账时间2026年11月6日 22:30:43","title":"亲属卡退款到账通知","source":"微信支付","t":1793975451384}}"""
        val converted = RuleDataConvert.convert(raw)
        val match = java.util.regex.Pattern
            .compile("退款金额¥([0-9.]+)商户名称(.*?)退款方式退回(.*?)到账时间(.*?)(?:,|】|$)")
            .matcher(converted)
        assertTrue(match.find())
        assertEquals("0.95", match.group(1))
        assertEquals("美团平台商户", match.group(2))
        assertEquals("支付卡(农业银行3077)", match.group(3))
        assertEquals("2026年11月6日 22:30:43", match.group(4))
    }
}
