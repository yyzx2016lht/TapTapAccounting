package com.taostudio.tapaccounting

import android.content.Context
import com.taostudio.tapaccounting.data.local.entity.Category
import com.taostudio.tapaccounting.logic.SplitAmounts
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** 聊天入口的二分类结果。 */
internal fun normalizeChatIntent(intent: String): String = when (intent.trim().uppercase(Locale.ROOT)) {
    "BOOKKEEPING", "ACCOUNTING_CREATE" -> "BOOKKEEPING"
    "GENERAL_CHAT" -> "GENERAL_CHAT"
    else -> "BOOKKEEPING"
}

/**
 * AI 能力门面。
 *
 * Phase 2B 深度拆分后，本对象只保留公开 API 契约、提示词常量与数据模型；
 * 具体实现分布在：
 * - [AiHttpTransport]：OkHttp/Retrofit、SSE、模型探测与错误归类
 * - [AiPromptBuilder]：提示词与消息文本组装
 * - [AiMultimodalService]：票据/截图/图片/语音/视频多模态链路
 * - [AiBillAnalysisService]：文本记账、意图路由、分类、拆单、规则学习、文本聊天
 *
 * 所有函数签名、默认参数与拆分前完全一致，外部调用方零改动。
 */
object AIService {

    const val MULTI_BILL_PROMPT_DEFAULT = AIPrompts.MULTI_BILL_PROMPT_DEFAULT
    val RULE_EXTRACT_PROMPT_DEFAULT get() = com.taostudio.tapaccounting.logic.RuleDialogHelper.DEFAULT_RULE_PROMPT
    const val RECEIPT_VISION_RETRY_PROMPT_DEFAULT = AIPrompts.RECEIPT_VISION_RETRY_PROMPT_DEFAULT
    const val IMAGE_ACCOUNTING_PROMPT = AIPrompts.IMAGE_ACCOUNTING_PROMPT
    const val CHAT_ASSISTANT_PROMPT_DEFAULT = AIPrompts.CHAT_ASSISTANT_PROMPT_DEFAULT

    fun getDefaultSingleBillPrompt(ctx: Context): String =
        getDefaultMultiBillPrompt(ctx)

    fun getDefaultMultiBillPrompt(ctx: Context): String =
        if (Prefs.isAssetFeatureEnabled(ctx)) {
            AIPrompts.MULTI_BILL_PROMPT_DEFAULT
        } else {
            AIPromptsWithoutAccount.MULTI_BILL_PROMPT_DEFAULT
        }

    // ── 语音转写 ──────────────────────────────────────────────

    suspend fun speechToText(ctx: Context, audioFile: File): String? =
        AiMultimodalService.speechToText(ctx, audioFile)

    // ── 文本记账 / 意图 / 分类 / 拆单 / 规则 ─────────────────

    suspend fun analyzeAccounting(
        ctx: Context,
        userInput: String,
        onProgress: ((String) -> Unit)? = null,
        isFromChat: Boolean = false,
        chatTurns: List<ChatTurn> = emptyList()
    ): JSONObject? = AiBillAnalysisService.analyzeAccounting(
        ctx = ctx,
        userInput = userInput,
        onProgress = onProgress,
        isFromChat = isFromChat,
        chatTurns = chatTurns
    )

    suspend fun analyzeAccountingFromAudio(
        ctx: Context,
        audioFile: File,
        audioFormat: String = "wav",
        onProgress: ((String) -> Unit)? = null,
        chatTurns: List<ChatTurn> = emptyList()
    ): JSONObject? = AiBillAnalysisService.analyzeAccountingFromAudio(
        ctx = ctx,
        audioFile = audioFile,
        audioFormat = audioFormat,
        onProgress = onProgress,
        chatTurns = chatTurns
    )

    suspend fun classifyIntent(
        ctx: Context,
        userText: String,
        images: List<Pair<String, String>> = emptyList()
    ): String = AiBillAnalysisService.classifyIntent(ctx, userText, images)

    suspend fun classifyCategory(
        ctx: Context,
        note: String,
        billType: Int,
        categories: List<Category>
    ): Category? = AiBillAnalysisService.classifyCategory(ctx, note, billType, categories)

    suspend fun classifyCategories(
        ctx: Context,
        notes: List<String>,
        billType: Int,
        categories: List<Category>
    ): List<Category?> = AiBillAnalysisService.classifyCategories(ctx, notes, billType, categories)

    suspend fun splitNoteItems(
        ctx: Context,
        note: String,
        totalCents: Long,
        billType: Int,
    ): List<SplitAmounts.RawItem> =
        AiBillAnalysisService.splitNoteItems(ctx, note, totalCents, billType)

    // ── 多模态：票据 / 截图 / 图片 / 语音 / 视频 ──────────────

    suspend fun analyzeReceiptByImage(
        ctx: Context,
        imageBase64: String,
        mimeType: String = "image/jpeg",
        supplementText: String = ""
    ): String = AiMultimodalService.analyzeReceiptByImage(ctx, imageBase64, mimeType, supplementText)

