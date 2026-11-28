package com.taostudio.tapaccounting

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.taostudio.tapaccounting.data.local.AppDatabase
import com.taostudio.tapaccounting.data.local.entity.AccountingRule
import com.taostudio.tapaccounting.data.local.entity.Bill
import com.taostudio.tapaccounting.data.local.entity.Category
import com.taostudio.tapaccounting.logic.SplitAmounts
import com.taostudio.tapaccounting.logic.SplitPreviewException
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 文本记账 / 意图路由 / 分类 / 拆单 / 规则学习 / 文本聊天编排。
 *
 * 实现从 `AIService` 原样搬出；HTTP 在 [AiHttpTransport]，提示词在 [AiPromptBuilder]，
 * 响应后处理仍统一走 [AccountingResponsePostProcessor]（调用顺序不变）。
 */
internal object AiBillAnalysisService {

    private fun enableThinkingForAccounting(ctx: Context): Boolean =
        Prefs.isAiThinkingMultiBillEnabled(ctx)

    suspend fun analyzeAccounting(
        ctx: Context,
        userInput: String,
        onProgress: ((String) -> Unit)? = null,
        isFromChat: Boolean = false,
        chatTurns: List<ChatTurn> = emptyList()
    ): JSONObject? {
        val safeUserInput = shortenForModel(userInput, AiServiceConfig.MAX_ACCOUNTING_INPUT_CHARS)
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[记账] USER: ${safeUserInput.take(2000)}")
        Logger.d(ctx, "AIService", "Accounting analyze request: inputLen=${safeUserInput.length}, fromChat=$isFromChat")
        val apiKey = Prefs.getAiKey(ctx)
        val enableThinking = enableThinkingForAccounting(ctx)
        val model = if (isFromChat) {
            AiModelSlots.resolveChatModel(ctx).ifBlank { AiModelSlots.resolveTextModel(ctx) }
        } else {
            AiModelSlots.resolveTextModel(ctx)
        }
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        val promptContext = buildAccountingPromptContext(ctx)

        val promptRules = loadActivePromptRules(ctx)
        val matchedPromptRules = if (Prefs.isAiPromptCorrectionEnabled(ctx)) {
            findMatchedPromptRules(safeUserInput, promptRules)
        } else {
            emptyList()
        }

        val systemPrompt = buildAccountingSystemPrompt(
            ctx = ctx,
            promptContext = promptContext,
            isFromChat = isFromChat
        )
        val aiName = if (isFromChat) Prefs.getAiChatName(ctx).trim().ifBlank { "小记" } else ""
        val userPrompt = buildAccountingUserPrompt(
            userInput = safeUserInput,
            promptContext = promptContext,
            matchedPromptRules = matchedPromptRules,
            assetFeatureEnabled = promptContext.assetFeatureEnabled,
            isFromChat = isFromChat,
            aiName = aiName
        )

        return try {
            val requestJson = if (isFromChat && chatTurns.isNotEmpty()) {
                buildMultiTurnChatRequest(
                    model = model,
                    temperature = 0.3,
                    systemPrompt = systemPrompt,
                    historyTurns = chatTurns,
                    userText = userPrompt,
                    enableThinking = enableThinking
                )
            } else {
                buildTextChatRequest(
                    model = model,
                    temperature = 0.3,
                    systemPrompt = systemPrompt,
                    userText = userPrompt,
                    enableThinking = enableThinking
                )
            }
            onProgress?.invoke("正在拆分金额和备注...")
            val content = AiHttpTransport.requestAccountingContentStreamed(
                ctx = ctx,
                apiKey = apiKey,
                requestJson = requestJson,
                onProgress = onProgress,
                emitTextDelta = true,
                logReasoning = enableThinking,
                reasoningLogTag = AiServiceConfig.LOG_ACCOUNTING_MULTI
            )
            Logger.d(ctx, "AIService", "Accounting response received: len=${content.length}")
            Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[记账] AI: ${content.take(3000)}")

            val result = AccountingResponsePostProcessor.parseAnalyzeResult(content)

            result?.let { root ->
                AccountingResponsePostProcessor.enforceExpenseForReceiptSummaries(root, safeUserInput)
                AccountingResponsePostProcessor.normalizeAccountingWithLocalRules(ctx, root, promptContext, safeUserInput)
                if (collapseSingleTotalSplitBills(root, safeUserInput)) {
                    Logger.d(ctx, "AIService", "Collapsed split bills into one total bill (userInput had a single number)")
                }
                Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[记账] FINAL: ${root.toString().take(3000)}")
            }
            result
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "Accounting request failed: errType=${e.javaClass.simpleName}",
                "Accounting request failure detail=${detailedHttpError(e)}"
            )
            throw e
        }
    }

    suspend fun analyzeAccountingFromAudio(
        ctx: Context,
        audioFile: File,
        audioFormat: String = "wav",
        onProgress: ((String) -> Unit)? = null,
        chatTurns: List<ChatTurn> = emptyList()
    ): JSONObject? {
        if (!audioFile.exists() || audioFile.length() <= 44L) {
            throw IllegalArgumentException("音频文件无效")
        }
        if (audioFile.length() > AiServiceConfig.MAX_AUDIO_INLINE_BYTES) {
            throw IllegalArgumentException("音频文件过大（>${AiServiceConfig.MAX_AUDIO_INLINE_BYTES / 1024 / 1024}MB）")
        }
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        val model = AiModelSlots.resolveChatModel(ctx).ifBlank { AiModelSlots.resolveTextModel(ctx) }
        val promptContext = buildAccountingPromptContext(ctx)
        val systemPrompt = buildAccountingSystemPrompt(
            ctx = ctx,
            promptContext = promptContext,
            isFromChat = true
        )
        val userPrompt = buildAccountingUserPrompt(
            userInput = AiPromptBuilder.buildAudioAccountingUserPrompt(),
            promptContext = promptContext,
            matchedPromptRules = emptyList(),
            assetFeatureEnabled = promptContext.assetFeatureEnabled,
            isFromChat = true,
            aiName = Prefs.getAiChatName(ctx).trim().ifBlank { "小记" }
        )
        val audioBase64 = android.util.Base64.encodeToString(audioFile.readBytes(), android.util.Base64.NO_WRAP)
        val dataUrl = "data:audio/$audioFormat;base64,$audioBase64"
        val requestJson = buildMultiTurnAudioChatRequest(
            model = model,
            temperature = 0.2,
            systemPrompt = systemPrompt,
            historyTurns = chatTurns,
            audioBase64 = dataUrl,
            audioFormat = audioFormat,
            userText = userPrompt,
            stream = true,
            enableThinking = enableThinkingForAccounting(ctx)
        )
        onProgress?.invoke("正在听语音...")
        val content = AiHttpTransport.requestAccountingContentStreamed(
            ctx = ctx,
            apiKey = apiKey,
            requestJson = requestJson,
            onProgress = onProgress,
            emitTextDelta = true,
            logReasoning = enableThinkingForAccounting(ctx),
            reasoningLogTag = AiServiceConfig.LOG_ACCOUNTING_AUDIO_MULTI
        )
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[语音记账] AI: ${content.take(3000)}")
        val result = AccountingResponsePostProcessor.parseAnalyzeResult(content)
        result?.let { root ->
            if (!root.optBoolean("no_bill", false)) {
                AccountingResponsePostProcessor.normalizeAccountingWithLocalRules(ctx, root, promptContext, "语音输入")
                // 语音路径拿不到本地转写文本，单数字总价护栏无法在此生效，依赖 prompt 侧规则
            }
        }
        return result
    }

    /**
     * 聊天入口二分类。模型只判断当前输入是否是新增记账，具体账单字段交给
     * analyzeAccounting，普通对话交给聊天模型。
     */
    suspend fun classifyIntent(
        ctx: Context,
        userText: String,
        images: List<Pair<String, String>> = emptyList()
    ): String {
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) return "BOOKKEEPING"
        val model = AiModelSlots.resolveVisionModel(ctx).ifBlank { AiModelSlots.resolveTextModel(ctx) }
        if (model.isBlank()) return "BOOKKEEPING"

        val routerUserText = userText.trim().ifBlank {
            if (images.isNotEmpty()) "（用户未附带文字，请根据图片内容判断意图）" else ""
        }
        val requestJson = if (images.isEmpty()) {
            buildTextChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = AIPrompts.INTENT_ROUTER_PROMPT_DEFAULT,
                userText = routerUserText,
                jsonObjectResponse = true,
                enableThinking = false
            )
        } else {
            val attachments = images.map { (base64, mime) ->
                MultimodalAttachmentPart(base64 = base64, mime = mime)
            }
            buildMultimodalChatRequest(
                model = model,
                temperature = 0.1,
                systemPrompt = AIPrompts.INTENT_ROUTER_PROMPT_DEFAULT,
                attachments = attachments,
                userText = routerUserText,
                jsonObjectResponse = true,
                enableThinking = false
            )
        }

        return try {
            val content = AiHttpTransport.requestAccountingContentStreamed(
                ctx = ctx,
                apiKey = apiKey,
                requestJson = requestJson,
                onProgress = null,
                emitTextDelta = false,
                logReasoning = false,
                reasoningLogTag = if (images.isEmpty()) "IntentRouter" else "IntentRouterVision"
            )
            val cleaned = cleanJsonString(content)
            val jsonText = extractFirstJsonObjectText(cleaned)
            val json = runCatching { jsonText?.let { JSONObject(it) } }.getOrNull()
            val intent = json?.optString("intent", "BOOKKEEPING") ?: "BOOKKEEPING"
            Logger.d(
                ctx,
                "AIService",
                "classifyIntent: input=${routerUserText.take(50)} images=${images.size}, result=$intent"
            )
            normalizeChatIntent(intent)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.d(ctx, "AIService", "classifyIntent failed: ${e.message}, fallback to BOOKKEEPING")
            "BOOKKEEPING"
        }
    }

    /**
     * 轻量智能归类：只把“分类候选 + 用户备注”发给 AI，返回一个本地分类。
     *
     * 不传金额、时间、资产、商户；不调用整笔记账的 [analyzeAccounting]。
     * 备注为空、AI 未配置、超时、解析失败或返回值不在候选内，一律返回 null。
     */
    suspend fun classifyCategory(
        ctx: Context,
        note: String,
        billType: Int,
        categories: List<Category>
    ): Category? {
        val cleanNote = note.trim()
        if (cleanNote.isEmpty()) return null
        if (billType != Bill.TYPE_EXPENSE && billType != Bill.TYPE_INCOME) return null
        val candidates = categories.filter { it.type == billType }
        if (candidates.isEmpty()) return null

        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) return null
        val model = AiModelSlots.resolveTextModel(ctx)
        if (model.isBlank()) return null

        val userPrompt = AiPromptBuilder.buildCategoryClassifyUserPrompt(cleanNote, candidates, categories)
        val content = try {
            withTimeoutOrNull(AiServiceConfig.CATEGORY_CLASSIFY_TIMEOUT_MS) {
                val requestJson = buildTextChatRequest(
                    model = model,
                    temperature = 0.1,
                    systemPrompt = AIPrompts.CATEGORY_CLASSIFY_PROMPT_DEFAULT,
                    userText = userPrompt,
                    jsonObjectResponse = true,
                    enableThinking = false
                )
                val response = AiHttpTransport.getApi(ctx).chatRaw(
                    "Bearer $apiKey",
                    adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
                )
                response.choices.firstOrNull()?.message?.content?.trim().orEmpty()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "classifyCategory failed: errType=${e.javaClass.simpleName}",
                "Category classify failure detail=${detailedHttpError(e)}"
            )
            return null
        }
        if (content == null) {
            Logger.d(ctx, AiServiceConfig.LOG_CATEGORY_CLASSIFY, "classifyCategory timeout after ${AiServiceConfig.CATEGORY_CLASSIFY_TIMEOUT_MS}ms")
            return null
        }

        val jsonText = extractFirstJsonObjectText(cleanJsonString(content))
        val rawCategory = runCatching {
            jsonText?.let { JSONObject(it).optNullableString("category") }
        }.getOrNull()
            ?: content.trim().takeIf { it.isNotEmpty() && it.length <= 40 && !it.contains('\n') }
        val resolved = rawCategory?.let { resolveClassifiedCategory(it, categories, billType) }
        Logger.d(
            ctx,
            AiServiceConfig.LOG_CATEGORY_CLASSIFY,
            "classifyCategory: candidates=${candidates.size}, result=${resolved?.name ?: "none"}"
        )
        return resolved
    }

    /**
     * 批量轻量归类：同一种账单类型（支出/收入）只发一次请求。
     * 模型按序号返回结果，每条单独校验；某条缺失/非法只影响该条。
     */
    suspend fun classifyCategories(
        ctx: Context,
        notes: List<String>,
        billType: Int,
        categories: List<Category>
    ): List<Category?> {
        val cleanNotes = notes.map { it.trim() }
        if (cleanNotes.isEmpty()) return emptyList()
        if (cleanNotes.size == 1) {
            return listOf(classifyCategory(ctx, cleanNotes[0], billType, categories))
        }
        if (billType != Bill.TYPE_EXPENSE && billType != Bill.TYPE_INCOME) {
            return List(cleanNotes.size) { null }
        }
        val candidates = categories.filter { it.type == billType }
        if (candidates.isEmpty()) return List(cleanNotes.size) { null }

        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) return List(cleanNotes.size) { null }
        val model = AiModelSlots.resolveTextModel(ctx)
        if (model.isBlank()) return List(cleanNotes.size) { null }

        val userPrompt = AiPromptBuilder.buildCategoryClassifyBatchUserPrompt(cleanNotes, candidates, categories)
        val content = try {
            withTimeoutOrNull(AiServiceConfig.CATEGORY_CLASSIFY_BATCH_TIMEOUT_MS) {
                val requestJson = buildTextChatRequest(
                    model = model,
                    temperature = 0.1,
                    systemPrompt = AIPrompts.CATEGORY_CLASSIFY_BATCH_PROMPT_DEFAULT,
                    userText = userPrompt,
                    jsonObjectResponse = true,
                    enableThinking = false
                )
                val response = AiHttpTransport.getApi(ctx).chatRaw(
                    "Bearer $apiKey",
                    adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
                )
                response.choices.firstOrNull()?.message?.content?.trim().orEmpty()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "classifyCategories failed: errType=${e.javaClass.simpleName}",
                "Category classify batch failure detail=${detailedHttpError(e)}"
            )
            return List(cleanNotes.size) { null }
        }

        val result = MutableList<Category?>(cleanNotes.size) { null }
        if (content == null) {
            Logger.d(ctx, AiServiceConfig.LOG_CATEGORY_CLASSIFY, "classifyCategories timeout after ${AiServiceConfig.CATEGORY_CLASSIFY_BATCH_TIMEOUT_MS}ms")
            return result
        }

        val jsonText = extractFirstJsonObjectText(cleanJsonString(content))
        val root = runCatching { jsonText?.let { JSONObject(it) } }.getOrNull()
        val arr = root?.optJSONArray("results") ?: return result
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val index = obj.optInt("index", i + 1) - 1
            if (index !in result.indices) continue
            val raw = obj.optNullableString("category") ?: continue
            result[index] = resolveClassifiedCategory(raw, categories, billType)
        }
        Logger.d(
            ctx,
            AiServiceConfig.LOG_CATEGORY_CLASSIFY,
            "classifyCategories: notes=${cleanNotes.size}, resolved=${result.count { it != null }}"
        )
        return result
    }

    /**
     * 文字拆分记账：只把备注拆成条目 + 金额，不决定是否需要拆分。
     *
     * 金额单位固定为分；AI 没写金额的条目返回 null，由上层用付款差额推算。
     * 解析失败会抛出带明确错误码的 [SplitPreviewException]。
     */
    suspend fun splitNoteItems(
        ctx: Context,
        note: String,
        totalCents: Long,
        billType: Int,
    ): List<SplitAmounts.RawItem> {
        val cleanNote = note.trim()
        if (cleanNote.isEmpty()) {
            throw SplitPreviewException("split_empty", "备注为空，请先写「苹果30 雪梨40」")
        }
        if (billType != Bill.TYPE_EXPENSE && billType != Bill.TYPE_INCOME) {
            throw SplitPreviewException("split_unsupported_type", "转账/还款/退款不支持文字拆分")
        }
        if (totalCents <= 0L) {
            throw SplitPreviewException("invalid_total", "付款金额无效，无法拆分")
        }

        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) {
            throw SplitPreviewException("ai_not_configured", "请先在敲敲记账中配置 AI API Key")
        }
        val model = AiModelSlots.resolveTextModel(ctx)
        if (model.isBlank()) {
            throw SplitPreviewException("ai_not_configured", "请先在敲敲记账中配置文本模型")
        }

        val userPrompt = AiPromptBuilder.buildSplitNoteUserPrompt(cleanNote, totalCents, billType)

        val content = try {
            withTimeoutOrNull(AiServiceConfig.SPLIT_PREVIEW_TIMEOUT_MS) {
                val requestJson = buildTextChatRequest(
                    model = model,
                    temperature = 0.1,
                    systemPrompt = AIPrompts.SPLIT_BILL_PROMPT_DEFAULT,
                    userText = userPrompt,
                    jsonObjectResponse = true,
                    enableThinking = false,
                )
                val response = AiHttpTransport.getApi(ctx).chatRaw(
                    "Bearer $apiKey",
                    adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson),
                )
                response.choices.firstOrNull()?.message?.content?.trim().orEmpty()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "splitNoteItems failed: errType=${e.javaClass.simpleName}",
                "Split preview failure detail=${detailedHttpError(e)}",
            )
            throw SplitPreviewException("split_ai_failed", "AI 拆分失败，请检查 AI 设置或改备注")
        }
        if (content == null) {
            Logger.d(ctx, AiServiceConfig.LOG_CATEGORY_CLASSIFY, "splitNoteItems timeout after ${AiServiceConfig.SPLIT_PREVIEW_TIMEOUT_MS}ms")
            throw SplitPreviewException("ai_timeout", "AI 拆分超时，请重试或改备注")
        }
        if (content.isBlank()) {
            throw SplitPreviewException("split_ai_failed", "AI 没有返回拆分结果，请改备注")
        }

        val jsonText = extractFirstJsonObjectText(cleanJsonString(content))
        val root = runCatching { jsonText?.let { JSONObject(it) } }.getOrNull()
            ?: throw SplitPreviewException("split_ai_failed", "AI 返回的不是有效 JSON，请改备注")
        val arr = root.optJSONArray("items")
            ?: throw SplitPreviewException("split_ai_failed", "AI 没有返回条目列表，请改备注")

        val items = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val name = obj.optString("name", "").trim()
                if (name.isEmpty()) continue
                add(
                    SplitAmounts.RawItem(
                        name = name,
                        amountCents = obj.optAmountCents("amountCents"),
                    )
                )
            }
        }
        if (items.isEmpty()) {
            throw SplitPreviewException(
                "split_empty",
                "没从备注里拆出条目，请补充明细和金额",
            )
        }
        Logger.d(
            ctx,
            AiServiceConfig.LOG_CATEGORY_CLASSIFY,
            "splitNoteItems: items=${items.size}, withAmount=${items.count { it.amountCents != null }}",
        )
        return SplitAmounts.normalizeYuanAmounts(totalCents, items)
    }

    private fun JSONObject.optAmountCents(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return when (val value = opt(key)) {
            is Number -> value.toLong()
            is String -> value.trim().toDoubleOrNull()?.let { Math.round(it) }
            else -> null
        }
    }

    /**
     * AI 规则学习：批量从备注 + 已确认分类中提取可复用的备注关键词（每条 1 个或多个原子词）。
     *
     * 与输入 items 等长，无法提取或不符合规则返回空列表。
     * 本地短词（含并列短词）直接拆出，复杂整句合并为一次批量 AI 调用。
     */
    suspend fun suggestRuleKeywordsMulti(
        ctx: Context,
        items: List<AIService.RuleKeywordInput>,
    ): List<List<String>> {
        if (items.isEmpty()) return emptyList()

        // 预分配结果
        val results = MutableList<List<String>>(items.size) { emptyList() }
        val pendingAiIndices = mutableListOf<Int>()
        val pendingAiItems = mutableListOf<AIService.RuleKeywordInput>()

        items.forEachIndexed { index, item ->
            val cleanNote = item.note.trim()
            val cleanCategory = item.categoryName.trim()
            if (cleanNote.isEmpty() || cleanCategory.isEmpty()) return@forEachIndexed
            if (item.billType != Bill.TYPE_EXPENSE && item.billType != Bill.TYPE_INCOME) return@forEachIndexed

            val leafCategory = RuleKeywordPolicy.leafCategoryName(cleanCategory)
            if (leafCategory == "其他" || leafCategory == "差额调整") return@forEachIndexed

            val direct = RuleKeywordPolicy.directKeywordsFromNote(cleanNote)
            if (direct != null) {
                results[index] = direct
                    .filterNot { it.equals(leafCategory, ignoreCase = true) }
                    .take(5)
            } else {
                pendingAiIndices.add(index)
                pendingAiItems.add(item)
            }
        }

        if (pendingAiItems.isEmpty()) {
            return results
        }

        val apiKey = Prefs.getAiKey(ctx)
        val model = AiModelSlots.resolveTextModel(ctx)
        if (apiKey.isBlank() || model.isBlank()) {
            return results
        }

        val itemsArray = JSONArray()
        pendingAiItems.forEachIndexed { i, input ->
            itemsArray.put(
                JSONObject().apply {
                    put("index", i)
                    put("note", input.note.trim().replace('\n', ' ').replace('\r', ' '))
                    put("category", input.categoryName.trim())
                    put("billType", if (input.billType == Bill.TYPE_EXPENSE) "支出" else "收入")
                }
            )
        }

        val userPrompt = itemsArray.toString()
        val content = try {
            withTimeoutOrNull(AiServiceConfig.RULE_KEYWORD_TIMEOUT_MS) {
                val requestJson = buildTextChatRequest(
                    model = model,
                    temperature = 0.1,
                    systemPrompt = AIPrompts.BATCH_RULE_KEYWORD_PROMPT_DEFAULT,
                    userText = userPrompt,
                    jsonObjectResponse = true,
                    enableThinking = false
                )
                val response = AiHttpTransport.getApi(ctx).chatRaw(
                    "Bearer $apiKey",
                    adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
                )
                response.choices.firstOrNull()?.message?.content?.trim().orEmpty()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "suggestRuleKeywordsMulti failed: errType=${e.javaClass.simpleName}",
                "Batch rule keywords failure detail=${detailedHttpError(e)}"
            )
            null
        }

        if (!content.isNullOrBlank()) {
            val jsonText = extractFirstJsonObjectText(cleanJsonString(content))
            runCatching {
                if (jsonText != null) {
                    val root = JSONObject(jsonText)
                    val resArr = root.optJSONArray("results") ?: return@runCatching
                    for (i in 0 until resArr.length()) {
                        val obj = resArr.optJSONObject(i) ?: continue
                        val subIdx = obj.optInt("index", -1)
                        if (subIdx !in pendingAiIndices.indices) continue

                        // 新协议 keywords 数组优先；旧协议 keyword 字符串继续兼容。
                        val rawCandidates = mutableListOf<String?>()
                        val keywordArray = obj.optJSONArray("keywords")
                        if (keywordArray != null) {
                            for (k in 0 until keywordArray.length()) {
                                rawCandidates.add(keywordArray.optString(k, ""))
                            }
                        } else {
                            rawCandidates.add(obj.optNullableString("keyword"))
                        }

                        val origIdx = pendingAiIndices[subIdx]
                        val leaf = RuleKeywordPolicy.leafCategoryName(items[origIdx].categoryName)
                        results[origIdx] = RuleKeywordPolicy.sanitizeList(rawCandidates)
                            .filterNot { it.equals(leaf, ignoreCase = true) }
                    }
                }
            }
        }

        return results
    }

    /**
     * AI 规则学习：批量提取关键词，每条只取第一个，保持旧调用方签名与行为。
     */
    suspend fun suggestRuleKeywords(
        ctx: Context,
        items: List<AIService.RuleKeywordInput>,
    ): List<String> =
        suggestRuleKeywordsMulti(ctx, items).map { it.firstOrNull().orEmpty() }

    /**
     * AI 规则学习：从备注 + 已确认分类中提取一个 1-8 字的可复用备注关键词。
     *
     * 只返回关键词；空备注、空分类、非收支、AI 未配置、超时或泛词一律返回空串。
     * 备注本身就是短关键词（如“苹果”）时不发请求，直接返回，保证入账后的 toast 及时出现。
     */
    suspend fun suggestRuleKeyword(
        ctx: Context,
        note: String,
        categoryName: String,
        billType: Int,
    ): String {
        val cleanNote = note.trim()
        val cleanCategory = categoryName.trim()
        if (cleanNote.isEmpty() || cleanCategory.isEmpty()) return ""
        if (billType != Bill.TYPE_EXPENSE && billType != Bill.TYPE_INCOME) return ""
        val leafCategory = RuleKeywordPolicy.leafCategoryName(cleanCategory)
        if (leafCategory == "其他" || leafCategory == "差额调整") return ""

        RuleKeywordPolicy.directKeywordFromNote(cleanNote)?.let { direct ->
            if (!direct.equals(leafCategory, ignoreCase = true)) {
                return direct
            }
        }

        val batchResult = suggestRuleKeywords(
            ctx = ctx,
            items = listOf(AIService.RuleKeywordInput(cleanNote, cleanCategory, billType))
        )
        val keyword = batchResult.firstOrNull().orEmpty()
        Logger.d(
            ctx,
            "AIService",
            "suggestRuleKeyword: noteLen=${cleanNote.length}, category=$cleanCategory, result=${keyword.ifEmpty { "none" }}"
        )
        return keyword
    }

    /**
     * AI 生成自动记账规则：基于 Hook 原始事件报文，生成正则规则表单 JSON。
     */
    suspend fun generateAutoRule(
        ctx: Context,
        app: String,
        type: String,
        rawJson: String,
        userInstruction: String? = null,
        currentPattern: String? = null,
    ): JSONObject? {
        val cleanRaw = rawJson.trim()
        if (cleanRaw.isEmpty()) return null

        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isBlank()) return null
        val model = AiModelSlots.resolveTextModel(ctx)
        if (model.isBlank()) return null

        val userPrompt = AiPromptBuilder.buildAutoRuleUserPrompt(
            app = app,
            type = type,
            rawJson = cleanRaw,
            userInstruction = userInstruction,
            currentPattern = currentPattern
        )

        val content = try {
            withTimeoutOrNull(AiServiceConfig.AUTO_RULE_TIMEOUT_MS) {
                val requestJson = buildTextChatRequest(
                    model = model,
                    temperature = 0.1,
                    systemPrompt = AIPrompts.AUTOACCOUNTING_RULE_GENERATE_PROMPT,
                    userText = userPrompt,
                    jsonObjectResponse = false,
                    enableThinking = false,
                )
                val response = AiHttpTransport.getApi(ctx).chatRaw(
                    "Bearer $apiKey",
                    adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson),
                )
                response.choices.firstOrNull()?.message?.content?.trim().orEmpty()
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Logger.dPriv(
                ctx,
                "AIService",
                "generateAutoRule failed: errType=${e.javaClass.simpleName}",
                "Rule generate failure detail=${detailedHttpError(e)}",
            )
            return null
        }
        if (content.isNullOrBlank()) {
            Logger.d(ctx, "AIService", "generateAutoRule timeout after 45s")
            return null
        }

        val jsonText = extractFirstJsonObjectText(cleanJsonString(content))
        return runCatching { jsonText?.let { JSONObject(it) } }.getOrNull()
    }

    suspend fun simpleChat(ctx: Context, prompt: String): String {
        val apiKey = Prefs.getAiKey(ctx)
        val model = AiModelSlots.resolveTextModel(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        val request = ChatRequest(
            model = model,
            messages = listOf(MessageUnion.Text(Message("user", prompt))),
            response_format = null
        )
        val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
            ctx = ctx,
            apiKey = apiKey,
            requestJson = AiHttpTransport.buildRawRequest(request),
            logReasoning = true,
            reasoningLogTag = AiServiceConfig.LOG_SIMPLE_CHAT
        )
        if (!streamed.completed) {
            // P1-25: 有 partial 内容时优先使用，避免直接丢弃
            if (streamed.content.isBlank()) {
                throw streamed.parseError ?: streamed.transportError ?: IllegalStateException("简单聊天流式回复未完整结束")
            }
            Logger.d(ctx, "AIService", "Stream incomplete but has content (${streamed.content.length} chars), using partial result")
        }
        return streamed.content
    }

    suspend fun generateAccountingAssistantReply(
        ctx: Context,
        userInput: String,
        billSummary: String = "",
        extractorReplyHint: String = "",
        chatTurns: List<ChatTurn> = emptyList()
    ): String {
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[助手] USER: ${userInput.take(2000)}")

        val model = AiModelSlots.resolveChatModel(ctx)
        val safeUserInput = shortenForModel(userInput, AiServiceConfig.MAX_ASSISTANT_INPUT_CHARS)
        val safeBillSummary = shortenForModel(billSummary, AiServiceConfig.MAX_ASSISTANT_SUMMARY_CHARS)
        val safeReplyHint = shortenForModel(extractorReplyHint, AiServiceConfig.MAX_ASSISTANT_INPUT_CHARS, preserveTail = false)
        val systemPrompt = buildAssistantSystemPrompt(
            ctx = ctx,
            defaultCustomReplyStyleGuide = AiServiceConfig.DEFAULT_CUSTOM_REPLY_STYLE_GUIDE
        )
        val userPrompt = buildAccountingAssistantUserPrompt(
            userInput = safeUserInput,
            billSummary = safeBillSummary,
            extractorReplyHint = safeReplyHint
        )

        val requestJson = buildMultiTurnChatRequest(
            model = model,
            temperature = 0.7,
            systemPrompt = systemPrompt,
            historyTurns = chatTurns,
            userText = userPrompt,
            stream = true,
            enableThinking = false
        )
        val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
            ctx = ctx,
            apiKey = apiKey,
            requestJson = requestJson,
            logReasoning = false,
            reasoningLogTag = AiServiceConfig.LOG_ACCOUNTING_ASSISTANT
        )
        val reply = if (streamed.completed) streamed.content.trim() else ""
        if (reply.isNotBlank()) Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[助手] AI: ${reply.take(3000)}")
        return reply
    }

    suspend fun generateGeneralChatReply(
        ctx: Context,
        userInput: String,
        chatTurns: List<ChatTurn> = emptyList(),
        replyGuideHint: String = "",
        accountingCasualMode: Boolean = false,
        openConversationMode: Boolean = false,
        onDelta: ((String) -> Unit)? = null
    ): AIService.StreamResult {
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[聊天] USER: ${userInput.take(2000)}")

        val model = AiModelSlots.resolveChatModel(ctx)
        val safeUserInput = shortenForModel(userInput, AiServiceConfig.MAX_ASSISTANT_INPUT_CHARS)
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
        val safeReplyGuideHint = shortenForModel(replyGuideHint, 400, preserveTail = false)
        val userPrompt = buildString {
            append(safeUserInput)
            if (safeReplyGuideHint.isNotBlank()) {
                append("\n\n补充参考（仅供你组织回复语气，不要逐字复述）：")
                append(safeReplyGuideHint)
            }
        }
        val requestJson = buildMultiTurnChatRequest(
            model = model,
            temperature = if (openConversationMode) 0.8 else 0.7,
            systemPrompt = systemPrompt,
            historyTurns = chatTurns,
            userText = userPrompt,
            stream = true,
            enableThinking = false
        )
        val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
            ctx = ctx,
            apiKey = apiKey,
            requestJson = requestJson,
            logReasoning = false,
            reasoningLogTag = AiServiceConfig.LOG_GENERAL_CHAT,
            onContentDelta = onDelta
        )
        val result = streamed.copy(content = streamed.content.trim())
        if (result.completed && result.content.isNotBlank()) {
            Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[聊天] AI: ${result.content.take(3000)}")
        }
        return result
    }

    suspend fun streamAccountingAssistantReply(
        ctx: Context,
        userInput: String,
        billSummary: String = "",
        extractorReplyHint: String = "",
        chatTurns: List<ChatTurn> = emptyList(),
        onDelta: (String) -> Unit
    ): Boolean {
        val apiKey = Prefs.getAiKey(ctx)
        if (apiKey.isEmpty()) throw IllegalArgumentException("请先在设置中配置 API Key")
        Logger.d(ctx, AiServiceConfig.LOG_AI_IO, "[助手流] USER: ${userInput.take(2000)}")

        val model = AiModelSlots.resolveChatModel(ctx)
        val safeUserInput = shortenForModel(userInput, AiServiceConfig.MAX_ASSISTANT_INPUT_CHARS)
        val safeBillSummary = shortenForModel(billSummary, AiServiceConfig.MAX_ASSISTANT_SUMMARY_CHARS)
        val safeReplyHint = shortenForModel(extractorReplyHint, AiServiceConfig.MAX_ASSISTANT_INPUT_CHARS, preserveTail = false)
        val systemPrompt = buildAssistantSystemPrompt(
            ctx = ctx,
            defaultCustomReplyStyleGuide = AiServiceConfig.DEFAULT_CUSTOM_REPLY_STYLE_GUIDE
        )
        val userPrompt = buildAccountingAssistantUserPrompt(
            userInput = safeUserInput,
            billSummary = safeBillSummary,
            extractorReplyHint = safeReplyHint
        )

        val requestJson = buildMultiTurnChatRequest(
            model = model,
            temperature = 0.7,
            systemPrompt = systemPrompt,
            historyTurns = chatTurns,
            userText = userPrompt,
            stream = true,
            enableThinking = false
        )

        return try {
            val streamed = AiHttpTransport.requestChatContentStreamedWithReasoning(
                ctx = ctx,
                apiKey = apiKey,
                requestJson = requestJson,
                logReasoning = false,
                reasoningLogTag = AiServiceConfig.LOG_ACCOUNTING_ASSISTANT,
                onContentDelta = onDelta
            )
            streamed.completed
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            false
        }
    }

    private suspend fun loadActivePromptRules(ctx: Context): List<AccountingRule> = withContext(Dispatchers.IO) {
        AppDatabase.getDatabase(ctx).accountingRuleDao().listEnabledForAiAccounting()
    }

    private fun findMatchedPromptRules(text: String, allRules: List<AccountingRule>): List<AccountingRule> =
        com.taostudio.tapaccounting.capture.rules.AccountingRuleEngine.matchPromptRules(allRules, text)
}
