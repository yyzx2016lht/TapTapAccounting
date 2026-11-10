package com.taostudio.tapaccounting.capture.parse

import com.taostudio.tapaccounting.capture.data.CategoryRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class CaptureRuleMatcherTest {

    private fun rule(
        keyword: String,
        matchField: String,
        category: String,
        enabled: Boolean = true,
    ) = CategoryRule(
        keyword = keyword,
        matchField = matchField,
        targetCategoryName = category,
        enabled = enabled,
    )

    @Test
    fun `note rule matches note`() {
        val rules = listOf(rule("苹果", CategoryRule.MATCH_NOTE, "水果"))
        assertEquals("水果", CaptureRuleMatcher.matchNoteCategory(rules, "买了苹果"))
    }

    @Test
    fun `any rule matches note`() {
        val rules = listOf(rule("苹果", CategoryRule.MATCH_ANY, "水果"))
        assertEquals("水果", CaptureRuleMatcher.matchNoteCategory(rules, "苹果"))
    }

    @Test
    fun `merchant rule does not match note`() {
        val rules = listOf(rule("沃尔玛", CategoryRule.MATCH_MERCHANT, "超市"))
        assertNull(CaptureRuleMatcher.matchNoteCategory(rules, "沃尔玛"))
    }

    @Test
    fun `merchant rule is skipped even when an any rule follows`() {
        val rules = listOf(
            rule("沃尔玛", CategoryRule.MATCH_MERCHANT, "超市"),
            rule("苹果", CategoryRule.MATCH_ANY, "水果"),
        )
        assertEquals("水果", CaptureRuleMatcher.matchNoteCategory(rules, "沃尔玛买了苹果"))
    }

    @Test
    fun `no rule returns null`() {
        assertNull(CaptureRuleMatcher.matchNoteCategory(emptyList(), "苹果"))
        assertNull(
            CaptureRuleMatcher.matchNoteCategory(
                listOf(rule("苹果", CategoryRule.MATCH_NOTE, "水果")),
                "香蕉",
            ),
        )
    }

    @Test
    fun `blank note returns null`() {
        val rules = listOf(rule("苹果", CategoryRule.MATCH_ANY, "水果"))
        assertNull(CaptureRuleMatcher.matchNoteCategory(rules, null))
        assertNull(CaptureRuleMatcher.matchNoteCategory(rules, "   "))
    }

    @Test
    fun `AssetNameResolver does not map bare yue to Alipay and preserves tail numbers`() {
        val assets = listOf(
            com.taostudio.tapaccounting.data.local.entity.Asset(id = 1, name = "微信", type = "FUND", balance = 0.0),
            com.taostudio.tapaccounting.data.local.entity.Asset(id = 2, name = "支付宝", type = "FUND", balance = 0.0),
            com.taostudio.tapaccounting.data.local.entity.Asset(id = 3, name = "工商银行(3529)", type = "FUND", balance = 0.0),
            com.taostudio.tapaccounting.data.local.entity.Asset(id = 4, name = "工商银行(5468)", type = "FUND", balance = 0.0),
        )
        assertNull(com.taostudio.tapaccounting.logic.AssetNameResolver.resolve(assets, "余额"))
        assertEquals("微信", com.taostudio.tapaccounting.logic.AssetNameResolver.resolve(assets, "零钱")?.name)
        assertEquals("支付宝", com.taostudio.tapaccounting.logic.AssetNameResolver.resolve(assets, "支付宝余额")?.name)
        assertEquals(
            "工商银行(3529)",
            com.taostudio.tapaccounting.logic.AssetNameResolver.resolve(assets, "工商银行储蓄卡（3529）")?.name,
        )
        assertNull(com.taostudio.tapaccounting.logic.AssetNameResolver.resolve(assets, "工商银行储蓄卡(9999)"))
    }
}
