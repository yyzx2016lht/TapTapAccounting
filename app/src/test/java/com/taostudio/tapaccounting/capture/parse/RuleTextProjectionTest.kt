package com.taostudio.tapaccounting.capture.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleTextProjectionTest {

    @Test
    fun `wechat mMap projection keeps newlines`() {
        val raw = """{"mMap":{"description":"退款金额¥0.95\n商户名称美团平台商户\n退款方式退回支付卡(农业银行3077)\n到账时间2026年11月6日 22:30:43","title":"亲属卡退款到账通知"}}"""
        val text = RuleTextProjection.extract(raw)
        assertTrue(text!!.contains("退款金额¥0.95\n商户名称美团平台商户"))
    }

    @Test
    fun `notice text projection`() {
        val raw = """{"title":"动账提醒","text":"您尾号3529账户收入人民币0.01元"}"""
        assertEquals("您尾号3529账户收入人民币0.01元", RuleTextProjection.extract(raw))
    }

    @Test
    fun `nested content projection`() {
        val raw = """{"content":"{\"content\":\"付款成功￥12.34\",\"title\":\"付款成功\"}"}"""
        assertEquals("{\"content\":\"付款成功￥12.34\",\"title\":\"付款成功\"}", RuleTextProjection.extract(raw))
    }

    @Test
    fun `legacy newline regex matches projected text`() {
        val raw = """{"mMap":{"description":"退款金额¥0.95\n商户名称美团平台商户\n退款方式退回支付卡(农业银行3077)\n到账时间2026年11月6日 22:30:43","title":"亲属卡退款到账通知"}}"""
        val text = RuleTextProjection.extract(raw)!!
        val match = java.util.regex.Pattern
            .compile("退款金额¥([0-9.]+)\n商户名称([^\n]+)\n退款方式([^\n]+)\n到账时间([^\n]+)")
            .matcher(text)
        assertTrue(match.find())
        assertEquals("0.95", match.group(1))
        assertEquals("美团平台商户", match.group(2))
    }
}
