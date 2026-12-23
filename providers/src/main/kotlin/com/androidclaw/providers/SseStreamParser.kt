package com.androidclaw.providers

import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.ModelCallException
import com.androidclaw.agent.core.model.TokenUsage
import com.androidclaw.agent.core.port.ModelStreamEvent
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import okio.BufferedSource

/**
 * providers 模块统一日志出口：JVM 单测与 Android Logcat 均可输出。
 * 所有可变文本都经过脱敏和截断，避免密钥或超长响应污染日志。
 */
internal object ProviderLog {
    private const val TAG = "ClawProviders"
    private const val MAX_LOG_CHARS = 2_000
    private val logger: Logger = Logger.getLogger(TAG).apply { level = Level.ALL }
    private val bearerRegex = Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]+")
    private val keyLikeRegex = Regex("\\b(sk|ark|key)[-_][A-Za-z0-9_\\-]{8,}\\b", RegexOption.IGNORE_CASE)
    private val secretJsonRegex = Regex(
        "\"(api[_-]?key|authorization|token|access[_-]?token)\"\\s*:\\s*\"[^\"]*\"",
        RegexOption.IGNORE_CASE,
    )

    fun i(message: String) {
        if (logger.isLoggable(Level.INFO)) logger.info("[$TAG] $message")
    }

    fun w(message: String) {
        if (logger.isLoggable(Level.WARNING)) logger.warning("[$TAG] $message")
    }

    fun preview(value: String?, maxChars: Int = MAX_LOG_CHARS): String {
        if (value.isNullOrEmpty()) return "<empty>"
        val clean = value
            .replace(Regex("\\s+"), " ")
            .replace(secretJsonRegex) { match -> "\"${match.groupValues[1]}\":\"***\"" }
            .replace(bearerRegex, "Bearer ***")
            .replace(keyLikeRegex, "***")
            .trim()
        return if (clean.length <= maxChars) {
            clean
        } else {
            clean.take(maxChars) + "...<truncated ${clean.length - maxChars} chars>"
        }
    }
}

/**
 * OpenAI 兼容 SSE 解析器：
 * - 标准多行 data: 事件（空行分隔）
 * - 无空行分隔的单行 data: JSON
 * - 心跳注释、[DONE]、200 错误对象、usage-only chunk、finish_reason 结束判定
 * - reasoning_content / reasoning 推理片段（作为 ReasoningDelta 交给上层，与正文分开累积）
 */
