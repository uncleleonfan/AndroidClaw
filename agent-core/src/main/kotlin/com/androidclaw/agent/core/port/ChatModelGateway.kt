package com.androidclaw.agent.core.port

import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelRole
import com.androidclaw.agent.core.model.TokenUsage
import kotlinx.coroutines.flow.Flow

enum class PromptRole { SYSTEM, USER, ASSISTANT }

data class PromptMessage(
    val role: PromptRole,
    val content: String,
)

data class ChatRequest(
    val messages: List<PromptMessage>,
    val maxOutputTokens: Int? = null,
    val temperature: Double? = null,
)

data class TextCompletionRequest(
    val systemPrompt: String? = null,
    val userPrompt: String,
    val maxOutputTokens: Int = 48,
    val temperature: Double? = 0.3,
)

data class TextCompletionResult(
    val text: String,
    val usage: TokenUsage? = null,
)

sealed interface ModelStreamEvent {
    data class Started(val providerRequestId: String?, val modelId: String) : ModelStreamEvent
    /** 模型返回的推理/思考内容，与最终回答分开累积与展示。 */
    data class ReasoningDelta(val text: String) : ModelStreamEvent
    data class TextDelta(val text: String) : ModelStreamEvent
    data class Usage(val usage: TokenUsage) : ModelStreamEvent
    data class Completed(val finishReason: FinishReason) : ModelStreamEvent
}

interface ChatModelGateway {
    /** 解析指定会话级覆盖（或默认 Chat 角色）的模型是否可用；只含展示信息与能力标签。 */
    suspend fun resolveReadiness(override: ModelRef? = null): ModelReadiness

    /** 流式对话；协程取消必须取消底层 HTTP 调用并关闭响应体。 */
    fun streamChat(modelRef: ModelRef?, request: ChatRequest): Flow<ModelStreamEvent>

    /** 标题、摘要等短文本补全；失败抛 ModelCallException，由调用方决定是否忽略。 */
    suspend fun completeText(role: ModelRole, request: TextCompletionRequest): TextCompletionResult
}
