package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssetMappingLayoutTest {

    private fun rule(id: Long, pattern: String, target: String): AssetMappingRule =
        AssetMappingRule(
            id = id,
            pattern = pattern,
            targetAssetName = target,
            isRegex = false,
            sort = 0,
            enabled = true,
        )

    @Test
    fun groupsActiveAssetsEvenWithZeroRulesAndIsolatesArchivedAndUnmatched() {
        val rules = listOf(
            rule(1, "零钱", "微信"),
            rule(2, "建设银行储蓄卡(3529)", "建设银行(3529)"),
            rule(3, "中国建设银行储蓄账户(3529)", "建设银行"),
            rule(4, "支付宝基金", "基金"),
            rule(5, "云闪付卡", "云闪付"),
        )

        val layout = buildAssetMappingLayout(
            rules = rules,
            activeAssetNames = listOf("微信", "支付宝", "建设银行"),
            archivedAssetNames = listOf("云闪付", "欧元现金"),
            query = "",
        )

        assertTrue(layout.hasAppAssets)
        assertEquals(listOf("微信", "支付宝", "建设银行"), layout.activeSections.map { it.assetName })
        assertEquals(1, layout.activeSections[0].rules.size)
        assertEquals(0, layout.activeSections[1].rules.size)
        assertEquals(1, layout.activeSections[2].rules.size)

        assertEquals(listOf("云闪付", "欧元现金"), layout.archivedSections.map { it.assetName })
        assertEquals(1, layout.archivedSections[0].rules.size)
        assertEquals(0, layout.archivedSections[1].rules.size)

        assertEquals(listOf(2L, 4L), layout.unmatchedRules.map { it.id })
    }

    @Test
    fun searchFiltersAcrossActiveArchivedAndUnmatched() {
        val rules = listOf(
            rule(1, "零钱", "微信"),
            rule(2, "建设银行储蓄卡(3529)", "建设银行(3529)"),
            rule(3, "中国建设银行储蓄账户(3529)", "建设银行"),
            rule(4, "云闪付(3529)", "云闪付"),
        )

        val byPattern = buildAssetMappingLayout(
            rules = rules,
            activeAssetNames = listOf("微信", "建设银行"),
            archivedAssetNames = listOf("云闪付"),
            query = "3529",
        )
        assertEquals(listOf("建设银行"), byPattern.activeSections.map { it.assetName })
        assertEquals(listOf("云闪付"), byPattern.archivedSections.map { it.assetName })
        assertEquals(listOf(2L), byPattern.unmatchedRules.map { it.id })

        val byAssetName = buildAssetMappingLayout(
            rules = rules,
            activeAssetNames = listOf("微信", "建设银行"),
            archivedAssetNames = listOf("云闪付"),
            query = "微信",
        )
        assertEquals(listOf("微信"), byAssetName.activeSections.map { it.assetName })
        assertEquals(listOf(1L), byAssetName.activeSections[0].rules.map { it.id })
        assertTrue(byAssetName.archivedSections.isEmpty())
        assertTrue(byAssetName.unmatchedRules.isEmpty())
    }

    @Test
    fun fallsBackToTargetGroupingWhenAppAssetsUnavailable() {
        val rules = listOf(
            rule(1, "零钱", "微信"),
            rule(2, "建设银行储蓄卡(3529)", "建设银行(3529)"),
        )

        val layout = buildAssetMappingLayout(
            rules = rules,
            activeAssetNames = emptyList(),
            archivedAssetNames = emptyList(),
            query = "",
        )

        assertFalse(layout.hasAppAssets)
        assertEquals(listOf("微信", "建设银行(3529)"), layout.fallbackSections.map { it.assetName })
    }
}
