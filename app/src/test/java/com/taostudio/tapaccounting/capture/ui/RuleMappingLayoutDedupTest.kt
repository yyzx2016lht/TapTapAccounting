package com.taostudio.tapaccounting.capture.ui

import com.taostudio.tapaccounting.capture.data.AssetMappingRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [buildAssetMappingLayout] 拆到 RuleMappingLayout.kt 后补充的边界用例：
 * 资产名去重、大小写归一与空白过滤不应随文件搬迁而改变。
 */
class RuleMappingLayoutDedupTest {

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
    fun dedupesAssetNamesCaseInsensitivelyAndSkipsBlankEntries() {
        val layout = buildAssetMappingLayout(
            rules = emptyList(),
            activeAssetNames = listOf(" 微信 ", "微信", "", "Alipay"),
            archivedAssetNames = listOf("alipay", "  ", "云闪付"),
            query = "",
        )

        assertEquals(listOf("微信", "Alipay"), layout.activeSections.map { it.assetName })
        assertEquals(listOf("云闪付"), layout.archivedSections.map { it.assetName })
        assertTrue(layout.unmatchedRules.isEmpty())
    }

    @Test
    fun fallbackGroupingUsesPlaceholderForBlankTargetNames() {
        val layout = buildAssetMappingLayout(
            rules = listOf(
                rule(1, "零钱", ""),
                rule(2, "零钱通", "  "),
                rule(3, "建行", "建设银行"),
            ),
            activeAssetNames = emptyList(),
            archivedAssetNames = emptyList(),
            query = "",
        )

        assertEquals(listOf("未命名账户", "建设银行"), layout.fallbackSections.map { it.assetName })
        assertEquals(listOf(1L, 2L), layout.fallbackSections[0].rules.map { it.id })
    }
}