internal class SseStreamParser(
    private val json: Json,
    private val onEvent: suspend (ModelStreamEvent) -> Unit,
) {
    private val dataLines = mutableListOf<String>()
    private var finishReason: FinishReason? = null
    private var sawDone = false
    private var usageEmitted: TokenUsage? = null

    suspend fun parse(source: BufferedSource) {
        ProviderLog.i("SSE parse start")
        while (!sawDone) {
            currentCoroutineContext().ensureActive()
            val line = source.readUtf8Line() ?: break
            handleLine(line)
        }
        dispatchPending()
        val reason = finishReason
        ProviderLog.i("SSE parse end: sawDone=$sawDone, finishReason=$reason")
        if (reason != null) {
            onEvent(ModelStreamEvent.Completed(reason))
        }
    }

    private suspend fun handleLine(rawLine: String) {
        val line = rawLine.trimEnd('\r')
        when {
            line.isEmpty() -> dispatchPending()
            line.startsWith(":") -> {
                ProviderLog.i("SSE comment ignored: ${ProviderLog.preview(line, 200)}")
            }
            line.startsWith("data:") -> {
                val payload = line.removePrefix("data:").trimStart()
                ProviderLog.i("SSE data line: ${ProviderLog.preview(payload)}")
                if (payload == "[DONE]") {
                    ProviderLog.i("SSE [DONE] received")
                    dispatchPending()
                    sawDone = true
                    return
                }
                if (payload.isEmpty()) return
                // 兼容无空行分隔、每行一个完整 JSON 的非标准输出：新 data 到达且旧缓冲已是完整 JSON 时先派发。
                if (dataLines.isNotEmpty() && isCompleteJson(dataLines.joinToString("\n"))) {
                    ProviderLog.i("SSE buffered chunk is complete, dispatching before new data")
                    dispatchPending()
                }
                dataLines += payload
            }
            // event:/id:/retry: 等字段与当前对话无关，忽略
            else -> ProviderLog.i("SSE field ignored: ${ProviderLog.preview(line, 200)}")
        }
    }

    private suspend fun dispatchPending() {
        if (dataLines.isEmpty()) return
        val payload = dataLines.joinToString("\n").trim()
        dataLines.clear()
        if (payload.isEmpty()) return
        ProviderLog.i("SSE dispatch payload: ${ProviderLog.preview(payload)}")
        if (payload == "[DONE]") {
            ProviderLog.i("SSE [DONE] received from pending payload")
            sawDone = true
            return
        }
        handlePayload(payload)
    }

    private suspend fun handlePayload(payload: String) {
        val root = try {
            json.parseToJsonElement(payload)
        } catch (t: Throwable) {
            ProviderLog.w("SSE malformed chunk: ${ProviderLog.preview(payload)}")
            throw ModelCallException(
                code = GenerationErrorCode.INVALID_RESPONSE,
                retryable = true,
                sanitizedMessage = "Malformed stream chunk",
            )
        }
        if (root !is JsonObject) {
            ProviderLog.i("SSE payload is not a JSON object, ignored")
            return
        }
        val errorElement = root["error"]
        if (errorElement != null && errorElement !is JsonPrimitive || errorElement is JsonPrimitive && errorElement.contentOrNull != null) {
            ProviderLog.w("SSE error object: ${ProviderLog.preview(errorElement.toString())}")
            throw ProviderErrors.fromStreamError(errorElement!!)
        }
        val usage = (root["usage"] as? JsonObject)?.let { parseUsage(it) }
        if (usage != null && usage != usageEmitted) {
            ProviderLog.i("SSE usage: prompt=${usage.promptTokens}, completion=${usage.completionTokens}, cached=${usage.cachedTokens}")
            usageEmitted = usage
            onEvent(ModelStreamEvent.Usage(usage))
        }
        val choices = root["choices"] as? JsonArray ?: run {
            ProviderLog.i("SSE payload has no choices, treated as usage-only/heartbeat")
            return
        }
        val choice = choices.firstOrNull() as? JsonObject ?: run {
            ProviderLog.i("SSE choices is empty, ignored")
            return
        }
        val delta = choice["delta"] as? JsonObject
        val message = choice["message"] as? JsonObject
        val reasoning = delta?.string("reasoning_content")
            ?: delta?.string("reasoning")
            ?: message?.string("reasoning_content")
            ?: message?.string("reasoning")
        if (!reasoning.isNullOrEmpty()) {
            ProviderLog.i("SSE reasoning delta (${reasoning.length} chars): ${ProviderLog.preview(reasoning, 300)}")
            onEvent(ModelStreamEvent.ReasoningDelta(reasoning))
        }
        val content = delta?.string("content") ?: message?.string("content")
        if (!content.isNullOrEmpty()) {
            ProviderLog.i("SSE text delta (${content.length} chars): ${ProviderLog.preview(content, 300)}")
            onEvent(ModelStreamEvent.TextDelta(content))
        }
        val finish = choice.string("finish_reason")
        if (!finish.isNullOrBlank()) {
            val parsed = parseFinishReason(finish)
            ProviderLog.i("SSE finish_reason: raw=$finish -> $parsed")
            finishReason = parsed
        }
    }

    private fun isCompleteJson(text: String): Boolean {
        if (!text.trimStart().startsWith("{")) return false
        return runCatching { json.parseToJsonElement(text) }.isSuccess
    }

    companion object {
        fun parseFinishReason(raw: String?): FinishReason = when (raw?.lowercase()) {
            "stop" -> FinishReason.STOP
            "length", "max_tokens" -> FinishReason.LENGTH
            "content_filter" -> FinishReason.CONTENT_FILTER
            "tool_calls", "function_call" -> FinishReason.TOOL_CALL
            else -> FinishReason.OTHER
        }

        fun parseUsage(obj: JsonObject): TokenUsage? {
            val prompt = obj.int("prompt_tokens") ?: obj.int("input_tokens")
            val completion = obj.int("completion_tokens") ?: obj.int("output_tokens")
            val cached = (obj["prompt_tokens_details"] as? JsonObject)?.int("cached_tokens")
                ?: obj.int("prompt_cache_hit_tokens")
                ?: obj.int("cached_tokens")
            if (prompt == null && completion == null && cached == null) return null
            return TokenUsage(prompt, completion, cached)
        }

        private fun JsonObject.int(key: String): Int? = (this[key] as? JsonPrimitive)?.intOrNull

        private fun JsonObject.string(key: String): String? =
            (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
    }
}

/** 解析非流式（或网关忽略 stream=true）返回的 JSON 响应。 */
internal fun parseNonStreamCompletion(json: Json, body: String): List<ModelStreamEvent> {
    ProviderLog.i("JSON parse start: ${ProviderLog.preview(body)}")
    val root = try {
        json.parseToJsonElement(body)
    } catch (t: Throwable) {
        ProviderLog.w("JSON parse failed: ${ProviderLog.preview(body)}")
        throw ModelCallException(
            code = GenerationErrorCode.INVALID_RESPONSE,
            retryable = true,
            sanitizedMessage = "Response is not valid JSON",
        )
    }
    if (root !is JsonObject) {
        ProviderLog.w("JSON root is not an object")
        throw ModelCallException(GenerationErrorCode.INVALID_RESPONSE, retryable = true)
    }
    val errorElement = root["error"]
    if (errorElement != null && !(errorElement is JsonPrimitive && errorElement.contentOrNull == null)) {
        ProviderLog.w("JSON error object: ${ProviderLog.preview(errorElement.toString())}")
        throw ProviderErrors.fromStreamError(errorElement)
    }
    val choices = root["choices"] as? JsonArray
    val choice = choices?.firstOrNull() as? JsonObject
        ?: throw ModelCallException(GenerationErrorCode.INVALID_RESPONSE, retryable = true, sanitizedMessage = "Missing choices")
    val message = choice["message"] as? JsonObject
    val reasoning = (message?.get("reasoning_content") as? JsonPrimitive)?.contentOrNull
        ?: (message?.get("reasoning") as? JsonPrimitive)?.contentOrNull
        ?: (root["reasoning"] as? JsonPrimitive)?.contentOrNull
    val content = (message?.get("content") as? JsonPrimitive)?.contentOrNull
    val finish = SseStreamParser.parseFinishReason((choice["finish_reason"] as? JsonPrimitive)?.contentOrNull)
    val events = ArrayList<ModelStreamEvent>()
    if (!reasoning.isNullOrEmpty()) {
        ProviderLog.i("JSON message reasoning (${reasoning.length} chars): ${ProviderLog.preview(reasoning, 300)}")
        events += ModelStreamEvent.ReasoningDelta(reasoning)
    }
    if (!content.isNullOrEmpty()) {
        ProviderLog.i("JSON message content (${content.length} chars): ${ProviderLog.preview(content, 300)}")
        events += ModelStreamEvent.TextDelta(content)
    } else if (finish != FinishReason.CONTENT_FILTER) {
        ProviderLog.w("JSON completion is empty and finish=$finish, reasoningChars=${reasoning?.length ?: 0}")
        throw ModelCallException(
            GenerationErrorCode.INVALID_RESPONSE,
            retryable = true,
            sanitizedMessage = "Empty completion (finish_reason=${finish.name.lowercase()})",
        )
    }
    val usage = (root["usage"] as? JsonObject)?.let { SseStreamParser.parseUsage(it) }
    if (usage != null) {
        ProviderLog.i("JSON usage: prompt=${usage.promptTokens}, completion=${usage.completionTokens}, cached=${usage.cachedTokens}")
        events += ModelStreamEvent.Usage(usage)
    }
    events += ModelStreamEvent.Completed(finish)
    ProviderLog.i("JSON parse end: events=${events.size}, finish=$finish")
    return events
}