    suspend fun probeVisionInputSupport(ctx: Context, modelName: String? = null): Boolean =
        AiMultimodalService.probeVisionInputSupport(ctx, modelName)

    suspend fun analyzeScreenAccountingByImage(
        ctx: Context,
        imageBase64: String,
        mimeType: String = "image/jpeg",
        sourceKind: String = "screen_capture",
        supplementText: String = "",
        onProgress: ((String) -> Unit)? = null,
        isFromChat: Boolean = false,
        chatTurns: List<ChatTurn> = emptyList(),
        quickScreenMode: Boolean = false
    ): JSONObject? = AiMultimodalService.analyzeScreenAccountingByImage(
        ctx = ctx,
        imageBase64 = imageBase64,
        mimeType = mimeType,
        sourceKind = sourceKind,
        supplementText = supplementText,
        onProgress = onProgress,
        isFromChat = isFromChat,
        chatTurns = chatTurns,
        quickScreenMode = quickScreenMode
    )

    /**
     * 多图直出记账：一次性把所有图片发给多模态，直接返回 JSON 结果。
     */
    suspend fun analyzeScreenAccountingByImages(
        ctx: Context,
        images: List<Pair<String, String>>,
        sourceKind: String = "receipt_image",
        supplementText: String = "",
        onProgress: ((String) -> Unit)? = null,
        isFromChat: Boolean = false,
        chatTurns: List<ChatTurn> = emptyList(),
        quickScreenMode: Boolean = false
    ): JSONObject? = AiMultimodalService.analyzeScreenAccountingByImages(
        ctx = ctx,
        images = images,
        sourceKind = sourceKind,
        supplementText = supplementText,
        onProgress = onProgress,
        isFromChat = isFromChat,
        chatTurns = chatTurns,
        quickScreenMode = quickScreenMode
    )

    /**
     * 多图自然语言摘要：一次性把所有图片发给多模态，返回文字摘要。
     */
    suspend fun analyzeReceiptByImages(
        ctx: Context,
        images: List<Pair<String, String>>,
        supplementText: String = ""
    ): String = AiMultimodalService.analyzeReceiptByImages(ctx, images, supplementText)

    suspend fun splitImageItems(
        ctx: Context,
        imageBase64: String,
        mimeType: String = "image/jpeg",
        totalCents: Long,
        billType: Int,
        categories: List<Category>,
    ): List<ImageSplitRawItem> = AiMultimodalService.splitImageItems(
        ctx = ctx,
        imageBase64 = imageBase64,
        mimeType = mimeType,
        totalCents = totalCents,
        billType = billType,
        categories = categories,
    )

    /** 多张图片当作同一笔订单的凭证一起识别（多页小票/多张截图）。 */
    suspend fun splitImageItemsMulti(
        ctx: Context,
        images: List<Pair<String, String>>,
        totalCents: Long,
        billType: Int,
        categories: List<Category>,
    ): List<ImageSplitRawItem> = AiMultimodalService.splitImageItemsMulti(
        ctx = ctx,
        images = images,
        totalCents = totalCents,
        billType = billType,
        categories = categories,
    )

    // ── 模型列表 / 连通性 ────────────────────────────────────

    suspend fun fetchModels(ctx: Context, apiKey: String): List<String> =
        AiHttpTransport.fetchModels(ctx, apiKey)

    suspend fun fetchModelsForProvider(
        ctx: Context,
        preset: AiProviderPreset,
        apiKey: String
    ): List<String> = AiHttpTransport.fetchModelsForProvider(ctx, preset, apiKey)

    suspend fun fetchModelsWithDetails(
        url: String,
        apiKey: String,
        opencodeSessionId: String? = null
    ): List<String> = AiHttpTransport.fetchModelsWithDetails(url, apiKey, opencodeSessionId)

    // ── 规则学习 ─────────────────────────────────────────────

    suspend fun suggestRuleKeywords(
        ctx: Context,
        items: List<RuleKeywordInput>,
    ): List<String> = AiBillAnalysisService.suggestRuleKeywords(ctx, items)

    /** 每条备注返回 1..N 个独立原子关键词（并列商品会拆开）。 */
    suspend fun suggestRuleKeywordsMulti(
        ctx: Context,
        items: List<RuleKeywordInput>,
    ): List<List<String>> = AiBillAnalysisService.suggestRuleKeywordsMulti(ctx, items)

    suspend fun suggestRuleKeyword(
        ctx: Context,
        note: String,
        categoryName: String,
        billType: Int,
    ): String = AiBillAnalysisService.suggestRuleKeyword(ctx, note, categoryName, billType)

    suspend fun generateAutoRule(
        ctx: Context,
        app: String,
        type: String,
        rawJson: String,
        userInstruction: String? = null,
        currentPattern: String? = null,
    ): JSONObject? = AiBillAnalysisService.generateAutoRule(
        ctx = ctx,
        app = app,
        type = type,
        rawJson = rawJson,
        userInstruction = userInstruction,
        currentPattern = currentPattern,
    )

