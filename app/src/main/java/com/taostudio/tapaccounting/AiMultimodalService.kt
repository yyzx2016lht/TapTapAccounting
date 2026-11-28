package com.taostudio.tapaccounting

import android.content.Context
import android.util.Base64
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.taostudio.tapaccounting.logic.SplitAmounts
import com.taostudio.tapaccounting.logic.SplitPreviewException
import kotlinx.coroutines.CancellationException
import okhttp3.MultipartBody
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import org.json.JSONObject
import java.io.File

/**
 * 多模态链路：票据/截图记账、图片拆单、语音转写、语音/视频/图片聊天。
 *
 * 实现从 `AIService` 原样搬出；提示词在 [AiPromptBuilder]，HTTP 在 [AiHttpTransport]。
 */
internal object AiMultimodalService {

    private fun enableThinkingForVision(ctx: Context): Boolean = Prefs.isAiThinkingVisionEnabled(ctx)

    /**
     * 读取文件并做 Base64 编码。
     *
     * 大文件（尤其视频）会同时占用原始字节与编码后的字符串，低内存机型上可能直接 OOM。
     * 捕获 [OutOfMemoryError] 后转成可展示的 [IllegalStateException]，让界面给出提示而不是进程闪退。
     * 注意：此时内存已经紧张，只构造短消息，不再拼接文件内容。
     */
    private fun encodeFileBase64(file: File): String =
        try {
            Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
        } catch (e: OutOfMemoryError) {
            throw IllegalStateException("设备内存不足，请发送更短的语音或更小的视频", e)
        }

    // ── 语音转写 ──────────────────────────────────────────────

    suspend fun speechToText(ctx: Context, audioFile: File): String? {
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) return null
        if (!audioFile.exists() || audioFile.length() <= 44L) return null

        val mimeType = detectSpeechAudioMimeType(audioFile)
        val modelName = AiModelSlots.resolveSpeechModel(ctx)
        if (modelName.isEmpty()) return null

