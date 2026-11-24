package com.taostudio.tapaccounting

import com.taostudio.tapaccounting.data.local.entity.Category
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AiPromptBuilderTest {

    private val food = Category(id = 1, name = "吃的", type = 0)
    private val fruit = Category(id = 2, name = "水果", type = 0, parentId = 1)
    private val salary = Category(id = 5, name = "工资", type = 1)
    private val categories = listOf(food, fruit, salary)

    @Test
    fun `category prompt keeps parent path and user note`() {
        val prompt = AiPromptBuilder.buildCategoryClassifyUserPrompt(
            note = "苹果",
            candidates = listOf(fruit),
            allCategories = categories
        )
        assertEquals("分类候选：\n- 吃的 - 水果\n用户备注：苹果", prompt)
    }

    @Test
    fun `batch category prompt numbers notes and flattens newlines`() {
        val prompt = AiPromptBuilder.buildCategoryClassifyBatchUserPrompt(
            notes = listOf("苹果\n30", "雪梨"),
            candidates = listOf(fruit),
            allCategories = categories
        )
        assertEquals("分类候选：\n- 吃的 - 水果\n用户备注：\n1. 苹果 30\n2. 雪梨\n", prompt)
    }

    @Test
    fun `split note prompt uses cents and type label`() {
        val prompt = AiPromptBuilder.buildSplitNoteUserPrompt(
            note = "苹果30\n雪梨40",
            totalCents = 1000L,
            billType = com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_EXPENSE
        )
        assertEquals("用户备注：苹果30 雪梨40\n付款总额（分）：1000\n账单类型：支出", prompt)
    }

    @Test
    fun `split image prompt mentions multi-page merge only for multiple images`() {
        val single = AiPromptBuilder.buildSplitImageUserPrompt(
            totalCents = 2500L,
            billType = com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_INCOME,
            imageCount = 1,
            candidates = listOf(fruit)
        )
        assertEquals("付款总额（分）：2500\n账单类型：收入\n【分类候选】\n水果", single)

        val multi = AiPromptBuilder.buildSplitImageUserPrompt(
            totalCents = 2500L,
            billType = com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_EXPENSE,
            imageCount = 2,
            candidates = listOf(fruit)
        )
        assertTrue(multi.contains("共 2 张图片"))
        assertTrue(multi.contains("请合并所有图片中的商品明细"))
    }

    @Test
    fun `audio accounting prompt is verbatim`() {
        assertEquals(
            "请直接听取随附语音，提取其中的记账信息；如果不是记账内容，按 no_bill + reply 输出。",
            AiPromptBuilder.buildAudioAccountingUserPrompt()
        )
    }

    @Test
    fun `receipt vision user text appends supplement with fixed prefix`() {
        val prompt = AiPromptBuilder.buildReceiptVisionUserText(3, "  第二张是同一单  ")
        assertTrue(prompt.endsWith("\n\n用户补充说明（优先参考）：\n第二张是同一单"))
        assertEquals(prompt, prompt.trimEnd())
    }

    @Test
    fun `auto rule prompt keeps instruction and converted payload order`() {
        val prompt = AiPromptBuilder.buildAutoRuleUserPrompt(
            app = "com.example",
            type = "notification",
            rawJson = """{"amount":"12.30"}""",
            userInstruction = "只匹配金额",
            currentPattern = "amount"
        )
        assertTrue(prompt.startsWith("应用包名：com.example\n事件类型：notification\n"))
        assertTrue(prompt.contains("当前正在微调的匹配表达式/现有规则：\namount\n"))
        assertTrue(prompt.contains("用户对话调整要求（请严格按此要求修改或补充匹配逻辑）：\n只匹配金额\n"))
        assertTrue(prompt.contains("规则匹配文本（换行已移除，pattern 必须匹配这段）："))
        assertTrue(prompt.endsWith("原始报文 JSON（仅用于理解字段来源，不要直接对它写正则）：\n{\"amount\":\"12.30\"}"))
    }
}