    // ── 聊天 / 助手 ──────────────────────────────────────────

    suspend fun simpleChat(ctx: Context, prompt: String): String =
        AiBillAnalysisService.simpleChat(ctx, prompt)

    suspend fun generateAccountingAssistantReply(
        ctx: Context,
        userInput: String,
        billSummary: String = "",
        extractorReplyHint: String = "",
        chatTurns: List<ChatTurn> = emptyList()
    ): String = AiBillAnalysisService.generateAccountingAssistantReply(
        ctx = ctx,
        userInput = userInput,
        billSummary = billSummary,
        extractorReplyHint = extractorReplyHint,
        chatTurns = chatTurns
    )

    suspend fun generateGeneralChatReply(
        ctx: Context,
        userInput: String,
        chatTurns: List<ChatTurn> = emptyList(),
        replyGuideHint: String = "",
        accountingCasualMode: Boolean = false,
        openConversationMode: Boolean = false,
        onDelta: ((String) -> Unit)? = null
    ): StreamResult = AiBillAnalysisService.generateGeneralChatReply(
        ctx = ctx,
        userInput = userInput,
        chatTurns = chatTurns,
        replyGuideHint = replyGuideHint,
        accountingCasualMode = accountingCasualMode,
        openConversationMode = openConversationMode,
        onDelta = onDelta
    )

    suspend fun generateGeneralChatReplyWithImages(
        ctx: Context,
        userInput: String,
        images: List<Pair<String, String>>,
        chatTurns: List<ChatTurn> = emptyList(),
        accountingCasualMode: Boolean = false,
        openConversationMode: Boolean = false,
        onDelta: ((String) -> Unit)? = null
    ): StreamResult = AiMultimodalService.generateGeneralChatReplyWithImages(
        ctx = ctx,
        userInput = userInput,
        images = images,
        chatTurns = chatTurns,
        accountingCasualMode = accountingCasualMode,
        openConversationMode = openConversationMode,
        onDelta = onDelta
    )

    /**
     * 聊天场景语音直发：把音频直接发给多模态模型，不再先 ASR 转文字。
     */
    suspend fun generateGeneralChatReplyWithAudio(
        ctx: Context,
        audioFile: File,
        audioFormat: String = "wav",
        chatTurns: List<ChatTurn> = emptyList(),
        openConversationMode: Boolean = false,
        onDelta: ((String) -> Unit)? = null
    ): StreamResult = AiMultimodalService.generateGeneralChatReplyWithAudio(
        ctx = ctx,
        audioFile = audioFile,
        audioFormat = audioFormat,
        chatTurns = chatTurns,
        openConversationMode = openConversationMode,
        onDelta = onDelta
    )

    /**
     * 聊天场景视频直发：把视频直接发给多模态模型。
     */
    suspend fun generateGeneralChatReplyWithVideo(
        ctx: Context,
        videoFile: File,
        videoMime: String = "video/mp4",
        chatTurns: List<ChatTurn> = emptyList(),
        openConversationMode: Boolean = false,
        onDelta: ((String) -> Unit)? = null
    ): StreamResult = AiMultimodalService.generateGeneralChatReplyWithVideo(
        ctx = ctx,
        videoFile = videoFile,
        videoMime = videoMime,
        chatTurns = chatTurns,
        openConversationMode = openConversationMode,
        onDelta = onDelta
    )

    suspend fun streamAccountingAssistantReply(
        ctx: Context,
        userInput: String,
        billSummary: String = "",
        extractorReplyHint: String = "",
        chatTurns: List<ChatTurn> = emptyList(),
        onDelta: (String) -> Unit
    ): Boolean = AiBillAnalysisService.streamAccountingAssistantReply(
        ctx = ctx,
        userInput = userInput,
        billSummary = billSummary,
        extractorReplyHint = extractorReplyHint,
        chatTurns = chatTurns,
        onDelta = onDelta
    )

    suspend fun probeDirectAudioInputSupport(ctx: Context, modelName: String? = null): Boolean =
        AiMultimodalService.probeDirectAudioInputSupport(ctx, modelName)

    fun extractAccountingAssistantReply(root: JSONObject): String =
        AccountingResponsePostProcessor.extractAccountingAssistantReply(root)

    fun markVisualAccountingReviewDraft(
        root: JSONObject,
        sourceKind: String,
        naturalSummary: String = "",
        includePaymentMethod: Boolean = true
    ): JSONObject = AccountingResponsePostProcessor.markVisualAccountingReviewDraft(
        root,
        sourceKind,
        naturalSummary,
        includePaymentMethod
    )

    // ── 数据模型（对外契约，保持原嵌套位置） ─────────────────

    data class StreamResult(
        val content: String,
        val reasoning: String,
        val completed: Boolean,
        val sawDone: Boolean,
        val parseError: Exception? = null,
        val transportError: Exception? = null
    )

    data class ImageSplitRawItem(
        val name: String,
        val amountCents: Long? = null,
        val category: String? = null,
    )

    data class RuleKeywordInput(val note: String, val categoryName: String, val billType: Int)
}