        return try {
            val providerId = Prefs.getAiProvider(ctx)
            val parsed = when (providerId) {
                AiProviderRegistry.PROVIDER_QWEN,
                AiProviderRegistry.PROVIDER_MIMO -> speechToTextViaChatInputAudio(
                    ctx = ctx,
                    apiKey = apiKey,
                    audioFile = audioFile,
                    mimeType = mimeType,
                    modelName = modelName
                )

                else -> {
                    val requestFile = audioFile.asRequestBody(mimeType.toMediaTypeOrNull())
                    val filePart = MultipartBody.Part.createFormData("file", audioFile.name, requestFile)
                    val modelPart = MultipartBody.Part.createFormData("model", modelName)
                    parseSpeechText(
                        AiHttpTransport.getSpeechApi(ctx).transcribe("Bearer $apiKey", modelPart, filePart)
                    )
                }
            }
            if (!parsed.isNullOrBlank()) {
                Logger.d(ctx, "AIService", "Cloud ASR success. model=$modelName, mime=$mimeType, textLen=${parsed.length}")
            } else {
                Logger.d(ctx, "AIService", "Cloud ASR empty response. model=$modelName")
            }
            parsed
        } catch (e: Exception) {
            Logger.dPriv(
                ctx,
                "AIService",
                "Cloud ASR failed. model=$modelName, errType=${e.javaClass.simpleName}",
                "Cloud ASR failure detail=${detailedHttpError(e)}"
            )
            null
        }
    }

    private suspend fun speechToTextViaChatInputAudio(
        ctx: Context,
        apiKey: String,
        audioFile: File,
        mimeType: String,
        modelName: String
    ): String? {
        if (audioFile.length() > AiServiceConfig.MAX_AUDIO_INLINE_BYTES) return null
        val audioBase64 = encodeFileBase64(audioFile)
        val requestJson = JsonObject().apply {
            addProperty("model", modelName)
            add("messages", JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("role", "user")
                    add("content", JsonArray().apply {
                        add(JsonObject().apply {
                            addProperty("type", "input_audio")
                            add("input_audio", JsonObject().apply {
                                addProperty("data", "data:$mimeType;base64,$audioBase64")
                            })
                        })
                    })
                })
            })
        }
        if (Prefs.getAiProvider(ctx) == AiProviderRegistry.PROVIDER_MIMO) {
            requestJson.add("asr_options", JsonObject().apply {
                addProperty("language", "auto")
            })
        }
        val response = AiHttpTransport.getApi(ctx).chatRaw(
            "Bearer $apiKey",
            adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
        )
        return response.choices.firstOrNull()?.message?.content?.trim()
    }

    private fun parseSpeechText(response: AudioResponse): String? =
        listOf(response.text, response.result, response.transcript)
            .firstOrNull { !it.isNullOrBlank() }?.trim()

    // ── 票据 / 截图记账 ───────────────────────────────────────

    suspend fun analyzeReceiptByImage(
        ctx: Context,
        imageBase64: String,
        mimeType: String = "image/jpeg",
        supplementText: String = ""
    ): String {
        Logger.d(ctx, "AIService", "analyzeReceiptByImage: multimodal mode")
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[票据图片] USER: [图片输入]")
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")

        val model = AiModelSlots.resolveVisionModel(ctx).ifBlank { AiModelSlots.resolveTextModel(ctx) }
        val promptContext = buildAccountingPromptContext(ctx)
        val systemPrompt = AiPromptBuilder.buildReceiptVisionSystemPrompt(promptContext)
        val dataUrl = "data:$mimeType;base64,$imageBase64"
        val userText = AiPromptBuilder.buildReceiptVisionUserText(1, supplementText)

        val requestJson = buildVisionChatRequest(
            model = model,
            temperature = 0.1,
            systemPrompt = systemPrompt,
            dataUrl = dataUrl,
            userText = userText,
            enableThinking = enableThinkingForVision(ctx)
        )

        return try {
            val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
                ctx = ctx,
                apiKey = apiKey,
                requestJson = requestJson,
                logReasoning = enableThinkingForVision(ctx),
                reasoningLogTag = AiServiceConfig.LOG_RECEIPT_VISION
            )
            if (!streamed.completed) {
                // P1-25: 有 partial 内容时优先使用，避免直接丢弃
                if (streamed.content.isBlank()) {
                    throw streamed.parseError ?: streamed.transportError ?: IllegalStateException("图片识别流式回复未完整结束")
                }
                Logger.d(ctx, "AIService", "Stream incomplete but has content (${streamed.content.length} chars), using partial result")
            }
            val content = ReceiptImageInputHelper.normalizeVisionSummary(streamed.content)
            Logger.d(ctx, "AIService", "Receipt multimodal response received: contentLen=${content.length}")
            Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[票据图片] AI: ${content.take(3000)}")
            content
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "analyzeReceiptByImage failed: errType=${e.javaClass.simpleName}",
                "Receipt image failure detail=${detailedHttpError(e)}"
            )
            throw e
        }
    }

    suspend fun probeVisionInputSupport(ctx: Context, modelName: String? = null): Boolean {
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) return false
        val model = modelName?.takeIf { it.isNotBlank() } ?: AiModelSlots.resolveVisionModel(ctx)
        if (model.isBlank()) return false
        return runCatching {
            Logger.d(ctx, "AIService", "Probing vision input support. model=$model")
            val requestJson = buildVisionChatRequest(
                model = model,
                temperature = 0.1,
                dataUrl = "data:image/png;base64,${buildProbeImageBase64(ctx)}",
                userText = "Reply with OK only.",
                enableThinking = enableThinkingForVision(ctx)
            )
            val response = AiHttpTransport.getApi(ctx).chatRaw(
                "Bearer $apiKey",
                adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
            )
            Logger.d(ctx, "AIService", "Vision input support probe succeeded. model=$model")
            response.choices.firstOrNull()?.message?.content != null
        }.getOrElse {
            Logger.d(ctx, "AIService", "Vision input support probe failed. model=$model, errType=${it.javaClass.simpleName}")
            false
        }
    }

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
    ): JSONObject? {
        Logger.d(ctx, "AIService", "analyzeScreenAccountingByImage: multimodal accounting mode source=$sourceKind fromChat=$isFromChat quick=$quickScreenMode")
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[截图记账] USER: [屏幕截图]")
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) throw IllegalArgumentException("请先在设置中配置 API Key")

        val model = AiModelSlots.resolveVisionModel(ctx)
        if (model.isBlank()) throw IllegalArgumentException("请先在智能配置中选择视觉重试模型")

        val promptContext = buildAccountingPromptContext(ctx)
        val systemPrompt = buildScreenAccountingSystemPrompt(
            ctx = ctx,
            promptContext = promptContext,
            isFromChat = isFromChat,
            quickScreenMode = quickScreenMode
        )

        val taskInstruction = AIPrompts.buildScreenAccountingTaskInstruction(
            imageCount = 1,
            isFromChat = isFromChat,
            supplementText = supplementText,
            quickScreenMode = quickScreenMode
        )
        // 加载本地纠错规则（用 supplementText 匹配，无补充说明时跳过）
        val matchedPromptRules = if (supplementText.isNotBlank() && Prefs.isAiPromptCorrectionEnabled(ctx)) {
            val promptRules = loadActivePromptRules(ctx)
            findMatchedPromptRules(supplementText, promptRules)
        } else {
            emptyList()
        }
        val userText = buildScreenAccountingUserText(
            promptContext = promptContext,
            taskInstruction = taskInstruction,
            matchedPromptRules = matchedPromptRules
        )
        val attachment = MultimodalAttachmentPart(base64 = imageBase64, mime = mimeType)
        val requestJson = if (isFromChat && chatTurns.isNotEmpty()) {
            buildMultiTurnMultimodalChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = systemPrompt,
                historyTurns = chatTurns,
                attachments = listOf(attachment),
                userText = userText,
                enableThinking = enableThinkingForVision(ctx)
            )
        } else {
            buildMultimodalChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = systemPrompt,
                attachments = listOf(attachment),
                userText = userText,
                enableThinking = enableThinkingForVision(ctx)
            )
        }

        return try {
            onProgress?.invoke("正在识别图片中的交易...")
            val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
                ctx = ctx,
                apiKey = apiKey,
                requestJson = requestJson,
                logReasoning = enableThinkingForVision(ctx),
                reasoningLogTag = AiServiceConfig.LOG_SCREEN_ACCOUNTING,
                onContentDelta = if (onProgress == null) null else { delta ->
                    if (delta.isNotBlank()) onProgress("AI_STREAM_TEXT::$delta")
                },
                onProgressChars = null
            )
            if (!streamed.completed) {
                // P1-25: 有 partial 内容时优先使用，避免直接丢弃
                if (streamed.content.isBlank()) {
                    throw streamed.parseError ?: streamed.transportError ?: IllegalStateException("截图记账流式回复未完整结束")
                }
                Logger.d(ctx, "AIService", "Stream incomplete but has content (${streamed.content.length} chars), using partial result")
            }
            val content = streamed.content
            Logger.d(ctx, "AIService", "Screen accounting multimodal response: $content")
            Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[截图记账] AI: ${content.take(3000)}")
            val result = AccountingResponsePostProcessor.parseAnalyzeResult(content)

            result?.let { root ->
                AccountingResponsePostProcessor.normalizeAccountingWithLocalRules(ctx, root, promptContext, supplementText)
                if (!isFromChat && !quickScreenMode) {
                    AccountingResponsePostProcessor.markVisualAccountingReviewDraft(
                        root = root,
                        sourceKind = sourceKind,
                        naturalSummary = supplementText.trim(),
                        includePaymentMethod = promptContext.assetFeatureEnabled
                    )
                }
            }
            result
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "analyzeScreenAccountingByImage failed: errType=${e.javaClass.simpleName}",
                "Screen accounting image failure detail=${detailedHttpError(e)}"
            )
            throw e
        }
    }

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
    ): JSONObject? {
        Logger.d(ctx, "AIService", "analyzeScreenAccountingByImages: multi-image multimodal accounting, count=${images.size} fromChat=$isFromChat quick=$quickScreenMode")
        if (images.isEmpty()) throw IllegalArgumentException("图片列表不能为空")
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) throw IllegalArgumentException("请先在设置中配置 API Key")

        val model = AiModelSlots.resolveVisionModel(ctx)
        if (model.isBlank()) throw IllegalArgumentException("请先在智能配置中选择视觉重试模型")

        val promptContext = buildAccountingPromptContext(ctx)
        val systemPrompt = buildScreenAccountingSystemPrompt(
            ctx = ctx,
            promptContext = promptContext,
            isFromChat = isFromChat,
            quickScreenMode = quickScreenMode
        )

        val attachments = images.map { (base64, mime) ->
            MultimodalAttachmentPart(base64 = base64, mime = mime)
        }
        val taskInstruction = AIPrompts.buildScreenAccountingTaskInstruction(
            imageCount = images.size,
            isFromChat = isFromChat,
            supplementText = supplementText,
            quickScreenMode = quickScreenMode
        )
        val matchedPromptRules = if (supplementText.isNotBlank() && Prefs.isAiPromptCorrectionEnabled(ctx)) {
            val promptRules = loadActivePromptRules(ctx)
            findMatchedPromptRules(supplementText, promptRules)
        } else {
            emptyList()
        }
        val userText = buildScreenAccountingUserText(
            promptContext = promptContext,
            taskInstruction = taskInstruction,
            matchedPromptRules = matchedPromptRules
        )
        val requestJson = if (isFromChat && chatTurns.isNotEmpty()) {
            buildMultiTurnMultimodalChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = systemPrompt,
                historyTurns = chatTurns,
                attachments = attachments,
                userText = userText,
                enableThinking = enableThinkingForVision(ctx)
            )
        } else {
            buildMultimodalChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = systemPrompt,
                attachments = attachments,
                userText = userText,
                enableThinking = enableThinkingForVision(ctx)
            )
        }

        return try {
            onProgress?.invoke("正在识别图片中的交易...")
            val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
                ctx = ctx,
                apiKey = apiKey,
                requestJson = requestJson,
                logReasoning = enableThinkingForVision(ctx),
                reasoningLogTag = AiServiceConfig.LOG_SCREEN_ACCOUNTING,
                onContentDelta = if (onProgress == null) null else { delta ->
                    if (delta.isNotBlank()) onProgress("AI_STREAM_TEXT::$delta")
                },
                onProgressChars = null
            )
            if (!streamed.completed) {
                // P1-25: 有 partial 内容时优先使用，避免直接丢弃
                if (streamed.content.isBlank()) {
                    throw streamed.parseError ?: streamed.transportError ?: IllegalStateException("多图记账流式回复未完整结束")
                }
                Logger.d(ctx, "AIService", "Stream incomplete but has content (${streamed.content.length} chars), using partial result")
            }
            val content = streamed.content
            Logger.d(ctx, "AIService", "Multi-image accounting response: $content")
            val result = AccountingResponsePostProcessor.parseAnalyzeResult(content)

            result?.let { root ->
                AccountingResponsePostProcessor.normalizeAccountingWithLocalRules(ctx, root, promptContext, supplementText)
                if (!isFromChat && !quickScreenMode) {
                    AccountingResponsePostProcessor.markVisualAccountingReviewDraft(
                        root = root,
                        sourceKind = sourceKind,
                        naturalSummary = supplementText.trim(),
                        includePaymentMethod = promptContext.assetFeatureEnabled
                    )
                }
            }
            result
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "analyzeScreenAccountingByImages failed: errType=${e.javaClass.simpleName}",
                "Multi-image accounting failure detail=${detailedHttpError(e)}"
            )
            throw e
        }
    }

    /**
     * 多图自然语言摘要：一次性把所有图片发给多模态，返回文字摘要。
     */
    suspend fun analyzeReceiptByImages(
        ctx: Context,
        images: List<Pair<String, String>>,
        supplementText: String = ""
    ): String {
        Logger.d(ctx, "AIService", "analyzeReceiptByImages: multi-image multimodal OCR, count=${images.size}")
        if (images.isEmpty()) throw IllegalArgumentException("图片列表不能为空")
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")

        val model = AiModelSlots.resolveVisionModel(ctx).ifBlank { AiModelSlots.resolveTextModel(ctx) }
        val promptContext = buildAccountingPromptContext(ctx)
        val systemPrompt = AiPromptBuilder.buildReceiptVisionSystemPrompt(promptContext)
        val attachments = images.map { (base64, mime) ->
            MultimodalAttachmentPart(base64 = base64, mime = mime)
        }
        val userText = AiPromptBuilder.buildReceiptVisionUserText(images.size, supplementText)

        val requestJson = buildMultimodalChatRequest(
            model = model,
            temperature = 0.1,
            systemPrompt = systemPrompt,
            attachments = attachments,
            userText = userText,
            enableThinking = enableThinkingForVision(ctx)
        )

        return try {
            val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
                ctx = ctx,
                apiKey = apiKey,
                requestJson = requestJson,
                logReasoning = enableThinkingForVision(ctx),
                reasoningLogTag = AiServiceConfig.LOG_RECEIPT_VISION
            )
            if (!streamed.completed) {
                // P1-25: 有 partial 内容时优先使用，避免直接丢弃
                if (streamed.content.isBlank()) {
                    throw streamed.parseError ?: streamed.transportError ?: IllegalStateException("多图识别流式回复未完整结束")
                }
                Logger.d(ctx, "AIService", "Stream incomplete but has content (${streamed.content.length} chars), using partial result")
            }
            val content = ReceiptImageInputHelper.normalizeVisionSummary(streamed.content)
            Logger.d(ctx, "AIService", "Multi-image receipt response received: contentLen=${content.length}")
            content
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "analyzeReceiptByImages failed: errType=${e.javaClass.simpleName}",
                "Multi-image receipt failure detail=${detailedHttpError(e)}"
            )
            throw e
        }
    }

    // ── 图片拆单 ─────────────────────────────────────────────

    suspend fun splitImageItems(
        ctx: Context,
        imageBase64: String,
        mimeType: String = "image/jpeg",
        totalCents: Long,
        billType: Int,
        categories: List<com.taostudio.tapaccounting.data.local.entity.Category>,
    ): List<AIService.ImageSplitRawItem> = splitImageItemsInternal(
        ctx = ctx,
        images = listOf(imageBase64 to mimeType),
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
        categories: List<com.taostudio.tapaccounting.data.local.entity.Category>,
    ): List<AIService.ImageSplitRawItem> = splitImageItemsInternal(
        ctx = ctx,
        images = images,
        totalCents = totalCents,
        billType = billType,
        categories = categories,
    )

    private suspend fun splitImageItemsInternal(
        ctx: Context,
        images: List<Pair<String, String>>,
        totalCents: Long,
        billType: Int,
        categories: List<com.taostudio.tapaccounting.data.local.entity.Category>,
    ): List<AIService.ImageSplitRawItem> {
        if (images.isEmpty() || images.any { it.first.isBlank() }) {
            throw SplitPreviewException("split_empty", "图片数据为空")
        }
        if (billType != com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_EXPENSE &&
            billType != com.taostudio.tapaccounting.data.local.entity.Bill.TYPE_INCOME
        ) {
            throw SplitPreviewException("split_unsupported_type", "转账/还款/退款不支持图片拆分")
        }
        if (totalCents <= 0L) {
            throw SplitPreviewException("invalid_total", "付款金额无效，无法拆分")
        }

        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) {
            throw SplitPreviewException("ai_not_configured", "请先在敲敲记账中配置 AI API Key")
        }
        val model = AiModelSlots.resolveVisionModel(ctx).ifBlank { AiModelSlots.resolveTextModel(ctx) }
        if (model.isBlank()) {
            throw SplitPreviewException("ai_not_configured", "请先在敲敲记账中配置视觉模型")
        }

        val candidates = categories.filter { it.type == billType }
        val userPrompt = AiPromptBuilder.buildSplitImageUserPrompt(
            totalCents = totalCents,
            billType = billType,
            imageCount = images.size,
            candidates = candidates
        )

        val dataUrls = images.map { (base64, mime) ->
            "data:$mime;base64,$base64"
        }
        val requestJson = if (dataUrls.size == 1) {
            buildVisionChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = AIPrompts.IMAGE_SPLIT_PROMPT_DEFAULT,
                dataUrl = dataUrls.first(),
                userText = userPrompt,
                jsonObjectResponse = true,
                enableThinking = enableThinkingForVision(ctx),
            )
        } else {
            buildMultiImageVisionChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = AIPrompts.IMAGE_SPLIT_PROMPT_DEFAULT,
                dataUrls = dataUrls,
                userText = userPrompt,
                jsonObjectResponse = true,
                enableThinking = enableThinkingForVision(ctx),
            )
        }

        val content = try {
            kotlinx.coroutines.withTimeoutOrNull(AiServiceConfig.IMAGE_SPLIT_PREVIEW_TIMEOUT_MS) {
                val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
                    ctx = ctx,
                    apiKey = apiKey,
                    requestJson = requestJson,
                    logReasoning = enableThinkingForVision(ctx),
                    reasoningLogTag = AiServiceConfig.LOG_RECEIPT_VISION,
                )
                if (!streamed.completed && streamed.content.isBlank()) {
                    throw streamed.parseError ?: streamed.transportError
                        ?: IllegalStateException("图片识别流式回复未完整结束")
                }
                streamed.content.trim()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "splitImageItems failed: errType=${e.javaClass.simpleName}",
                "Split image failure detail=${detailedHttpError(e)}",
            )
            throw SplitPreviewException("split_ai_failed", "AI 识图拆分失败，请检查 AI 设置或改用清晰图片")
        }

        if (content == null) {
            Logger.d(ctx, AiServiceConfig.LOG_CATEGORY_CLASSIFY, "splitImageItems timeout after ${AiServiceConfig.IMAGE_SPLIT_PREVIEW_TIMEOUT_MS}ms")
            throw SplitPreviewException("ai_timeout", "AI 识图拆分超时，请重试或换一张清晰图片")
        }
        if (content.isBlank()) {
            throw SplitPreviewException("split_ai_failed", "AI 没有返回拆分结果，请重试")
        }

        val jsonText = extractFirstJsonObjectText(cleanJsonString(content))
        val root = runCatching { jsonText?.let { JSONObject(it) } }.getOrNull()
            ?: throw SplitPreviewException("split_ai_failed", "AI 返回的不是有效 JSON，请重试")
        val arr = root.optJSONArray("items")
            ?: throw SplitPreviewException("split_ai_failed", "AI 没有返回条目列表，请重试")

        val rawItems = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                val cat = obj.optString("category", "").trim().takeIf { it.isNotEmpty() }
                add(
                    AIService.ImageSplitRawItem(
                        name = name,
                        amountCents = obj.optAmountCents("amountCents"),
                        category = cat,
                    )
                )
            }
        }
        if (rawItems.isEmpty()) {
            throw SplitPreviewException("split_empty", "未能从图片识别出有效消费条目，请确认图片是否包含商品明细")
        }

        val normalizedAmounts = SplitAmounts.normalizeYuanAmounts(
            totalCents,
            rawItems.map { SplitAmounts.RawItem(it.name, it.amountCents) },
        )
        return rawItems.mapIndexed { index, item ->
            item.copy(amountCents = normalizedAmounts.getOrNull(index)?.amountCents ?: item.amountCents)
        }
    }

    private fun JSONObject.optAmountCents(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return when (val value = opt(key)) {
            is Number -> value.toLong()
            is String -> value.trim().toDoubleOrNull()?.let { Math.round(it) }
            else -> null
        }
    }

    // ── 多模态聊天 / 语音直发 ────────────────────────────────

    suspend fun generateGeneralChatReplyWithImages(
        ctx: Context,
        userInput: String,
        images: List<Pair<String, String>>,
        chatTurns: List<ChatTurn> = emptyList(),
        accountingCasualMode: Boolean = false,
        openConversationMode: Boolean = false,
        onDelta: ((String) -> Unit)? = null
    ): AIService.StreamResult {
        require(images.isNotEmpty()) { "images must not be empty" }
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[聊天附件] USER: ${userInput.take(2000)} attachments=${images.size}")

        val model = AiModelCapabilities.chatMultimodalModel(ctx)
        val hadPdfAttachment = userInput.contains(ChatAttachmentHelper.PDF_PAYLOAD_MARKER) ||
            images.any { ChatAttachmentHelper.isPdfMime(it.second) }
        val safeUserInput = userInput
            .replace(ChatAttachmentHelper.PDF_PAYLOAD_MARKER, "")
            .trim()
        val systemPrompt = when {
            openConversationMode -> buildOpenConversationSystemPrompt(ctx)
            accountingCasualMode -> buildAccountingCasualChatSystemPrompt(
                ctx = ctx,
                defaultCustomReplyStyleGuide = AiServiceConfig.DEFAULT_CUSTOM_REPLY_STYLE_GUIDE
            )
            else -> buildAssistantSystemPrompt(
                ctx = ctx,
                defaultCustomReplyStyleGuide = AiServiceConfig.DEFAULT_CUSTOM_REPLY_STYLE_GUIDE
            )
        }
        val cleanedUserInput = shortenForModel(safeUserInput, AiServiceConfig.MAX_ASSISTANT_INPUT_CHARS)
        // Keep the proven compatibility path: PDF pages are rasterized before
        // sending, because several OpenAI-compatible providers reject file parts.
        val apiAttachments = expandPdfAttachmentsForVisionApi(ctx, images)
        val mimes = apiAttachments.map { it.second }
        val userPrompt = cleanedUserInput.ifBlank {
            when {
                hadPdfAttachment ->
                    ctx.getString(R.string.chat_pdf_default_prompt)
                mimes.all { it.startsWith("image/") } && mimes.size == 1 ->
                    "用户发来一张图片，请结合图片内容自然回复。"
                mimes.all { it.startsWith("image/") } ->
                    "用户发来${mimes.size}张图片，请结合图片内容自然回复。"
                else ->
                    "用户发来${ChatAttachmentHelper.attachmentSummaryLabel(mimes)}，请结合附件内容自然回复。"
            }
        }

        // 按 MIME 选择 image_url / video_url / input_audio / file
        val attachments = apiAttachments.map { (base64, mime) ->
            MultimodalAttachmentPart(base64 = base64, mime = mime)
        }
        val requestJson = buildMultiTurnMultimodalChatRequest(
            model = model,
            temperature = if (openConversationMode) 0.8 else 0.7,
            systemPrompt = systemPrompt,
            historyTurns = chatTurns,
            attachments = attachments,
            userText = userPrompt,
            stream = true,
            enableThinking = enableThinkingForVision(ctx)
        )
        val adaptedRequest = adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
        val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
            ctx = ctx,
            apiKey = apiKey,
            requestJson = adaptedRequest,
            logReasoning = enableThinkingForVision(ctx),
            reasoningLogTag = AiServiceConfig.LOG_GENERAL_CHAT,
            onContentDelta = onDelta
        )
        val result = streamed.copy(content = streamed.content.trim())
        if (result.completed && result.content.isNotBlank()) {
            Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[聊天图片] AI: ${result.content.take(3000)}")
        }
        return result
    }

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
    ): AIService.StreamResult {
        if (!audioFile.exists() || audioFile.length() <= 44L) {
            throw IllegalArgumentException("音频文件无效")
        }
        if (audioFile.length() > AiServiceConfig.MAX_AUDIO_INLINE_BYTES) {
            throw IllegalArgumentException("音频文件过大（>${AiServiceConfig.MAX_AUDIO_INLINE_BYTES / 1024 / 1024}MB）")
        }
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[聊天语音] USER: [音频输入] file=${audioFile.name}, size=${audioFile.length()}")

        val model = AiModelSlots.resolveChatModel(ctx)
        val audioBase64 = encodeFileBase64(audioFile)
        val dataUrl = "data:audio/$audioFormat;base64,$audioBase64"
        val systemPrompt = if (openConversationMode) {
            buildOpenConversationSystemPrompt(ctx)
        } else {
            buildAssistantSystemPrompt(
                ctx = ctx,
                defaultCustomReplyStyleGuide = AiServiceConfig.DEFAULT_CUSTOM_REPLY_STYLE_GUIDE
            )
        }

        val requestJson = buildMultiTurnAudioChatRequest(
            model = model,
            temperature = if (openConversationMode) 0.8 else 0.7,
            systemPrompt = systemPrompt,
            historyTurns = chatTurns,
            audioBase64 = dataUrl,
            audioFormat = audioFormat,
            stream = true,
            enableThinking = false
        )
        val adaptedRequest = adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
        val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
            ctx = ctx,
            apiKey = apiKey,
            requestJson = adaptedRequest,
            logReasoning = false,
            reasoningLogTag = AiServiceConfig.LOG_GENERAL_CHAT,
            onContentDelta = onDelta
        )
        val result = streamed.copy(content = streamed.content.trim())
        if (result.completed && result.content.isNotBlank()) {
            Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[聊天语音] AI: ${result.content.take(3000)}")
        }
        return result
    }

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
    ): AIService.StreamResult {
        if (!videoFile.exists() || videoFile.length() == 0L) {
            throw IllegalArgumentException("视频文件无效")
        }
        val maxVideoBytes = AiServiceConfig.MAX_VIDEO_INLINE_BYTES
        if (videoFile.length() > maxVideoBytes) {
            throw IllegalArgumentException("视频文件过大（>${maxVideoBytes / 1024 / 1024}MB），请压缩或截取片段后发送")
        }
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[聊天视频] USER: [视频输入] file=${videoFile.name}, size=${videoFile.length()}")

        val model = AiModelSlots.resolveVisionModel(ctx).ifBlank { AiModelSlots.resolveChatModel(ctx) }
        val videoBase64 = encodeFileBase64(videoFile)
        val dataUrl = "data:$videoMime;base64,$videoBase64"
        val systemPrompt = if (openConversationMode) {
            buildOpenConversationSystemPrompt(ctx)
        } else {
            buildAssistantSystemPrompt(
                ctx = ctx,
                defaultCustomReplyStyleGuide = AiServiceConfig.DEFAULT_CUSTOM_REPLY_STYLE_GUIDE
            )
        }

        val requestJson = buildMultiTurnVideoChatRequest(
            model = model,
            temperature = if (openConversationMode) 0.8 else 0.7,
            systemPrompt = systemPrompt,
            historyTurns = chatTurns,
            videoDataUrl = dataUrl,
            userText = "用户发来一个视频，请结合视频内容自然回复。",
            stream = true,
            enableThinking = enableThinkingForVision(ctx)
        )
        val adaptedRequest = adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
        val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
            ctx = ctx,
            apiKey = apiKey,
            requestJson = adaptedRequest,
            logReasoning = enableThinkingForVision(ctx),
            reasoningLogTag = AiServiceConfig.LOG_GENERAL_CHAT,
            onContentDelta = onDelta
        )
        val result = streamed.copy(content = streamed.content.trim())
        if (result.completed && result.content.isNotBlank()) {
            Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[聊天视频] AI: ${result.content.take(3000)}")
        }
        return result
    }

    suspend fun probeDirectAudioInputSupport(ctx: Context, modelName: String? = null): Boolean {
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) return false
        val model = modelName?.takeIf { it.isNotBlank() }
            ?: AiModelSlots.resolveChatModel(ctx)
        return runCatching {
            val requestJson = buildAudioChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = null,
                leadText = "Reply with OK only.",
                audioBase64 = "data:audio/wav;base64,${buildProbeAudioBase64()}",
                audioFormat = "wav",
                enableThinking = false
            )
            val response = AiHttpTransport.getApi(ctx).chatRaw(
                "Bearer $apiKey",
                adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
            )
            response.choices.firstOrNull()?.message?.content != null
        }.getOrElse { false }
    }

    private fun expandPdfAttachmentsForVisionApi(
        ctx: Context,
        attachments: List<Pair<String, String>>,
        maxPdfPages: Int = ChatAttachmentHelper.MAX_PDF_PAGES
    ): List<Pair<String, String>> {
        val expanded = mutableListOf<Pair<String, String>>()
        for ((base64, mime) in attachments) {
            if (!mime.equals("application/pdf", ignoreCase = true)) {
                expanded.add(base64 to mime)
                continue
            }
            val temp = File.createTempFile("chat_pdf_", ".pdf", ctx.cacheDir)
            try {
                temp.writeBytes(Base64.decode(base64, Base64.NO_WRAP))
                val pages = ChatPdfRenderer.renderPagesToJpeg(temp, maxPdfPages)
                if (pages.isEmpty()) {
                    expanded.add(base64 to mime)
                } else {
                    pages.forEach { page ->
                        expanded.add(Base64.encodeToString(page, Base64.NO_WRAP) to "image/jpeg")
                    }
                }
            } catch (_: Exception) {
                expanded.add(base64 to mime)
            } finally {
                temp.delete()
            }
        }
        return expanded
    }

    private suspend fun loadActivePromptRules(ctx: Context): List<com.taostudio.tapaccounting.data.local.entity.AccountingRule> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.taostudio.tapaccounting.data.local.AppDatabase.getDatabase(ctx)
                .accountingRuleDao()
                .listEnabledForAiAccounting()
        }

    private fun findMatchedPromptRules(
        text: String,
        allRules: List<com.taostudio.tapaccounting.data.local.entity.AccountingRule>
    ): List<com.taostudio.tapaccounting.data.local.entity.AccountingRule> =
        com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.matchPromptRules(allRules, text)
}
