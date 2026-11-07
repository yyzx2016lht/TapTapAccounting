package com.taostudio.tapaccounting.capture.parse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleJsBuilderTest {

    @Test
    fun `bill type normalization is case insensitive`() {
        assertEquals(RuleJsBuilder.BILL_INCOME, RuleJsBuilder.normalizeBillType("income"))
        assertEquals(RuleJsBuilder.BILL_INCOME, RuleJsBuilder.normalizeBillType("INCOME"))
        assertEquals(RuleJsBuilder.BILL_TRANSFER, RuleJsBuilder.normalizeBillType("transfer"))
        assertEquals(RuleJsBuilder.BILL_EXPEND, RuleJsBuilder.normalizeBillType("unknown"))
    }

    @Test
    fun `build js returns timeText and no Date parse`() {
        val js = RuleJsBuilder.buildJs(
            RuleJsBuilder.RuleForm(
                app = "com.tencent.mm",
                name = "微信亲属卡退款",
                pattern = "退款金额¥([0-9.]+)商户名称(.*?)退款方式(.*?)到账时间(.*?)(?:,|】|$)",
                billType = RuleJsBuilder.BILL_INCOME,
                amountField = "$1",
                merchantField = "$2",
                accountFromField = "$3",
                timeField = "$4",
            ),
            "rule_user_test",
        )
        assertTrue(js.contains("timeText: rawTime"))
        assertFalse(js.contains("Date.parse"))
    }

    @Test
    fun `extracts and replaces wechat titles`() {
        val js = """var rule_1=function(){var o=["退款到账通知"];return t.parseWechat(r,a,"微信支付",o)}();"""
        val titles = RuleJsBuilder.extractWechatTitles(js)
        assertEquals(listOf("退款到账通知"), titles)

        val patched = RuleJsBuilder.replaceWechatTitles(
            js,
            listOf("退款到账通知", "亲属卡退款到账通知"),
        )
        assertNotNull(patched)
        assertTrue(patched!!.contains("[\"退款到账通知\",\"亲属卡退款到账通知\"]"))
    }

    @Test
    fun `returns null when title array is not a string array`() {
        val js = """var o=[/退款到账通知/i];t.parseWechat(r,a,"微信支付",o)"""
        assertEquals(null, RuleJsBuilder.extractWechatTitles(js))
    }
}
