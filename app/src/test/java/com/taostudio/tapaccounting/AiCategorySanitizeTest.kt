package com.taostudio.tapaccounting

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Wave 3 第 6 项：AI 分类防幻觉护栏。
 *
 * 不变量：[sanitizeAiCategoryName] / [normalizeAccountingResult] 的输出恒为
 * 用户现有分类白名单中的分类；编造的新分类、跨收支类型、空白、乱码一律收口到
 * 合法分类或兜底「其他」，绝不透出幻觉分类。提示词里的用户分类列表保持完整。
 */
class AiCategorySanitizeTest {

    private val expenseCats = listOf("餐饮 - 午餐", "交通 - 地铁", "其他")
    private val incomeCats = listOf("工资", "其它")

    private fun billJson(
        type: Int,
        categoryName: String? = null,
        categoryId: String? = null
    ): JSONObject = JSONObject().apply {
        put("type", type)
        put("amount", 10.0)
        if (categoryName != null) put("category_name", categoryName)
        if (categoryId != null) put("category_id", categoryId)
    }

    private fun normalize(vararg bills: JSONObject): JSONArray {
        val root = JSONObject().put("bills", JSONArray(bills.toList()))
        normalizeAccountingResult(
            root = root,
            expenseCats = expenseCats,
            incomeCats = incomeCats,
            assetNames = emptyList(),
            assetFeatureEnabled = false
        )
        return root.getJSONArray("bills")
    }

    // ---- sanitizeAiCategoryName 直测 ----

    @Test
    fun `hallucinated category falls back to other`() {
        assertEquals("其他", sanitizeAiCategoryName("火星探险分期", expenseCats))
    }

    @Test
    fun `cross type category falls back to other`() {
        // 支出账单里出现收入分类名：不认，收口。
        assertEquals("其他", sanitizeAiCategoryName("工资", expenseCats))
    }

    @Test
    fun `blank and garbage fall back to other`() {
        assertEquals("其他", sanitizeAiCategoryName("", expenseCats))
        assertEquals("其他", sanitizeAiCategoryName("   ", expenseCats))
        assertEquals("其他", sanitizeAiCategoryName("???", expenseCats))
    }

    @Test
    fun `valid exact and separator variants preserved`() {
        // 既有语义：二级分类必须带完整「父 - 子」路径，裸叶子名不认（防猜错账）。
        assertEquals("餐饮 - 午餐", sanitizeAiCategoryName("餐饮 - 午餐", expenseCats))
        assertEquals("餐饮 - 午餐", sanitizeAiCategoryName("餐饮 > 午餐", expenseCats))
        assertEquals("餐饮 - 午餐", sanitizeAiCategoryName("餐饮 / 午餐", expenseCats))
        assertEquals("其他", sanitizeAiCategoryName("午餐", expenseCats))
        assertEquals("其他", sanitizeAiCategoryName("交通", expenseCats))
    }

    @Test
    fun `ambiguous leaf without parent falls back to other`() {
        val cats = listOf("宠物 - 药品", "医疗 - 药品", "其他")
        // 只回叶子名且多处同名：不能猜，收口而不是挑第一条。
        assertEquals("其他", sanitizeAiCategoryName("药品", cats))
        assertEquals("宠物 - 药品", sanitizeAiCategoryName("宠物 - 药品", cats))
    }

    @Test
    fun `no other candidate falls back to first candidate`() {
        val cats = listOf("餐饮", "交通")
        assertEquals("餐饮", sanitizeAiCategoryName("火星探险", cats))
    }

    @Test
    fun `empty candidates return empty string`() {
        assertEquals("", sanitizeAiCategoryName("餐饮", emptyList()))
    }

    // ---- normalizeAccountingResult 端到端 ----

    @Test
    fun `category id out of range falls back to other`() {
        val out = normalize(billJson(type = 0, categoryId = "e99"))
        assertEquals("其他", out.getJSONObject(0).getString("category_name"))
    }

    @Test
    fun `category id with wrong type prefix falls back to other`() {
        // 支出账单拿收入 id：跨类型，收口。
        val out = normalize(billJson(type = 0, categoryId = "i0"))
        assertEquals("其他", out.getJSONObject(0).getString("category_name"))
    }

    @Test
    fun `valid category id resolves`() {
        val out = normalize(billJson(type = 1, categoryId = "i0"))
        assertEquals("工资", out.getJSONObject(0).getString("category_name"))
    }

    @Test
    fun `hallucinated category name in bills array falls back to other`() {
        val root = JSONObject().put(
            "bills",
            JSONArray(
                listOf(
                    billJson(type = 0, categoryName = "餐饮 - 午餐"),
                    billJson(type = 0, categoryName = "AI自创-量子餐饮"),
                    billJson(type = 1, categoryName = "交通 - 地铁"),
                    billJson(type = 0, categoryName = "")
                )
            )
        )
        normalizeAccountingResult(
            root = root,
            expenseCats = expenseCats,
            incomeCats = incomeCats,
            assetNames = emptyList(),
            assetFeatureEnabled = false
        )
        val bills = root.getJSONArray("bills")
        assertEquals("餐饮 - 午餐", bills.getJSONObject(0).getString("category_name"))
        assertEquals("其他", bills.getJSONObject(1).getString("category_name"))
        // 跨类型：支出账单写收入分类 → 收口
        assertEquals("其它", bills.getJSONObject(2).getString("category_name"))
        // 空白 → 收口
        assertEquals("其他", bills.getJSONObject(3).getString("category_name"))
    }

    @Test
    fun `transfer and repayment untouched`() {
        val root = JSONObject().put(
            "bills",
            JSONArray(
                listOf(
                    billJson(type = 2, categoryName = "转账"),
                    billJson(type = 2, categoryName = "还款")
                )
            )
        )
        normalizeAccountingResult(
            root = root,
            expenseCats = expenseCats,
            incomeCats = incomeCats,
            assetNames = emptyList(),
            assetFeatureEnabled = false
        )
        val bills = root.getJSONArray("bills")
        assertEquals("转账", bills.getJSONObject(0).getString("category_name"))
        assertEquals("还款", bills.getJSONObject(1).getString("category_name"))
    }

    @Test
    fun `outputs are always within whitelist`() {
        val raws = listOf("火星", "工资", "", "午餐", "e5", "餐饮 > 午餐", "  ")
        val whitelist = (expenseCats + incomeCats).toSet()
        raws.forEach { raw ->
            val sanitized = sanitizeAiCategoryName(raw, expenseCats)
            assertTrue("hallucinated output: $sanitized", sanitized in expenseCats.toSet())
        }
        assertTrue(whitelist.contains("工资"))
    }
}
