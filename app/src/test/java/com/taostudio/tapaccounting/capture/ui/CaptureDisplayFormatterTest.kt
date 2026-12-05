package com.taostudio.tapaccounting.capture.ui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CaptureDisplayFormatterTest {

    @Test
    fun `friendlySourceLabel maps known packages and hides unknown package names`() {
        assertEquals("云闪付", CaptureDisplayFormatter.friendlySourceLabel("com.unionpay"))
        assertEquals("招商银行", CaptureDisplayFormatter.friendlySourceLabel("cmb.pb"))
        assertEquals("建设银行", CaptureDisplayFormatter.friendlySourceLabel("com.chinamworld.main"))
        assertEquals("短信", CaptureDisplayFormatter.friendlySourceLabel("com.android.phone"))
        assertEquals("微信", CaptureDisplayFormatter.friendlySourceLabel("com.tencent.mm"))
        assertEquals("微信", CaptureDisplayFormatter.friendlySourceLabel("WECHAT"))
        assertEquals("支付宝", CaptureDisplayFormatter.friendlySourceLabel("com.eg.android.AlipayGphone"))
        assertEquals("支付宝", CaptureDisplayFormatter.friendlySourceLabel("ALIPAY"))
        assertEquals("工商银行", CaptureDisplayFormatter.friendlySourceLabel("com.icbc"))
        assertEquals("钱包", CaptureDisplayFormatter.friendlySourceLabel("com.finshell.wallet"))
        assertEquals("美团", CaptureDisplayFormatter.friendlySourceLabel("com.sankuai.meituan"))
        assertEquals("应用通知", CaptureDisplayFormatter.friendlySourceLabel("com.unknown.bank.app"))
        assertEquals("短渠道名", CaptureDisplayFormatter.friendlySourceLabel("短渠道名"))
    }

    @Test
    fun `extracts title and snippet for cmb sms`() {
        val raw = JSONObject()
            .put("sender", "95555")
            .put("body", "【招商银行】您账户4852于11月30日10:16在GOOGLE*CHATGPT预授权冻结USD21.19（人民币141.02）")
            .toString()

        val title = CaptureDisplayFormatter.extractEventTitle("com.android.phone", null, raw)
        val snippet = CaptureDisplayFormatter.extractEventSnippet(raw)

        assertEquals("招商银行 · 95555", title)
        assertTrue(snippet.contains("GOOGLE*CHATGPT"))
        assertTrue(snippet.contains("人民币141.02"))
    }

    @Test
    fun `extracts title and snippet for bank notification`() {
        val raw = JSONObject()
            .put("title", "交易提醒")
            .put("text", "您尾号1234卡于11月30日支出人民币88.50元【建设银行】")
            .toString()

        val title = CaptureDisplayFormatter.extractEventTitle("com.chinamworld.main", null, raw)
        val snippet = CaptureDisplayFormatter.extractEventSnippet(raw)

        assertEquals("建设银行", title)
        assertTrue(snippet.contains("交易提醒"))
        assertTrue(snippet.contains("88.50元"))
    }

    @Test
    fun `extracts title and snippet for wechat pay mMap`() {
        val raw = JSONObject()
            .put(
                "mMap",
                JSONObject()
                    .put("title", "已支付¥12.34")
                    .put("description", "使用零钱支付¥12.34\n收款方 便利店")
                    .put("display_name", "便利店")
                    .put("source", "微信支付"),
            )
            .toString()

        val title = CaptureDisplayFormatter.extractEventTitle("WECHAT", null, raw)
        val snippet = CaptureDisplayFormatter.extractEventSnippet(raw)

        assertEquals("便利店", title)
        assertEquals("使用零钱支付¥12.34 · 收款方 便利店", snippet)
        assertFalse(snippet.contains("\n"))
    }

    @Test
    fun `extracts title and snippet for wechat transfer details`() {
        val descItems = JSONArray()
            .put(JSONObject().put("key", "转账金额").put("value", "¥50.00"))
            .put(JSONObject().put("key", "转账时间").put("value", "2026-11-30 10:00"))
        val wcpayinfo = JSONObject()
            .put("status_desc", "已收钱")
            .put("desc_item_list", descItems)
        val nested = JSONObject()
            .put("msg", JSONObject().put("appmsg", JSONObject().put("wcpayinfo", wcpayinfo)))
        val raw = JSONObject()
            .put("type", "transfer")
            .put("hookerUser", "李四")
            .put("content", nested.toString())
            .toString()

        val title = CaptureDisplayFormatter.extractEventTitle("WECHAT", null, raw)
        val snippet = CaptureDisplayFormatter.extractEventSnippet(raw)

        assertEquals("李四", title)
        assertTrue(snippet.contains("已收钱"))
        assertTrue(snippet.contains("转账金额 ¥50.00"))
    }
}
