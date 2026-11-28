package com.taostudio.tapaccounting

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RuleKeywordPolicyTest {

    @Test
    fun `generic words are rejected`() {
        RuleKeywordPolicy.GENERIC_KEYWORDS.forEach { word ->
            assertEquals("", RuleKeywordPolicy.sanitize(word))
        }
    }

    @Test
    fun `recipient style keyword is rejected`() {
        assertEquals("", RuleKeywordPolicy.sanitize("给妈妈"))
        assertEquals("", RuleKeywordPolicy.sanitize("给某某"))
    }

    @Test
    fun `quoted keyword is cleaned`() {
        assertEquals("苹果", RuleKeywordPolicy.sanitize("  “苹果”。  "))
        assertEquals("瑞幸咖啡", RuleKeywordPolicy.sanitize("关键词：瑞幸咖啡"))
    }

    @Test
    fun `keyword longer than eight chars is rejected`() {
        assertEquals("", RuleKeywordPolicy.sanitize("这是一个特别长的关键词"))
        assertEquals("苹果手机壳", RuleKeywordPolicy.sanitize("苹果手机壳"))
    }

    @Test
    fun `short standalone note is used directly`() {
        assertEquals("苹果", RuleKeywordPolicy.directKeywordFromNote("苹果"))
        assertEquals("星巴克", RuleKeywordPolicy.directKeywordFromNote(" 星巴克 "))
        assertEquals("打车", RuleKeywordPolicy.directKeywordFromNote("打车"))
    }

    @Test
    fun `sentence note falls back to ai`() {
        assertNull(RuleKeywordPolicy.directKeywordFromNote("买了苹果"))
        assertNull(RuleKeywordPolicy.directKeywordFromNote("苹果15"))
        assertNull(RuleKeywordPolicy.directKeywordFromNote("楼下超市"))
        assertNull(RuleKeywordPolicy.directKeywordFromNote("午饭"))
        assertNull(RuleKeywordPolicy.directKeywordFromNote(""))
    }

    @Test
    fun `combined keyword is rejected by sanitize`() {
        assertEquals("", RuleKeywordPolicy.sanitize("香蕉和苹果"))
        assertEquals("", RuleKeywordPolicy.sanitize("香蕉、苹果"))
        // 单个合法短词不受影响
        assertEquals("香蕉", RuleKeywordPolicy.sanitize("香蕉"))
        // 名称里带“和”但属于专名（非两侧>=2字的并列词）时仍保留
        assertEquals("和平饭店", RuleKeywordPolicy.sanitize("和平饭店"))
        assertEquals("共和家园", RuleKeywordPolicy.sanitize("共和家园"))
        assertEquals("太和殿", RuleKeywordPolicy.sanitize("太和殿"))
    }

    @Test
    fun `conjunction note splits into atomic keywords`() {
        assertEquals(listOf("香蕉", "苹果"), RuleKeywordPolicy.directKeywordsFromNote("香蕉和苹果"))
        assertEquals(listOf("香蕉", "苹果"), RuleKeywordPolicy.directKeywordsFromNote("买了香蕉和苹果"))
        assertEquals(listOf("香蕉", "苹果"), RuleKeywordPolicy.directKeywordsFromNote("我买了香蕉和苹果"))
        assertEquals(
            listOf("苹果", "香蕉", "橘子"),
            RuleKeywordPolicy.directKeywordsFromNote("苹果、香蕉、橘子"),
        )
        assertEquals(listOf("咖啡", "面包"), RuleKeywordPolicy.directKeywordsFromNote("咖啡和面包"))
    }

    @Test
    fun `complex sentence still falls back to ai`() {
        assertNull(RuleKeywordPolicy.directKeywordsFromNote("中午在楼下水果店买了香蕉和苹果共30块"))
        assertNull(RuleKeywordPolicy.directKeywordsFromNote("买了苹果"))
        assertNull(RuleKeywordPolicy.directKeywordsFromNote(""))
    }

    @Test
    fun `sanitize list splits dedupes and filters`() {
        // keywords 数组（新协议）与 keyword 组合串（旧协议）都走同一套清洗
        assertEquals(
            listOf("香蕉", "苹果"),
            RuleKeywordPolicy.sanitizeList(listOf("香蕉", "苹果")),
        )
        assertEquals(
            listOf("香蕉", "苹果"),
            RuleKeywordPolicy.sanitizeList(listOf("香蕉和苹果")),
        )
        assertEquals(
            listOf("香蕉", "苹果"),
            RuleKeywordPolicy.sanitizeList(listOf("买了香蕉", "苹果", "香蕉")),
        )
        assertEquals(
            listOf("苹果", "香蕉", "橘子"),
            RuleKeywordPolicy.sanitizeList(listOf("苹果、香蕉、橘子")),
        )
        // 泛词 / 纯数字被过滤；买单不被误剥成单
        assertEquals(listOf("香蕉"), RuleKeywordPolicy.sanitizeList(listOf("午饭", "123", "香蕉")))
        assertEquals(listOf("买单"), RuleKeywordPolicy.sanitizeList(listOf("买单")))
    }

    @Test
    fun `sanitize list respects max count`() {
        val candidates = listOf("甲甲", "乙乙", "丙丙", "丁丁", "戊戊", "己己")
        assertEquals(5, RuleKeywordPolicy.sanitizeList(candidates).size)
        assertEquals(listOf("甲甲", "乙乙"), RuleKeywordPolicy.sanitizeList(candidates, maxCount = 2))
        assertEquals(emptyList<String>(), RuleKeywordPolicy.sanitizeList(candidates, maxCount = 0))
    }
}
