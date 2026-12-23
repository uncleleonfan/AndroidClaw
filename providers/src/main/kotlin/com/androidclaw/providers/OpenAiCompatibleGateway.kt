package com.androidclaw.providers

import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogLevel
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.ModelCallException
import com.androidclaw.agent.core.model.ModelCapability
import com.androidclaw.agent.core.model.ModelConfig
import com.androidclaw.agent.core.model.ModelProviderKind
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelRole
import com.androidclaw.agent.core.model.ModelUnavailableReason
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.ChatRequest
import com.androidclaw.agent.core.port.ModelStreamEvent
import com.androidclaw.agent.core.port.ModelConfigStore
import com.androidclaw.agent.core.port.PromptMessage
import com.androidclaw.agent.core.port.PromptRole
import com.androidclaw.agent.core.port.TextCompletionRequest
import com.androidclaw.agent.core.port.TextCompletionResult
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer

/**
 * OpenAI Chat Completions 兼容网关，覆盖豆包（火山方舟）/ DeepSeek 与通用兼容服务。
 * 密钥仅在构造请求头时从 ModelConfigStore 读取，不进入日志与异常信息。
 */
class OpenAiCompatibleGateway(
    private val configStore: ModelConfigStore,
    private val client: OkHttpClient = defaultClient(),
    private val json: Json = Json { ignoreUnknownKeys = true; isLenient = true },
) : ChatModelGateway {

    override suspend fun resolveReadiness(override: ModelRef?): ModelReadiness {
        val config = configStore.getConfig()
        return readinessOf(config, override)
    }

    override fun streamChat(modelRef: ModelRef?, request: ChatRequest): Flow<ModelStreamEvent> = channelFlow {
        val config = configStore.getConfig() ?: throw ModelCallException(GenerationErrorCode.CONFIG_MISSING)
        val modelId = resolveChatModelId(config, modelRef)
        val payload = buildChatPayload(config, modelId, request, stream = true)
        ProviderLog.i(
            "streamChat start: POST ${endpointOf(config)}, model=$modelId, stream=true, " +
                "messages=${request.messages.size}, maxTokens=${request.maxOutputTokens ?: config.maxOutputTokens}",
        )
        ProviderLog.i("streamChat request payload: ${ProviderLog.preview(payload.toString())}")
        OperationLog.model(
            title = "模型请求 · 流式对话",
            detail = buildString {
                appendLine("model=$modelId, messages=${request.messages.size}, maxTokens=${request.maxOutputTokens ?: config.maxOutputTokens}")
                request.messages.lastOrNull()?.let { message ->
                    appendLine("最后一条消息（${message.role}，${message.content.length} 字）：")
                    append(message.content)
                }
            },
        )
        val call = client.newCall(buildRequest(config, payload, stream = true))
        val responseStarted = AtomicBoolean(false)
        val streamedText = StringBuilder()
        val streamedReasoning = StringBuilder()
        var completedEvent: ModelStreamEvent.Completed? = null
        var usageEvent: ModelStreamEvent.Usage? = null
        val emit: suspend (ModelStreamEvent) -> Unit = { event ->
            when (event) {
                is ModelStreamEvent.TextDelta -> streamedText.append(event.text)
                is ModelStreamEvent.ReasoningDelta -> streamedReasoning.append(event.text)
                is ModelStreamEvent.Completed -> completedEvent = event
                is ModelStreamEvent.Usage -> usageEvent = event
                is ModelStreamEvent.Started -> Unit
            }
            send(event)
        }

        val response = call.awaitResponse()
        responseStarted.set(true)

        val job = currentCoroutineContext()[Job]
        val cancelHandle = job?.invokeOnCompletion { cause ->
            if (cause != null) call.cancel()
        }
        try {
            response.use { resp ->
                ProviderLog.i(
                    "streamChat response: status=${resp.code} ${resp.message}, " +
                        "contentType=${resp.header("Content-Type")}, " +
                        "requestId=${resp.header("x-request-id") ?: resp.header("x-trace-id") ?: resp.header("x-tt-logid")}",
                )
                if (!resp.isSuccessful) {
                    val body = runCatching { resp.peekBody(MAX_ERROR_BODY_BYTES).string() }.getOrNull()
                    ProviderLog.w("streamChat HTTP error: status=${resp.code}, body=${ProviderLog.preview(body)}")
                    throw ProviderErrors.fromHttp(resp.code, body)
                }
                val contentType = resp.header("Content-Type").orEmpty().lowercase()
                val body = resp.body ?: throw ModelCallException(
                    code = GenerationErrorCode.INVALID_RESPONSE,
                    retryable = true,
                    sanitizedMessage = "Empty response body",
                )
                val providerRequestId = resp.header("x-request-id")
                    ?: resp.header("x-trace-id")
                    ?: resp.header("x-tt-logid")
                ProviderLog.i("streamChat Started event: providerRequestId=$providerRequestId, model=$modelId")
                emit(ModelStreamEvent.Started(providerRequestId, modelId))
                when {
                    contentType.contains("text/event-stream") || contentType.contains("ndjson") -> {
                        ProviderLog.i("streamChat response mode: SSE/NDJSON")
                        SseStreamParser(json) { event -> emit(event) }.parse(body.source())
                    }
                    contentType.contains("json") || looksLikeJsonObject(body) -> {
                        ProviderLog.i("streamChat response mode: JSON (non-stream fallback)")
                        val text = body.string()
                        val events = parseNonStreamCompletion(json, text)
                        ProviderLog.i("streamChat parsed events: ${events.size}")
                        events.forEach { event -> emit(event) }
                    }
                    else -> {
                        // 某些网关不设置 Content-Type，直接输出 SSE 文本
                        ProviderLog.i("streamChat response mode: unknown, treating as SSE")
                        val text = body.string()
                        SseStreamParser(json) { event -> emit(event) }.parse(Buffer().writeUtf8(text))
                    }
                }
                OperationLog.model(
                    title = "模型返回 · 流式对话（${completedEvent?.finishReason?.name ?: "未知结束"}）",
                    level = OperationLogLevel.SUCCESS,
                    detail = buildString {
                        appendLine("model=$modelId, requestId=${providerRequestId ?: "-"}")
                        val text = streamedText.toString()
                        if (text.isNotBlank()) {
                            appendLine("[正文 ${text.length} 字]")
                            appendLine(text)
                        }
                        val reasoning = streamedReasoning.toString()
                        if (reasoning.isNotBlank()) {
                            appendLine("[推理 ${reasoning.length} 字]")
                            appendLine(reasoning)
                        }
                        usageEvent?.let { event ->
                            val usage = event.usage
                            appendLine("usage: prompt=${usage.promptTokens}, completion=${usage.completionTokens}, cached=${usage.cachedTokens}")
                        }
                    },
                )
            }
        } catch (ce: CancellationException) {
            ProviderLog.i("streamChat cancelled")
            OperationLog.model("模型请求已取消 · 流式对话", level = OperationLogLevel.WARN)
            call.cancel()
            throw ce
        } catch (e: ModelCallException) {
            ProviderLog.w("streamChat model error: code=${e.code}, httpStatus=${e.httpStatus}, providerCode=${e.providerCode}, message=${ProviderLog.preview(e.sanitizedMessage)}")
            OperationLog.model(
                title = "模型返回失败 · 流式对话（${e.code}）",
                level = OperationLogLevel.ERROR,
                detail = listOfNotNull(
                    "httpStatus=${e.httpStatus}",
                    "providerCode=${e.providerCode}",
                    e.sanitizedMessage,
                ).joinToString(", "),
            )
            throw e
        } catch (t: Throwable) {
            currentCoroutineContext().ensureActive()
            if (t is IOException) {
                ProviderLog.w("streamChat network error: ${ProviderLog.preview(t.message ?: t.javaClass.simpleName)}")
                OperationLog.model(
                    title = "模型返回失败 · 流式对话（网络错误）",
                    level = OperationLogLevel.ERROR,
                    detail = t.message ?: t.javaClass.simpleName,
                )
                throw ProviderErrors.fromNetwork(t, duringStream = responseStarted.get())
            }
            ProviderLog.w("streamChat unexpected error: ${t.javaClass.simpleName}: ${ProviderLog.preview(t.message)}")
            OperationLog.model(
                title = "模型返回失败 · 流式对话（未知错误）",
                level = OperationLogLevel.ERROR,
                detail = "${t.javaClass.simpleName}: ${t.message}",
            )
            throw ModelCallException(
                code = GenerationErrorCode.UNKNOWN,
                retryable = true,
                sanitizedMessage = ProviderErrors.sanitize(t.message ?: t.javaClass.simpleName),
            )
        } finally {
            cancelHandle?.dispose()
            call.cancel()
        }
    }.flowOn(Dispatchers.IO)

    override suspend fun completeText(role: ModelRole, request: TextCompletionRequest): TextCompletionResult =
        withContext(Dispatchers.IO) {
            val config = configStore.getConfig() ?: throw ModelCallException(GenerationErrorCode.CONFIG_MISSING)
            val modelId = resolveCompletionModelId(config, role)
            val payload = buildCompletionPayload(config, modelId, request)
            ProviderLog.i(
                "completeText start: role=$role POST ${endpointOf(config)}, model=$modelId, maxTokens=${request.maxOutputTokens}",
            )
            ProviderLog.i("completeText request payload: ${ProviderLog.preview(payload.toString())}")
            OperationLog.model(
                title = "模型请求 · $role",
                detail = buildString {
                    appendLine("model=$modelId, maxTokens=${request.maxOutputTokens}, temperature=${request.temperature}")
                    request.systemPrompt?.takeIf { it.isNotBlank() }?.let { system ->
                        appendLine("[system]")
                        appendLine(system)
                    }
                    appendLine("[user]")
                    append(request.userPrompt)
                },
            )
            val call = client.newCall(buildRequest(config, payload, stream = false))
            try {
                call.awaitResponse().use { resp ->
                    ProviderLog.i(
                        "completeText response: status=${resp.code} ${resp.message}, contentType=${resp.header("Content-Type")}",
                    )
                    val text = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        ProviderLog.w("completeText HTTP error: status=${resp.code}, body=${ProviderLog.preview(text)}")
                        throw ProviderErrors.fromHttp(resp.code, text)
                    }
                    val events = parseNonStreamCompletion(json, text)
                    val content = events.filterIsInstance<ModelStreamEvent.TextDelta>().joinToString("") { it.text }
                    ProviderLog.i("completeText parsed: chars=${content.length}, preview=${ProviderLog.preview(content, 300)}")
                    if (content.isBlank()) {
                        ProviderLog.w("completeText empty completion")
                        throw ModelCallException(
                            code = GenerationErrorCode.INVALID_RESPONSE,
                            retryable = true,
                            sanitizedMessage = "Empty completion",
                        )
                    }
                    val usage = events.filterIsInstance<ModelStreamEvent.Usage>().lastOrNull()?.usage
                    ProviderLog.i("completeText result: usage=$usage")
                    OperationLog.model(
                        title = "模型返回 · $role",
                        level = OperationLogLevel.SUCCESS,
                        detail = buildString {
                            appendLine("model=$modelId, chars=${content.length}, usage=$usage")
                            append(content)
                        },
                    )
                    TextCompletionResult(content, usage)
                }
            } catch (ce: CancellationException) {
                ProviderLog.i("completeText cancelled")
                OperationLog.model("模型请求已取消 · $role", level = OperationLogLevel.WARN)
                call.cancel()
                throw ce
            } catch (e: ModelCallException) {
                ProviderLog.w("completeText model error: code=${e.code}, httpStatus=${e.httpStatus}, providerCode=${e.providerCode}, message=${ProviderLog.preview(e.sanitizedMessage)}")
                OperationLog.model(
                    title = "模型返回失败 · $role（${e.code}）",
                    level = OperationLogLevel.ERROR,
                    detail = listOfNotNull(
                        "httpStatus=${e.httpStatus}",
                        "providerCode=${e.providerCode}",
                        e.sanitizedMessage,
                    ).joinToString(", "),
                )
                throw e
            } catch (e: IOException) {
                ProviderLog.w("completeText network error: ${ProviderLog.preview(e.message ?: e.javaClass.simpleName)}")
                OperationLog.model(
                    title = "模型返回失败 · $role（网络错误）",
                    level = OperationLogLevel.ERROR,
                    detail = e.message ?: e.javaClass.simpleName,
                )
                throw ProviderErrors.fromNetwork(e, duringStream = false)
            }
        }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(ProviderErrors.fromNetwork(e, duringStream = false))
            }

            override fun onResponse(call: Call, response: Response) {
                if (cont.isActive) cont.resume(response) else response.close()
            }
        })
    }

    private fun looksLikeJsonObject(body: okhttp3.ResponseBody): Boolean {
        return runCatching {
            val source = body.source()
            source.request(1)
            source.buffer[0] == '{'.code.toByte()
        }.getOrDefault(false)
    }

    private fun readinessOf(config: ModelConfig?, override: ModelRef?): ModelReadiness {
        if (config == null) {
            return ModelReadiness(ready = false, reason = ModelUnavailableReason.NOT_CONFIGURED)
        }
        val displayName = displayNameOf(config)
        if (!isValidBaseUrl(config.baseUrl)) {
            return ModelReadiness(false, ModelUnavailableReason.INVALID_BASE_URL, displayName = displayName)
        }
        if (config.apiKey.isBlank()) {
            return ModelReadiness(false, ModelUnavailableReason.MISSING_API_KEY, displayName = displayName)
        }
        val modelId = override?.modelId?.trim()?.takeIf { it.isNotEmpty() } ?: config.chatModelId.trim()
        if (modelId.isEmpty()) {
            return ModelReadiness(false, ModelUnavailableReason.MISSING_MODEL, displayName = displayName)
        }
        val capabilities = buildSet {
            if (config.supportsVision) add(ModelCapability.VISION)
        }
        return ModelReadiness(
            ready = true,
            displayName = displayName,
            modelId = modelId,
            capabilities = capabilities,
            contextWindow = config.contextWindow.coerceAtLeast(1024),
            maxOutputTokens = config.maxOutputTokens.coerceAtLeast(64),
        )
    }

    private fun resolveChatModelId(config: ModelConfig, override: ModelRef?): String {
        if (!isValidBaseUrl(config.baseUrl) || config.apiKey.isBlank()) {
            throw ModelCallException(GenerationErrorCode.CONFIG_MISSING, sanitizedMessage = "Model configuration is incomplete")
        }
        val modelId = override?.modelId?.trim()?.takeIf { it.isNotEmpty() } ?: config.chatModelId.trim()
        if (modelId.isEmpty()) {
            throw ModelCallException(GenerationErrorCode.CONFIG_MISSING, sanitizedMessage = "Model ID is missing")
        }
        return modelId
    }

    private fun resolveCompletionModelId(config: ModelConfig, role: ModelRole): String {
        if (!isValidBaseUrl(config.baseUrl) || config.apiKey.isBlank()) {
            throw ModelCallException(GenerationErrorCode.CONFIG_MISSING, sanitizedMessage = "Model configuration is incomplete")
        }
        val modelId = when (role) {
            ModelRole.CHAT -> config.chatModelId.trim()
            ModelRole.SUMMARY -> config.summaryModelId?.trim()?.takeIf { it.isNotEmpty() } ?: config.chatModelId.trim()
        }
        if (modelId.isEmpty()) {
            throw ModelCallException(GenerationErrorCode.CONFIG_MISSING, sanitizedMessage = "Model ID is missing")
        }
        return modelId
    }

    private fun displayNameOf(config: ModelConfig): String {
        val custom = config.displayName.trim()
        if (custom.isNotEmpty()) return custom
        return when (config.provider) {
            ModelProviderKind.DEEPSEEK -> "DeepSeek"
            ModelProviderKind.DOUBAO -> "豆包"
            ModelProviderKind.OPENAI_COMPATIBLE -> "OpenAI 兼容"
        }
    }

    private fun isValidBaseUrl(baseUrl: String): Boolean {
        val trimmed = baseUrl.trim()
        return trimmed.startsWith("http://") || trimmed.startsWith("https://")
    }

    private fun endpointOf(config: ModelConfig): okhttp3.HttpUrl {
        val trimmed = config.baseUrl.trim().trimEnd('/')
        return (trimmed + "/chat/completions").toHttpUrlOrNull()
            ?: throw ModelCallException(GenerationErrorCode.CONFIG_MISSING, sanitizedMessage = "Invalid base URL")
    }

    private fun buildRequest(config: ModelConfig, payload: JsonObject, stream: Boolean): Request =
        Request.Builder()
            .url(endpointOf(config))
            .header("Authorization", "Bearer ${config.apiKey}")
            .header("Accept", if (stream) "text/event-stream" else "application/json")
            .header("Content-Type", "application/json")
            .post(json.encodeToString(JsonObject.serializer(), payload).toRequestBody(JSON_MEDIA_TYPE))
            .build()

    private fun buildChatPayload(
        config: ModelConfig,
        modelId: String,
        request: ChatRequest,
        stream: Boolean,
    ): JsonObject = buildJsonObject {
        put("model", modelId)
        put("stream", stream)
        put("max_tokens", request.maxOutputTokens ?: config.maxOutputTokens)
        request.temperature?.let { put("temperature", JsonPrimitive(it)) }
        // 通用兼容服务可能不认识 stream_options，仅对内置预设启用；usage 缺失时由运行时用本地估算兜底。
        if (stream && config.provider != ModelProviderKind.OPENAI_COMPATIBLE) {
            putJsonObject("stream_options") {
                put("include_usage", true)
            }
        }
        putJsonArray("messages") {
            request.messages.forEach { message ->
                addJsonObject {
                    put("role", message.role.toWireRole())
                    put("content", message.content)
                }
            }
        }
    }

    private fun buildCompletionPayload(
        config: ModelConfig,
        modelId: String,
        request: TextCompletionRequest,
    ): JsonObject = buildJsonObject {
        put("model", modelId)
        put("stream", false)
        put("max_tokens", request.maxOutputTokens)
        request.temperature?.let { put("temperature", JsonPrimitive(it)) }
        // 豆包 Seed 系列默认开启深度思考，且思维链与最终回答共用 max_tokens；
        // 单步动作/标题这类短文本补全额度很小，不禁用思考会被思维链吃光额度导致 content 为空。
        if (config.provider == ModelProviderKind.DOUBAO) {
            putJsonObject("thinking") {
                put("type", "disabled")
            }
        }
        putJsonArray("messages") {
            request.systemPrompt?.takeIf { it.isNotBlank() }?.let { system ->
                addJsonObject {
                    put("role", "system")
                    put("content", system)
                }
            }
            addJsonObject {
                put("role", "user")
                put("content", request.userPrompt)
            }
        }
    }

    private fun PromptRole.toWireRole(): String = when (this) {
        PromptRole.SYSTEM -> "system"
        PromptRole.USER -> "user"
        PromptRole.ASSISTANT -> "assistant"
    }

    companion object {
        private const val MAX_ERROR_BODY_BYTES = 16_384L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(90, TimeUnit.SECONDS)
            .callTimeout(0, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }
}
