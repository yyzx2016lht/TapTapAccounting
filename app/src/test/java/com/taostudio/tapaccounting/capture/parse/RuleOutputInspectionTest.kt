package com.taostudio.tapaccounting.capture.parse

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RuleOutputInspectionTest {

    @Test
    fun `lowercase income is accepted and refund is localized`() {
        val result = AutoAccountingRuleEngine.inspectOutput(
            JSONObject("""{"type":"income","money":"0.95"}"""),
            "微信亲属卡退款",
        )
        assertTrue(result.valid)
        assertEquals("Income", result.type)
        assertEquals("收入/退款", result.localTypeLabel)
    }

    @Test
    fun `zero amount is rejected by production validation`() {
        val result = AutoAccountingRuleEngine.inspectOutput(
            JSONObject("""{"type":"Income","money":"0"}"""),
            "微信退款",
        )
        assertFalse(result.valid)
        assertTrue(result.warning.orEmpty().contains("金额无效"))
    }

    @Test
    fun `refund with expend type is flagged unclassified`() {
        val result = AutoAccountingRuleEngine.inspectOutput(
            JSONObject("""{"type":"Expend","money":"0.95"}"""),
            "微信亲属卡退款",
        )
        assertTrue(result.valid)
        assertEquals(null, result.localTypeLabel)
        assertTrue(result.warning.orEmpty().contains("待分类"))
    }

    @Test
    fun `missing type is rejected`() {
        val result = AutoAccountingRuleEngine.inspectOutput(
            JSONObject("""{"money":"0.95"}"""),
            "微信退款",
        )
        assertFalse(result.valid)
        assertTrue(result.warning.orEmpty().contains("缺少 type"))
    }
}
