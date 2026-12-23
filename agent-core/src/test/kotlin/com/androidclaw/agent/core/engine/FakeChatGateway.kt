package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelRole
import com.androidclaw.agent.core.model.TokenUsage
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.ChatRequest
import com.androidclaw.agent.core.port.ModelStreamEvent
import com.androidclaw.agent.core.port.TextCompletionRequest
import com.androidclaw.agent.core.port.TextCompletionResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

class FakeChatGateway : ChatModelGateway {
    var readiness: ModelReadiness = ModelReadiness(
        ready = true,
        displayName = "Test Provider",
        modelId = "test-model",
        capabilities = emptySet(),
        contextWindow = 8192,
        maxOutputTokens = 1024,
    )
    var streamHandler: (ChatRequest) -> Flow<ModelStreamEvent> = {
        kotlinx.coroutines.flow.flowOf(ModelStreamEvent.Completed(com.androidclaw.agent.core.model.FinishReason.STOP))
    }
    var completionHandler: suspend (ModelRole, TextCompletionRequest) -> TextCompletionResult = { _, _ ->
        TextCompletionResult("测试标题")
    }

    val streamRequests = mutableListOf<ChatRequest>()
    val completionRequests = mutableListOf<TextCompletionRequest>()
    val completionRoles = mutableListOf<ModelRole>()

    override suspend fun resolveReadiness(override: ModelRef?): ModelReadiness {
        val base = readiness
        if (!base.ready) return base
        val modelId = override?.modelId ?: base.modelId
        return base.copy(
            modelId = modelId,
            displayName = modelId?.let { "${base.displayName ?: "Model"} · $it" },
        )
    }

    override fun streamChat(modelRef: ModelRef?, request: ChatRequest): Flow<ModelStreamEvent> = flow {
        streamRequests += request
        emitAll(streamHandler(request))
    }

    override suspend fun completeText(role: ModelRole, request: TextCompletionRequest): TextCompletionResult {
        completionRoles += role
        completionRequests += request
        return completionHandler(role, request)
    }

    fun usage(prompt: Int = 10, completion: Int = 5): ModelStreamEvent.Usage =
        ModelStreamEvent.Usage(TokenUsage(prompt, completion))
}
