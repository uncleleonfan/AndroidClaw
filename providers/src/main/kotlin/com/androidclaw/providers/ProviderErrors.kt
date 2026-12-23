package com.androidclaw.providers

import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.ModelCallException
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

internal object ProviderErrors {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val bearerRegex = Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]+")
    private val keyLikeRegex = Regex("\\b(sk|ark|key)[-_][A-Za-z0-9_\\-]{8,}\\b", RegexOption.IGNORE_CASE)

    fun fromHttp(status: Int, body: String?): ModelCallException {
        val (providerCode, message) = extractError(body)
        val haystack = listOfNotNull(providerCode, message).joinToString(" ").lowercase()
        val code = when {
            status == 401 || status == 403 -> GenerationErrorCode.AUTH_FAILED
            status == 402 -> GenerationErrorCode.QUOTA_EXCEEDED
            status == 429 && looksLikeQuota(haystack) -> GenerationErrorCode.QUOTA_EXCEEDED
            status == 429 -> GenerationErrorCode.RATE_LIMITED
            (status == 400 || status == 404) && looksLikeContextOverflow(haystack) -> GenerationErrorCode.CONTEXT_OVERFLOW
            (status == 400 || status == 422) && looksLikeContentFilter(haystack) -> GenerationErrorCode.CONTENT_FILTERED
            status == 404 -> GenerationErrorCode.MODEL_NOT_FOUND
            status == 400 || status == 422 -> GenerationErrorCode.INVALID_REQUEST
            status in 500..599 -> GenerationErrorCode.PROVIDER_ERROR
            else -> GenerationErrorCode.PROVIDER_ERROR
        }
        return ModelCallException(
            code = code,
            httpStatus = status,
            providerCode = providerCode?.take(64),
            sanitizedMessage = sanitize(message),
        )
    }

    fun fromStreamError(errorElement: JsonElement): ModelCallException {
        val obj = errorElement as? JsonObject
        val providerCode = (obj?.string("code") ?: obj?.string("type") ?: "stream_error").take(64)
        val message = obj?.string("message") ?: (errorElement as? JsonPrimitive)?.contentOrNull
        val haystack = listOfNotNull(providerCode, message).joinToString(" ").lowercase()
        val code = when {
            looksLikeQuota(haystack) -> GenerationErrorCode.QUOTA_EXCEEDED
            looksLikeContextOverflow(haystack) -> GenerationErrorCode.CONTEXT_OVERFLOW
            looksLikeContentFilter(haystack) -> GenerationErrorCode.CONTENT_FILTERED
            haystack.contains("invalid api key") || haystack.contains("unauthorized") -> GenerationErrorCode.AUTH_FAILED
            else -> GenerationErrorCode.PROVIDER_ERROR
        }
        return ModelCallException(
            code = code,
            providerCode = providerCode,
            sanitizedMessage = sanitize(message),
        )
    }

    fun fromNetwork(error: Throwable, duringStream: Boolean): ModelCallException {
        val timeout = error is SocketTimeoutException ||
            (error is InterruptedIOException && error.message?.contains("timeout", ignoreCase = true) == true)
        val code = when {
            timeout -> if (duringStream) GenerationErrorCode.STREAM_TIMEOUT else GenerationErrorCode.CONNECT_TIMEOUT
            error is UnknownHostException || error is ConnectException -> GenerationErrorCode.NO_NETWORK
            duringStream -> GenerationErrorCode.STREAM_INTERRUPTED
            else -> GenerationErrorCode.NO_NETWORK
        }
        return ModelCallException(
            code = code,
            sanitizedMessage = sanitize(error.message ?: error.javaClass.simpleName),
        )
    }

    fun extractError(body: String?): Pair<String?, String?> {
        if (body.isNullOrBlank()) return null to null
        val parsed = runCatching { json.parseToJsonElement(body) }.getOrNull()
        if (parsed is JsonObject) {
            val errorElement = parsed["error"]
            when (errorElement) {
                is JsonObject -> {
                    val code = errorElement.string("code") ?: errorElement.string("type")
                    val message = errorElement.string("message") ?: errorElement.string("msg")
                    return code to message
                }
                is JsonPrimitive -> return parsed.string("code") to errorElement.contentOrNull
                else -> Unit
            }
            val code = parsed.string("code") ?: parsed.string("type")
            val message = parsed.string("message") ?: parsed.string("msg") ?: parsed.string("error_msg")
            if (code != null || message != null) return code to message
        }
        return null to body.lineSequence().firstOrNull()?.take(200)
    }

    fun sanitize(message: String?): String? {
        if (message.isNullOrBlank()) return null
        var clean = message.replace(Regex("\\s+"), " ").trim()
        clean = clean.replace(bearerRegex, "Bearer ***")
        clean = clean.replace(keyLikeRegex, "***")
        return clean.take(160).ifBlank { null }
    }

    private fun looksLikeQuota(haystack: String): Boolean = listOf(
        "insufficient_quota", "quota", "insufficient balance", "balance", "billing", "余额", "欠费", "额度",
    ).any { haystack.contains(it) }

    private fun looksLikeContextOverflow(haystack: String): Boolean = listOf(
        "context_length_exceeded", "context length", "maximum context", "context_length", "too many tokens",
        "reduce the length", "prompt is too long", "token limit", "上下文",
    ).any { haystack.contains(it) }

    private fun looksLikeContentFilter(haystack: String): Boolean = listOf(
        "content_filter", "content filter", "content policy", "safety", "sensitive", "risk_control", "敏感",
    ).any { haystack.contains(it) }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
