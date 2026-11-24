package com.taostudio.tapaccounting

import com.taostudio.tapaccounting.capture.parse.RuleDataConvert
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.Category

/**
 * `AIService` 的提示词组装归口：分类、拆分、票据、语音、规则学习等
 * 只在这里拼接文本，业务编排留在对应 service。
 *
 * 所有提示词文本、顺序、换行与拆分前逐字一致（零行为变更）。
 */
internal object AiPromptBuilder {

    fun buildReceiptVisionSystemPrompt(promptContext: AIAccountingPromptContext): String =
        AIPrompts.RECEIPT_VISION_RETRY_PROMPT_DEFAULT +
            AIPrompts.buildReceiptVisionPaymentMethodRule(
                promptContext.assetFeatureEnabled,
                promptContext.assetNames
            ) +
            AIPrompts.buildSameItemMergeRule()

    fun buildReceiptVisionUserText(imageCount: Int, supplementText: String): String = buildString {
        append(AIPrompts.receiptVisionUserInstruction(imageCount))
        val supplement = supplementText.trim()
        if (supplement.isNotBlank()) {
            append("\n\n用户补充说明（优先参考）：\n")
            append(supplement)
        }
    }

    fun buildAudioAccountingUserPrompt(): String =
        "请直接听取随附语音，提取其中的记账信息；如果不是记账内容，按 no_bill + reply 输出。"

    fun buildCategoryClassifyUserPrompt(
        note: String,
        candidates: List<Category>,
        allCategories: List<Category>
    ): String = buildString {
        appendCategoryCandidates(candidates, allCategories)
        append("用户备注：").append(note)
    }

    fun buildCategoryClassifyBatchUserPrompt(
        notes: List<String>,
        candidates: List<Category>,
        allCategories: List<Category>
    ): String = buildString {
        appendCategoryCandidates(candidates, allCategories)
        appendLine("用户备注：")
        notes.forEachIndexed { index, note ->
            append(index + 1).append(". ")
                .append(note.replace('\n', ' ').replace('\r', ' '))
                .append('\n')
        }
    }

    private fun StringBuilder.appendCategoryCandidates(
        candidates: List<Category>,
        allCategories: List<Category>
    ) {
        val byId = allCategories.associateBy { it.id }
        appendLine("分类候选：")
        candidates.forEach { category ->
            val parent = category.parentId?.let { byId[it] }
            append("- ")
            if (parent != null) append(parent.name).append(" - ")
            appendLine(category.name)
        }
    }

    fun buildSplitNoteUserPrompt(note: String, totalCents: Long, billType: Int): String {
        val typeLabel = if (billType == Bill.TYPE_EXPENSE) "支出" else "收入"
        return buildString {
            append("用户备注：")
                .append(note.replace('\n', ' ').replace('\r', ' '))
                .append('\n')
            append("付款总额（分）：").append(totalCents).append('\n')
            append("账单类型：").append(typeLabel)
        }
    }

    fun buildSplitImageUserPrompt(
        totalCents: Long,
        billType: Int,
        imageCount: Int,
        candidates: List<Category>
    ): String {
        val typeLabel = if (billType == Bill.TYPE_EXPENSE) "支出" else "收入"
        return buildString {
            append("付款总额（分）：").append(totalCents).append('\n')
            append("账单类型：").append(typeLabel).append('\n')
            if (imageCount > 1) {
                append("共 ").append(imageCount).append(" 张图片，可能是同一笔订单的多页/多张凭证：\n")
                append("请合并所有图片中的商品明细，并去掉重复条目，不要重复计算同一行。\n")
            }
            append("【分类候选】\n")
            append(candidates.joinToString("\n") { it.name })
        }
    }

    fun buildAutoRuleUserPrompt(
        app: String,
        type: String,
        rawJson: String,
        userInstruction: String? = null,
        currentPattern: String? = null,
    ): String = buildString {
        append("应用包名：").append(app).append('\n')
        append("事件类型：").append(type).append('\n')
        if (!currentPattern.isNullOrBlank()) {
            append("当前正在微调的匹配表达式/现有规则：\n").append(currentPattern).append('\n')
        }
        if (!userInstruction.isNullOrBlank()) {
            append("用户对话调整要求（请严格按此要求修改或补充匹配逻辑）：\n").append(userInstruction).append('\n')
        }
        append("规则匹配文本（换行已移除，pattern 必须匹配这段）：\n")
            .append(RuleDataConvert.convert(rawJson).take(4000)).append('\n')
        append("原始报文 JSON（仅用于理解字段来源，不要直接对它写正则）：\n")
            .append(rawJson.take(4000))
    }
}
