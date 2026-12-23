package com.androidclaw.agent.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class ModelProviderKind { OPENAI_COMPATIBLE, DEEPSEEK, DOUBAO }

@Serializable
data class ModelRef(
    val modelId: String,
    val profileId: String = "default",
)

enum class ModelRole { CHAT, SUMMARY }

@Serializable
enum class ModelCapability { VISION, TOOL_CALLING }

enum class ModelUnavailableReason { NOT_CONFIGURED, MISSING_API_KEY, MISSING_MODEL, INVALID_BASE_URL }

data class ModelReadiness(
    val ready: Boolean,
    val reason: ModelUnavailableReason? = null,
    val displayName: String? = null,
    val modelId: String? = null,
    val capabilities: Set<ModelCapability> = emptySet(),
    val contextWindow: Int = DEFAULT_CONTEXT_WINDOW,
    val maxOutputTokens: Int = DEFAULT_MAX_OUTPUT_TOKENS,
) {
    companion object {
        const val DEFAULT_CONTEXT_WINDOW = 64_000
        const val DEFAULT_MAX_OUTPUT_TOKENS = 2_048
    }
}

/** 领域内部使用的完整配置，包含密钥；不得进入 UI State、Intent、Effect 或日志。 */
data class ModelConfig(
    val provider: ModelProviderKind = ModelProviderKind.DEEPSEEK,
    val displayName: String = "",
    val baseUrl: String = "",
    val apiKey: String = "",
    val chatModelId: String = "",
    val summaryModelId: String? = null,
    val supportsVision: Boolean = false,
    val contextWindow: Int = ModelReadiness.DEFAULT_CONTEXT_WINDOW,
    val maxOutputTokens: Int = ModelReadiness.DEFAULT_MAX_OUTPUT_TOKENS,
)

/** 可安全暴露给设置界面的配置视图，不包含 API Key。 */
data class ModelConfigView(
    val configured: Boolean = false,
    val provider: ModelProviderKind = ModelProviderKind.DEEPSEEK,
    val displayName: String = "",
    val baseUrl: String = "",
    val chatModelId: String = "",
    val summaryModelId: String? = null,
    val supportsVision: Boolean = false,
    val hasApiKey: Boolean = false,
)

/** 设置表单：apiKey 为 null/空白表示沿用已保存密钥。 */
data class ModelConfigForm(
    val provider: ModelProviderKind,
    val displayName: String,
    val baseUrl: String,
    val apiKey: String? = null,
    val chatModelId: String,
    val summaryModelId: String? = null,
    val supportsVision: Boolean = false,
)
