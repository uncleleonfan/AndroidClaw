package com.androidclaw.agent.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class SessionMode { CHAT, TASK }

@Serializable
enum class SessionStatus { IDLE, RUNNING, PAUSED, WAITING_CONFIRM, COMPLETED, FAILED }

@Serializable
enum class TitleSource { AUTO, MANUAL }

@Serializable
enum class MessageRole { USER, ASSISTANT, TOOL }

@Serializable
enum class MessageStatus { PENDING, STREAMING, COMPLETE, STOPPED, FAILED }

@Serializable
enum class RunStatus {
    QUEUED, CONNECTING, STREAMING,
    COMPLETED, STOPPED, FAILED, INTERRUPTED;

    val isActive: Boolean
        get() = this == QUEUED || this == CONNECTING || this == STREAMING

    val isTerminal: Boolean
        get() = !isActive
}

@Serializable
enum class FinishReason { STOP, LENGTH, CONTENT_FILTER, TOOL_CALL, OTHER }

@Serializable
data class TokenUsage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val cachedTokens: Int? = null,
)

@Serializable
data class ModelSnapshot(
    val modelId: String,
    val displayName: String? = null,
    val capabilities: Set<ModelCapability> = emptySet(),
)

@Serializable
data class ContextMeta(
    val memoryRefs: List<String> = emptyList(),
    val usedSummary: Boolean = false,
    val droppedCount: Int = 0,
)

data class Session(
    val id: SessionId,
    val title: String,
    val titleSource: TitleSource = TitleSource.AUTO,
    val titleBaseMessageId: MessageId? = null,
    val mode: SessionMode = SessionMode.CHAT,
    val status: SessionStatus = SessionStatus.IDLE,
    val activeLeafId: MessageId? = null,
    val modelOverride: ModelRef? = null,
    val instructionOverride: String? = null,
    val memoryEnabled: Boolean = false,
    val incognito: Boolean = false,
    val locked: Boolean = false,
    val preview: String = "",
    val pinnedAt: Long? = null,
    val archivedAt: Long? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val lastActivityAt: Long,
) {
    val isPinned: Boolean get() = pinnedAt != null
    val isArchived: Boolean get() = archivedAt != null
}

data class Message(
    val id: MessageId,
    val sessionId: SessionId,
    val parentId: MessageId?,
    val role: MessageRole,
    val status: MessageStatus,
    val content: MessageContent = MessageContent.Empty,
    val plainText: String = "",
    val contextMeta: ContextMeta? = null,
    val modelSnapshot: ModelSnapshot? = null,
    val usage: TokenUsage? = null,
    val error: GenerationError? = null,
    val currentRunId: RunId? = null,
    val createdAt: Long,
    val updatedAt: Long,
    val finishedAt: Long? = null,
)

data class GenerationRun(
    val id: RunId,
    val sessionId: SessionId,
    val assistantMessageId: MessageId,
    val requestMessageId: MessageId,
    val attemptNo: Int,
    val modelId: String,
    val modelDisplayName: String? = null,
    val status: RunStatus,
    val ownerInstanceId: String,
    val cancelRequestedAt: Long? = null,
    val finishReason: FinishReason? = null,
    val error: GenerationError? = null,
    val contentText: String? = null,
    val lastCheckpointSeq: Long = 0,
    val usage: TokenUsage? = null,
    val startedAt: Long,
    val firstTokenAt: Long? = null,
    val finishedAt: Long? = null,
)

data class RollingSummary(
    val sessionId: SessionId,
    val coveredToMessageId: MessageId,
    val summaryText: String,
    val tokenCount: Int,
    val updatedAt: Long,
)

data class SessionDraft(
    val sessionId: SessionId,
    val text: String,
    val attachmentIds: List<AttachmentId> = emptyList(),
    val updatedAt: Long,
)

data class SessionDetailSnapshot(
    val session: Session,
    val messages: List<Message>,
)
