package com.androidclaw.agent.core.model

data class SendMessageCommand(
    val sessionId: SessionId,
    val clientMessageId: MessageId,
    val text: String,
    val attachmentIds: List<AttachmentId> = emptyList(),
    val modelOverride: ModelRef? = null,
    val requestedAt: Long,
)

data class RetryCommand(
    val sessionId: SessionId,
    val assistantMessageId: MessageId,
    val modelOverride: ModelRef? = null,
    val requestedAt: Long,
)

data class RegenerateCommand(
    val sessionId: SessionId,
    val assistantMessageId: MessageId,
    val modelOverride: ModelRef? = null,
    val requestedAt: Long,
)

data class EditAndResendCommand(
    val sessionId: SessionId,
    val messageId: MessageId,
    val text: String,
    val attachmentIds: List<AttachmentId> = emptyList(),
    val modelOverride: ModelRef? = null,
    val requestedAt: Long,
)

sealed interface CommandOutcome {
    data class Accepted(
        val sessionId: SessionId,
        val runId: RunId,
        val assistantMessageId: MessageId,
        val userMessageId: MessageId? = null,
    ) : CommandOutcome

    data class AlreadyRunning(val runId: RunId? = null) : CommandOutcome
    data class Rejected(val reason: CommandRejection) : CommandOutcome
    data object Done : CommandOutcome
}

enum class CommandRejection {
    EMPTY_INPUT,
    CONFIG_MISSING,
    SESSION_NOT_FOUND,
    MESSAGE_NOT_FOUND,
    STALE_STATE,
    UNSUPPORTED_ATTACHMENT,
    CONTEXT_OVERFLOW,
    STORAGE_ERROR,
}

/** 一次已落库 run 的运行时描述。 */
data class RunSpec(
    val sessionId: SessionId,
    val runId: RunId,
    val assistantMessageId: MessageId,
    val requestMessageId: MessageId,
    val modelOverride: ModelRef?,
    val modelId: String,
    val modelDisplayName: String?,
    val capabilities: Set<ModelCapability>,
    val contextWindow: Int,
    val maxOutputTokens: Int,
)

data class RunSnapshot(
    val sessionId: SessionId,
    val runId: RunId,
    val assistantMessageId: MessageId,
    val seq: Long,
    val phase: RunStatus,
    val content: String,
    val reasoning: String = "",
    val startedAt: Long,
    val firstTokenAt: Long?,
    /** 全量内容块：文本之外还包括 TaskCard / OperationStep / Confirmation / Handoff。 */
    val blocks: List<ContentBlock> = emptyList(),
    val taskPhase: TaskPhase? = null,
    val pendingConfirmationId: String? = null,
)

sealed interface RuntimeEvent {
    val sessionId: SessionId
    val runId: RunId

    /** 只在终态事务成功提交、活跃 run 移除之后发出。 */
    data class Terminal(
        override val sessionId: SessionId,
        override val runId: RunId,
        val assistantMessageId: MessageId,
        val status: RunStatus,
        val finishReason: FinishReason? = null,
        val error: GenerationError? = null,
    ) : RuntimeEvent
}

fun interface RunTerminalHook {
    suspend fun onTerminal(event: RuntimeEvent.Terminal)
}
