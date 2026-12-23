package com.androidclaw.agent.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class GenerationErrorCode {
    NO_NETWORK,
    CONNECT_TIMEOUT,
    STREAM_TIMEOUT,
    STREAM_INTERRUPTED,
    RATE_LIMITED,
    QUOTA_EXCEEDED,
    AUTH_FAILED,
    MODEL_NOT_FOUND,
    INVALID_REQUEST,
    CONTEXT_OVERFLOW,
    CONTENT_FILTERED,
    PROVIDER_ERROR,
    INVALID_RESPONSE,
    CONFIG_MISSING,
    PROCESS_INTERRUPTED,
    STORAGE_ERROR,
    UNKNOWN,
}

@Serializable
enum class ErrorAction {
    OPEN_MODEL_SETTINGS,
    SWITCH_MODEL,
    SHORTEN_CONTEXT,
}

@Serializable
data class GenerationError(
    val code: GenerationErrorCode,
    val retryable: Boolean,
    val action: ErrorAction? = null,
    /** 已脱敏的简短诊断信息，不包含密钥、请求头或正文。 */
    val detail: String? = null,
)

fun GenerationErrorCode.defaultAction(): ErrorAction? = when (this) {
    GenerationErrorCode.CONFIG_MISSING,
    GenerationErrorCode.AUTH_FAILED,
    GenerationErrorCode.QUOTA_EXCEEDED,
    -> ErrorAction.OPEN_MODEL_SETTINGS

    GenerationErrorCode.MODEL_NOT_FOUND -> ErrorAction.SWITCH_MODEL
    GenerationErrorCode.CONTEXT_OVERFLOW -> ErrorAction.SHORTEN_CONTEXT
    else -> null
}

fun GenerationErrorCode.defaultRetryable(): Boolean = when (this) {
    GenerationErrorCode.NO_NETWORK,
    GenerationErrorCode.CONNECT_TIMEOUT,
    GenerationErrorCode.STREAM_TIMEOUT,
    GenerationErrorCode.STREAM_INTERRUPTED,
    GenerationErrorCode.RATE_LIMITED,
    GenerationErrorCode.PROVIDER_ERROR,
    GenerationErrorCode.INVALID_RESPONSE,
    GenerationErrorCode.PROCESS_INTERRUPTED,
    GenerationErrorCode.STORAGE_ERROR,
    GenerationErrorCode.UNKNOWN,
    -> true

    else -> false
}

class ModelCallException(
    val code: GenerationErrorCode,
    val retryable: Boolean = code.defaultRetryable(),
    val httpStatus: Int? = null,
    val providerCode: String? = null,
    val sanitizedMessage: String? = null,
) : Exception(sanitizedMessage ?: code.name) {
    fun toGenerationError(): GenerationError = GenerationError(
        code = code,
        retryable = retryable,
        action = code.defaultAction(),
        detail = buildString {
            if (httpStatus != null) append("HTTP ").append(httpStatus)
            if (!providerCode.isNullOrBlank()) {
                if (isNotEmpty()) append(" · ")
                append(providerCode)
            }
        }.ifEmpty { sanitizedMessage?.take(160) },
    )
}

class ContextOverflowException(message: String) : Exception(message)
