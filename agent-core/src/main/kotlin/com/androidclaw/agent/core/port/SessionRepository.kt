package com.androidclaw.agent.core.port

import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.GenerationError
import com.androidclaw.agent.core.model.GenerationRun
import com.androidclaw.agent.core.model.Message
import com.androidclaw.agent.core.model.MessageContent
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelSnapshot
import com.androidclaw.agent.core.model.RollingSummary
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.Session
import com.androidclaw.agent.core.model.SessionDetailSnapshot
import com.androidclaw.agent.core.model.SessionDraft
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.TokenUsage
import kotlinx.coroutines.flow.Flow

enum class SessionFilter { ALL, CHAT, TASK, ARCHIVED }

data class SendCommit(
    val sessionId: SessionId,
    val userMessageId: MessageId,
    val assistantMessageId: MessageId,
    val runId: RunId,
    val text: String,
    val titleDraft: String,
    val modelRef: ModelRef?,
    val model: ModelSnapshot,
    val ownerInstanceId: String,
    val now: Long,
    /** 任务型消息可在创建时写入 TaskCard 等内容块；普通聊天为 null。 */
    val initialContent: MessageContent? = null,
)

data class RegenerateCommit(
    val sessionId: SessionId,
    val requestMessageId: MessageId,
    val newAssistantMessageId: MessageId,
    val runId: RunId,
    val modelRef: ModelRef?,
    val model: ModelSnapshot,
    val ownerInstanceId: String,
    val now: Long,
)

data class EditResendCommit(
    val sessionId: SessionId,
    val originalUserMessageId: MessageId,
    val newUserMessageId: MessageId,
    val newAssistantMessageId: MessageId,
    val runId: RunId,
    val text: String,
    val modelRef: ModelRef?,
    val model: ModelSnapshot,
    val ownerInstanceId: String,
    val now: Long,
)

data class RetryCommit(
    val sessionId: SessionId,
    val assistantMessageId: MessageId,
    val newRunId: RunId,
    val modelRef: ModelRef?,
    val model: ModelSnapshot,
    val ownerInstanceId: String,
    val now: Long,
)

data class FinalizeRunCommand(
    val runId: RunId,
    val sessionId: SessionId,
    val assistantMessageId: MessageId,
    val status: RunStatus,
    val content: MessageContent,
    val plainText: String,
    val finishReason: FinishReason?,
    val usage: TokenUsage?,
    val error: GenerationError?,
    val now: Long,
)

/**
 * 会话领域端口。事务性命令（commitSend/commitRegenerate/...）必须在单个数据库事务中完成，
 * 并通过条件更新/唯一约束保证「每会话最多一个活跃 run」和终态单调。
 */
interface SessionRepository {
    fun observeSessions(query: String, filter: SessionFilter): Flow<List<Session>>
    fun observeSession(sessionId: SessionId): Flow<Session?>

    suspend fun getSession(sessionId: SessionId): Session?
    suspend fun getMessage(messageId: MessageId): Message?
    suspend fun getActiveRun(sessionId: SessionId): GenerationRun?
    suspend fun getRun(runId: RunId): GenerationRun?
    suspend fun getAttemptCount(assistantMessageId: MessageId): Int

    /** 当前活跃分支根到叶子的消息序列；会话不存在返回空列表。 */
    suspend fun getActivePath(sessionId: SessionId): List<Message>
    suspend fun loadSnapshot(sessionId: SessionId): SessionDetailSnapshot?

    suspend fun getDraft(sessionId: SessionId): SessionDraft?
    suspend fun saveDraft(sessionId: SessionId, text: String, attachmentIds: List<com.androidclaw.agent.core.model.AttachmentId>, now: Long)
    suspend fun deleteDraft(sessionId: SessionId)

    suspend fun getRollingSummary(sessionId: SessionId): RollingSummary?
    suspend fun saveRollingSummary(summary: RollingSummary)

    suspend fun commitSend(command: SendCommit): Boolean
    suspend fun commitRegenerate(command: RegenerateCommit): Boolean
    suspend fun commitEditAndResend(command: EditResendCommit): Boolean
    suspend fun commitRetry(command: RetryCommit): Boolean

    suspend fun markRunConnecting(runId: RunId, now: Long): Boolean
    suspend fun markRunStreaming(runId: RunId, firstTokenAt: Long): Boolean
    suspend fun checkpoint(
        runId: RunId,
        assistantMessageId: MessageId,
        content: MessageContent,
        plainText: String,
        seq: Long,
        now: Long,
    ): Boolean
    suspend fun markCancelRequested(runId: RunId, now: Long)
    suspend fun finalizeRun(command: FinalizeRunCommand): Boolean

    suspend fun renameSession(sessionId: SessionId, title: String, now: Long): Boolean
    suspend fun setPinned(sessionId: SessionId, pinned: Boolean, now: Long): Boolean
    suspend fun setArchived(sessionId: SessionId, archived: Boolean, now: Long): Boolean
    suspend fun setModelOverride(sessionId: SessionId, modelRef: ModelRef?, now: Long): Boolean
    suspend fun deleteSession(sessionId: SessionId): Boolean
    suspend fun updateAutoTitle(sessionId: SessionId, title: String, baseMessageId: MessageId, now: Long): Boolean

    /** 把非当前进程拥有的活跃 run 标记为 STOPPED / INTERRUPTED；返回处理条数。 */
    suspend fun recoverInterruptedRuns(currentInstanceId: String, now: Long): Int
}
