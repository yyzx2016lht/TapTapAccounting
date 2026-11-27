package com.taostudio.tapaccounting.capture.stats

import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class RuleHitStatsTest {

    private fun rule(
        id: Long,
        keyword: String,
        targetCategory: String? = "餐饮 - 咖啡",
        source: String = AccountingRule.Source.USER,
        matchMode: String = AccountingRule.MatchMode.SUBSTRING,
        isRegex: Boolean = false,
    ): AccountingRule = AccountingRule(
        id = id,
        keyword = keyword,
        isRegex = isRegex,
        matchField = AccountingRule.MatchField.NOTE,
        matchMode = matchMode,
        targetCategory = targetCategory,
        source = source,
    )

    @Test
    fun `short keyword risk follows AI substring only`() {
        assertTrue(RuleHitStats.isShortKeywordRisk(rule(1, "苹果", source = AccountingRule.Source.AI)))
        assertTrue(
            RuleHitStats.isShortKeywordRisk(
                rule(2, "茶", source = AccountingRule.Source.AI, matchMode = AccountingRule.MatchMode.ALL_TOKENS)
            )
        )
        assertFalse(
            RuleHitStats.isShortKeywordRisk(
                rule(3, "苹果", source = AccountingRule.Source.AI, matchMode = AccountingRule.MatchMode.EXACT)
            )
        )
        assertFalse(RuleHitStats.isShortKeywordRisk(rule(4, "苹果茶", source = AccountingRule.Source.AI)))
        assertFalse(RuleHitStats.isShortKeywordRisk(rule(5, "苹果", source = AccountingRule.Source.USER)))
        assertFalse(
            RuleHitStats.isShortKeywordRisk(
                rule(6, "苹果", source = AccountingRule.Source.AI, isRegex = true)
            )
        )
    }

    @Test
    fun `conflict keywords are same keyword different categories`() {
        val rules = listOf(
            rule(1, "咖啡", targetCategory = "餐饮 - 咖啡"),
            rule(2, " 咖啡 ", targetCategory = "交通 - 打车"),
            rule(3, "星巴克", targetCategory = "餐饮 - 咖啡"),
            rule(4, "星巴克", targetCategory = "餐饮 - 咖啡"),
        )
        assertEquals(setOf("咖啡"), RuleHitStats.conflictKeywords(rules))
    }

    @Test
    fun `health counts short conflict never recent`() {
        val now = 1_800_000_000_000L
        val rules = listOf(
            rule(1, "苹果", source = AccountingRule.Source.AI), // short risk
            rule(2, "咖啡", targetCategory = "餐饮 - 咖啡"), // conflict
            rule(3, " 咖啡 ", targetCategory = "交通 - 打车"), // conflict
            rule(4, "星巴克"), // hit long ago -> not recent, not never
            rule(5, "瑞幸"), // hit recently
            rule(6, "奶茶"), // never
        )
        val hits = mapOf(
            4L to RuleHitInfo(hitCount = 2, lastHitAt = now - 90L * 24 * 60 * 60 * 1000),
            5L to RuleHitInfo(hitCount = 1, lastHitAt = now - 5L * 24 * 60 * 60 * 1000),
        )
        val report = RuleHitStats.computeHealth(rules, hits, nowMs = now)
        assertEquals(1, report.shortKeywordRiskCount)
        assertEquals(2, report.conflictRuleCount)
        assertEquals(4, report.neverHitCount)
        assertEquals(1, report.recentlyHitCount)
    }

    @Test
    fun `recent window boundary is inclusive at 30 days`() {
        val now = 1_800_000_000_000L
        val rules = listOf(rule(1, "咖啡"))
        val atCutoff = RuleHitStats.computeHealth(
            rules,
            mapOf(1L to RuleHitInfo(1, now - RuleHitStats.RECENT_WINDOW_MS)),
            nowMs = now,
        )
        assertEquals(1, atCutoff.recentlyHitCount)
        assertEquals(0, atCutoff.neverHitCount)

        val justBefore = RuleHitStats.computeHealth(
            rules,
            mapOf(1L to RuleHitInfo(1, now - RuleHitStats.RECENT_WINDOW_MS - 1)),
            nowMs = now,
        )
        assertEquals(0, justBefore.recentlyHitCount)
        assertEquals(0, justBefore.neverHitCount)
    }

    @Test
    fun `capsule label shows clean keyword without source prefix or hit suffix`() {
        val userRule = rule(1, "  星巴克  ", source = AccountingRule.Source.USER)
        val aiRule = rule(2, "瑞幸", source = AccountingRule.Source.AI)
        val seedRule = rule(3, "滴滴", source = AccountingRule.Source.SEED)

        assertEquals("星巴克", RuleHitStats.capsuleLabel(userRule))
        assertEquals("瑞幸", RuleHitStats.capsuleLabel(aiRule))
        assertEquals("滴滴", RuleHitStats.capsuleLabel(seedRule))
        assertFalse(RuleHitStats.capsuleLabel(userRule).contains("手动"))
        assertFalse(RuleHitStats.capsuleLabel(aiRule).contains("AI"))
        assertFalse(RuleHitStats.capsuleLabel(seedRule).contains("预置"))
        assertFalse(RuleHitStats.capsuleLabel(userRule).contains("从未命中"))
    }

    @Test
    fun `hit summary formats dialog stats cleanly`() {
        assertEquals("统计加载中…", RuleHitStats.hitSummary(hit = null, loading = true, locale = Locale.US))
        assertEquals("从未命中", RuleHitStats.hitSummary(hit = null, loading = false, locale = Locale.US))
        assertEquals("命中 4 次", RuleHitStats.hitSummary(hit = RuleHitInfo(4, 0L), loading = false, locale = Locale.US))
        val withTime = RuleHitStats.hitSummary(
            hit = RuleHitInfo(2, 1_800_000_000_000L),
            loading = false,
            locale = Locale.US,
        )
        assertTrue(withTime.startsWith("命中 2 次 · 最近 "))
    }

    @Test
    fun `hit suffix never blank for loading never and hit`() {
        assertEquals(" · …", RuleHitStats.hitSuffix(hit = null, loading = true, locale = Locale.US))
        assertEquals(" · 从未命中", RuleHitStats.hitSuffix(hit = null, loading = false, locale = Locale.US))
        assertEquals(
            " · 从未命中",
            RuleHitStats.hitSuffix(hit = RuleHitInfo(0, 123L), loading = false, locale = Locale.US),
        )
        val suffix = RuleHitStats.hitSuffix(
            hit = RuleHitInfo(hitCount = 3, lastHitAt = 0L),
            loading = false,
            locale = Locale.US,
        )
        assertEquals(" · 3次", suffix)
        // 有时间时应带最近命中时间
        val withTime = RuleHitStats.hitSuffix(
            hit = RuleHitInfo(hitCount = 1, lastHitAt = 1_800_000_000_000L),
            loading = false,
            locale = Locale.US,
        )
        assertTrue(withTime.startsWith(" · 1次 · 最近 "))
    }

    @Test
    fun `formatLastHit empty for zero`() {
        assertEquals("", RuleHitStats.formatLastHit(0L, Locale.US))
    }

    @Test
    fun `empty rules health is all zero`() {
        val report = RuleHitStats.computeHealth(emptyList(), emptyMap(), nowMs = 1_800_000_000_000L)
        assertEquals(
            RuleHealthReport(
                shortKeywordRiskCount = 0,
                conflictRuleCount = 0,
                neverHitCount = 0,
                recentlyHitCount = 0,
            ),
            report,
        )
    }
}
