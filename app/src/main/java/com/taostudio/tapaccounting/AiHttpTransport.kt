package com.taostudio.tapaccounting

import android.content.Context
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import java.util.concurrent.TimeUnit

/**
 * `AIService` 的 HTTP 传输层：OkHttp/Retrofit 客户端、鉴权头、
 * 非流式 / SSE 流式请求、模型列表探测与错误归类。
 *
 * 拆分前这些实现全部内联在 `AIService` 中；这里只做物理搬移，
 * 请求体、请求头、超时、重试与 fallback 顺序保持逐字一致。
 */
internal object AiHttpTransport {

    const val TAG = "AIService"

    private val sharedClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(AiServiceConfig.API_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(AiServiceConfig.API_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(AiServiceConfig.API_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .addInterceptor { chain ->
                val request = chain.request()
                if (isOpencodeHost(request.url.toString())) {
                    val builder = request.newBuilder().header("User-Agent", AI_USER_AGENT)
                    opencodeSessionId?.takeIf { it.isNotBlank() }?.let {
                        builder.header("x-opencode-session", it)
                    }
                    chain.proceed(builder.build())
                } else {
                    chain.proceed(request)
                }
            }
            .build()
    }

    private val speechClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(AiServiceConfig.SPEECH_CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(AiServiceConfig.SPEECH_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .writeTimeout(AiServiceConfig.SPEECH_WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .connectionPool(ConnectionPool(2, 5, TimeUnit.MINUTES))
            .build()
    }

    @Volatile
    private var cachedApi: Pair<String, SiliconFlowApi>? = null

    @Volatile
    private var cachedSpeechApi: Pair<String, SiliconFlowApi>? = null

    @Volatile
    private var opencodeSessionId: String? = null

    fun getApi(ctx: Context): SiliconFlowApi {
        opencodeSessionId = Prefs.getOrCreateAiOpencodeSessionId(ctx)
        val baseUrl = normalizeBaseUrl(Prefs.getAiUrl(ctx))
        cachedApi?.let { (url, api) -> if (url == baseUrl) return api }
        val api = Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(sharedClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(SiliconFlowApi::class.java)
        cachedApi = baseUrl to api
        return api
    }

    fun getSpeechApi(ctx: Context): SiliconFlowApi {
        opencodeSessionId = Prefs.getOrCreateAiOpencodeSessionId(ctx)
        val baseUrl = normalizeBaseUrl(Prefs.getAiUrl(ctx))
        cachedSpeechApi?.let { (url, api) -> if (url == baseUrl) return api }
        val api = Retrofit.Builder()
            .baseUrl(baseUrl)
            .client(speechClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
            .create(SiliconFlowApi::class.java)
        cachedSpeechApi = baseUrl to api
        return api
    }

    suspend fun fetchModels(ctx: Context, apiKey: String): List<String> =
        fetchModelsWithDetails(
            Prefs.getAiUrl(ctx),
            apiKey,
            opencodeSessionId = Prefs.getOrCreateAiOpencodeSessionId(ctx)
        )

    suspend fun fetchModelsForProvider(
        ctx: Context,
        preset: AiProviderPreset,
        apiKey: String
    ): List<String> {
        val sessionId = Prefs.getOrCreateAiOpencodeSessionId(ctx)
        return runCatching {
            fetchModelsWithDetails(preset.baseUrl, apiKey, sessionId)
                .takeIf { it.isNotEmpty() }
                ?: throw IllegalStateException("模型列表为空")
        }.getOrElse { modelListError ->
            val detail = modelListError.message.orEmpty()
            if (detail.contains("401") || detail.contains("403")) throw modelListError
            verifyProviderConnection(preset, apiKey, sessionId)
            listOf(
                preset.defaultTextModel,
                preset.defaultVisionModel,
                preset.defaultSpeechModel
            ).filter { it.isNotBlank() }.distinct()
        }
    }

    private suspend fun verifyProviderConnection(
        preset: AiProviderPreset,
        apiKey: String,
        opencodeSessionId: String? = null
    ) = withContext(Dispatchers.IO) {
        val requestJson = buildTextChatRequest(
            model = preset.defaultTextModel,
            temperature = 0.1,
            userText = "Reply with OK only.",
            enableThinking = false
        ).let {
            adaptChatRequestForProvider(preset.id, it)
        }
        val requestBuilder = Request.Builder()
            .url(buildChatCompletionsUrl(preset.baseUrl))
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Content-Type", "application/json")
        opencodeExtraHeaders(preset.baseUrl, opencodeSessionId).forEach { (name, value) ->
            requestBuilder.addHeader(name, value)
        }
        val request = requestBuilder
            .post(requestJson.toString().toRequestBody("application/json".toMediaTypeOrNull()))
            .build()
        OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
            .newCall(request)
            .execute()
            .use { response ->
                if (!response.isSuccessful) {
                    throw IllegalStateException("HTTP ${response.code}: ${response.message}")
                }
            }
    }

    suspend fun fetchModelsWithDetails(
        url: String,
        apiKey: String,
        opencodeSessionId: String? = null
    ): List<String> = withContext(Dispatchers.IO) {
        var baseUrl = url
        if (baseUrl.isEmpty()) baseUrl = "https://api.siliconflow.cn/"
        if (!baseUrl.endsWith("/")) baseUrl += "/"
        val client = OkHttpClient.Builder()
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .build()
        val requestBuilder = Request.Builder()
            .url(buildModelsUrl(baseUrl))
            .addHeader("Authorization", "Bearer $apiKey")
            .addHeader("Accept", "application/json")
        opencodeExtraHeaders(baseUrl, opencodeSessionId).forEach { (name, value) ->
            requestBuilder.addHeader(name, value)
        }
        val rawRequest = requestBuilder.get().build()

        val bodyText = client.newCall(rawRequest).execute().use { rawResponse ->
            if (!rawResponse.isSuccessful) {
                throw IllegalStateException("HTTP ${rawResponse.code}: ${rawResponse.message}")
            }
            rawResponse.body?.string().orEmpty()
        }
        runCatching { parseModelIds(bodyText) }
            .getOrElse { throw IllegalStateException("模型列表解析失败", it) }
    }

    /** 模型列表接口地址：与拆分前的字符串拼接完全一致。 */
    internal fun buildModelsUrl(url: String): String = normalizeBaseUrl(url) + "v1/models"

    /** 聊天补全接口地址：与拆分前的字符串拼接完全一致。 */
    internal fun buildChatCompletionsUrl(url: String): String =
        normalizeBaseUrl(url) + "v1/chat/completions"

    /** 解析 `{data:[{id:...}]}`，忽略缺 id 的条目并按字典序排序。 */
    internal fun parseModelIds(bodyText: String): List<String> {
        val root = JSONObject(bodyText)
        val data = root.optJSONArray("data") ?: JSONArray()
        return buildList {
            for (i in 0 until data.length()) {
                val item = data.optJSONObject(i) ?: continue
                val id = item.optString("id").trim()
                if (id.isNotEmpty()) add(id)
            }
        }.sorted()
    }

    suspend fun requestChatContentStreamedWithReasoning(
        ctx: Context,
        apiKey: String,
        requestJson: JsonObject,
        logReasoning: Boolean = false,
        reasoningLogTag: String = TAG,
        onContentDelta: ((String) -> Unit)? = null,
        onProgressChars: ((Int) -> Unit)? = null
    ): AIService.StreamResult {
        val streamReq = requestJson.deepCopy()
            .apply { addProperty("stream", true) }
            .let { adaptChatRequestForProvider(Prefs.getAiProvider(ctx), it) }
        val contentBuilder = StringBuilder()
        val reasoningBuilder = StringBuilder()
        var lastProgressLen = 0
        var deltaLogCount = 0
        var sawDone = false
        var parseError: Exception? = null
        var transportError: Exception? = null
        try {
            val body = getApi(ctx).chatStreamRaw("Bearer $apiKey", streamReq)
            body.use { responseBody ->
                val source = responseBody.source()
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val payload = line.removePrefix("data:").trim()
                    if (payload == "[DONE]") {
                        sawDone = true
                        break
                    }
                    try {
                        val root = JSONObject(payload)
                        root.optJSONObject("usage")?.let { usage ->
                            logPromptCacheUsage(ctx, reasoningLogTag, usage)
                        }
                        val deltaObj = root.optJSONArray("choices")
                            ?.optJSONObject(0)
                            ?.optJSONObject("delta")
                        val contentDelta = jsonOptStringOrEmpty(deltaObj, "content")
                        val reasoningDelta = extractReasoningDelta(deltaObj)
                        if (reasoningDelta.isNotEmpty()) {
                            reasoningBuilder.append(reasoningDelta)
                            if (logReasoning) {
                                Logger.d(ctx, reasoningLogTag, "reasoning delta received: len=${reasoningDelta.length}")
                            }
                        }
                        if (contentDelta.isNotEmpty()) {
                            contentBuilder.append(contentDelta)
                            // 分片可达上百次，逐片写日志会刷屏：每 20 片留一条进度即可。
                            if (deltaLogCount++ % 20 == 0) {
                                Logger.d(ctx, TAG, "SSE delta: len=${contentDelta.length}, total=${contentBuilder.length}")
                            }
                            onContentDelta?.invoke(contentDelta)
                            val currentLen = contentBuilder.length
                            if (onProgressChars != null && currentLen - lastProgressLen >= 120) {
                                lastProgressLen = currentLen
                                onProgressChars.invoke(currentLen)
                            }
                        }
                    } catch (e: Exception) {
                        parseError = e
                        break
                    }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            transportError = e
        }
        if (logReasoning && reasoningBuilder.isNotBlank()) {
            Logger.d(ctx, reasoningLogTag, "reasoning full received: len=${reasoningBuilder.length}")
        }
        return AIService.StreamResult(
            content = stripAccidentalNullPrefix(contentBuilder.toString()),
            reasoning = reasoningBuilder.toString(),
            completed = sawDone && parseError == null && transportError == null,
            sawDone = sawDone,
            parseError = parseError,
            transportError = transportError
        )
    }

    /**
     * Android JSONObject.optString returns the literal "null" when the JSON value is null.
     * DeepSeek reasoning streams often emit many content=null chunks before real text arrives.
     */
    private fun jsonOptStringOrEmpty(obj: JSONObject?, key: String): String {
        if (obj == null || obj.isNull(key)) return ""
        val value = obj.optString(key, "")
        return if (value.equals("null", ignoreCase = true)) "" else value
    }

    internal fun stripAccidentalNullPrefix(raw: String): String {
        var text = raw
        while (text.startsWith("null", ignoreCase = true)) {
            text = text.substring(4)
        }
        return text
    }

    private fun logPromptCacheUsage(ctx: Context, requestTag: String, usage: JSONObject) {
        val hit = usage.optLong("prompt_cache_hit_tokens", -1)
        val miss = usage.optLong("prompt_cache_miss_tokens", -1)
        val promptTokens = usage.optLong("prompt_tokens", -1)
        val cachedTokens = usage.optLong("cached_tokens", -1).takeIf { it >= 0 }
            ?: usage.optJSONObject("prompt_tokens_details")
                ?.optLong("cached_tokens", -1)
            ?: -1
        if (hit >= 0 || miss >= 0 || cachedTokens >= 0) {
            Logger.d(
                ctx,
                AiServiceConfig.LOG_AI_CACHE,
                "tag=$requestTag, prompt_cache_hit=$hit, prompt_cache_miss=$miss, prompt_tokens=$promptTokens, cached_tokens=$cachedTokens"
            )
        }
    }

    private fun extractReasoningDelta(deltaObj: JSONObject?): String {
        if (deltaObj == null) return ""
        val candidates = listOf(
            jsonOptStringOrEmpty(deltaObj, "reasoning_content"),
            jsonOptStringOrEmpty(deltaObj, "reasoning"),
            jsonOptStringOrEmpty(deltaObj, "thinking")
        )
        return candidates.firstOrNull { it.isNotBlank() }.orEmpty()
    }

    suspend fun requestAccountingContentStreamed(
        ctx: Context,
        apiKey: String,
        requestJson: JsonObject,
        onProgress: ((String) -> Unit)?,
        emitTextDelta: Boolean = false,
        logReasoning: Boolean = false,
        reasoningLogTag: String = TAG
    ): String {
        val streamed = requestChatContentStreamedWithReasoning(
            ctx = ctx,
            apiKey = apiKey,
            requestJson = requestJson,
            logReasoning = logReasoning,
            reasoningLogTag = reasoningLogTag,
            onContentDelta = if (emitTextDelta) { delta -> onProgress?.invoke("AI_STREAM_TEXT::$delta") } else null,
            onProgressChars = if (emitTextDelta) null else { currentLen -> onProgress?.invoke("正在整理账单...（已接收 $currentLen 字）") }
        )
        if (streamed.completed) {
            return streamed.content
        }
        // 流式未完成但已收到部分内容，直接使用（不 fallback 到非流式）
        if (streamed.content.isNotBlank()) {
            Logger.d(ctx, TAG, "Stream incomplete but has content (${streamed.content.length} chars), using partial result")
            return streamed.content
        }
        // 完全没有内容，才 fallback 到非流式
        Logger.d(ctx, TAG, "Stream empty, fallback raw request, err=${streamed.transportError?.javaClass?.simpleName}")
        val response = getApi(ctx).chatRaw(
            "Bearer $apiKey",
            adaptChatRequestForProvider(Prefs.getAiProvider(ctx), requestJson)
        )
        return response.choices.firstOrNull()?.message?.content
            ?: throw IllegalStateException("API returned empty choices in fallback path")
    }

    fun buildRawRequest(request: ChatRequest): JsonObject {
        val gson = GsonBuilder()
            .registerTypeAdapter(MessageUnion::class.java, MessageUnionSerializer())
            .create()
        return gson.fromJson(gson.toJson(request), JsonObject::class.java)
    }
}
