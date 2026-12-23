package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.AttachmentId
import com.androidclaw.agent.core.model.GenerationError
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.GenerationRun
import com.androidclaw.agent.core.model.Message
import com.androidclaw.agent.core.model.MessageContent
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.RollingSummary
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.Session
import com.androidclaw.agent.core.model.SessionDetailSnapshot
import com.androidclaw.agent.core.model.SessionDraft
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.SessionMode
import com.androidclaw.agent.core.model.SessionStatus
import com.androidclaw.agent.core.model.TitleSource
import com.androidclaw.agent.core.port.EditResendCommit
import com.androidclaw.agent.core.port.FinalizeRunCommand
import com.androidclaw.agent.core.port.RegenerateCommit
import com.androidclaw.agent.core.port.RetryCommit
import com.androidclaw.agent.core.port.SendCommit
import com.androidclaw.agent.core.port.SessionFilter
import com.androidclaw.agent.core.port.SessionRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 测试用内存仓库，语义与 Room 实现保持一致。 */
class InMemorySessionRepository : SessionRepository {
    private val mutex = Mutex()
    private val version = MutableStateFlow(0L)
    private val sessions = LinkedHashMap<SessionId, Session>()
    private val messages = LinkedHashMap<MessageId, Message>()
    private val runs = LinkedHashMap<RunId, GenerationRun>()
    private val drafts = LinkedHashMap<SessionId, SessionDraft>()
    private val summaries = LinkedHashMap<SessionId, RollingSummary>()

    private fun bump() {
        version.value += 1
    }

    override fun observeSessions(query: String, filter: SessionFilter): Flow<List<Session>> =
        version.map { querySessions(query, filter) }

    override fun observeSession(sessionId: SessionId): Flow<Session?> =
        version.map { mutex.withLock { sessions[sessionId] } }

    private suspend fun querySessions(query: String, filter: SessionFilter): List<Session> = mutex.withLock {
        val needle = query.trim().lowercase()
        sessions.values.asSequence()
            .filter { session ->
                when (filter) {
                    SessionFilter.ALL -> !session.isArchived
                    SessionFilter.CHAT -> !session.isArchived && session.mode == SessionMode.CHAT
                    SessionFilter.TASK -> !session.isArchived && session.mode == SessionMode.TASK
                    SessionFilter.ARCHIVED -> session.isArchived
                }
            }
            .filter { session ->
                needle.isEmpty() ||
                    session.title.lowercase().contains(needle) ||
                    messages.values.any { it.sessionId == session.id && it.plainText.lowercase().contains(needle) }
            }
            .sortedWith(
                compareBy<Session> { if (it.pinnedAt != null) 0 else 1 }
                    .thenByDescending { it.pinnedAt ?: 0L }
                    .thenByDescending { it.lastActivityAt },
            )
            .toList()
    }

    override suspend fun getSession(sessionId: SessionId): Session? = mutex.withLock { sessions[sessionId] }

    override suspend fun getMessage(messageId: MessageId): Message? = mutex.withLock { messages[messageId] }

    override suspend fun getActiveRun(sessionId: SessionId): GenerationRun? = mutex.withLock {
        runs.values.firstOrNull { it.sessionId == sessionId && it.status.isActive }
    }

    override suspend fun getRun(runId: RunId): GenerationRun? = mutex.withLock { runs[runId] }

    override suspend fun getAttemptCount(assistantMessageId: MessageId): Int = mutex.withLock {
        runs.values.count { it.assistantMessageId == assistantMessageId }
    }

    override suspend fun getActivePath(sessionId: SessionId): List<Message> = mutex.withLock {
        activePathLocked(sessionId)
    }

    private fun activePathLocked(sessionId: SessionId): List<Message> {
        val session = sessions[sessionId] ?: return emptyList()
        val result = ArrayList<Message>()
        val visited = HashSet<MessageId>()
        var cursor = session.activeLeafId
        while (cursor != null && visited.add(cursor)) {
            val msg = messages[cursor] ?: break
            result.add(msg)
            cursor = msg.parentId
        }
        result.reverse()
        return result
    }

    override suspend fun loadSnapshot(sessionId: SessionId): SessionDetailSnapshot? = mutex.withLock {
        val session = sessions[sessionId] ?: return@withLock null
        SessionDetailSnapshot(session, activePathLocked(sessionId))
    }

    override suspend fun getDraft(sessionId: SessionId): SessionDraft? = mutex.withLock { drafts[sessionId] }

    override suspend fun saveDraft(
        sessionId: SessionId,
        text: String,
        attachmentIds: List<AttachmentId>,
        now: Long,
    ) {
        mutex.withLock { drafts[sessionId] = SessionDraft(sessionId, text, attachmentIds, now) }
    }

    override suspend fun deleteDraft(sessionId: SessionId) {
        mutex.withLock { drafts.remove(sessionId) }
    }

    override suspend fun getRollingSummary(sessionId: SessionId): RollingSummary? = mutex.withLock { summaries[sessionId] }

    override suspend fun saveRollingSummary(summary: RollingSummary) {
        mutex.withLock { summaries[summary.sessionId] = summary }
    }

    override suspend fun commitSend(command: SendCommit): Boolean = mutex.withLock {
        if (messages.containsKey(command.userMessageId)) return@withLock false
        if (runs.values.any { it.sessionId == command.sessionId && it.status.isActive }) return@withLock false
        val existing = sessions[command.sessionId]
        val now = command.now
        val parentId = existing?.activeLeafId
        val preview = previewOf(command.text)
        val base = existing ?: Session(
            id = command.sessionId,
            title = command.titleDraft,
            titleSource = TitleSource.AUTO,
            titleBaseMessageId = command.userMessageId,
            mode = SessionMode.CHAT,
            status = SessionStatus.RUNNING,
            modelOverride = command.modelRef,
            createdAt = now,
            updatedAt = now,
            lastActivityAt = now,
        )
        val user = Message(
            id = command.userMessageId,
            sessionId = command.sessionId,
            parentId = parentId,
            role = MessageRole.USER,
            status = MessageStatus.COMPLETE,
            content = MessageContent.text(command.text),
            plainText = command.text,
            createdAt = now,
            updatedAt = now,
            finishedAt = now,
        )
        val assistant = Message(
            id = command.assistantMessageId,
            sessionId = command.sessionId,
            parentId = command.userMessageId,
            role = MessageRole.ASSISTANT,
            status = MessageStatus.PENDING,
            content = command.initialContent ?: MessageContent.Empty,
            currentRunId = command.runId,
            createdAt = now,
            updatedAt = now,
        )
        val run = GenerationRun(
            id = command.runId,
            sessionId = command.sessionId,
            assistantMessageId = command.assistantMessageId,
            requestMessageId = command.userMessageId,
            attemptNo = 1,
            modelId = command.model.modelId,
            modelDisplayName = command.model.displayName,
            status = RunStatus.CONNECTING,
            ownerInstanceId = command.ownerInstanceId,
            startedAt = now,
        )
        sessions[command.sessionId] = base.copy(
            status = SessionStatus.RUNNING,
            activeLeafId = command.assistantMessageId,
            modelOverride = command.modelRef,
            preview = preview,
            updatedAt = now,
            lastActivityAt = now,
        )
        messages[user.id] = user
        messages[assistant.id] = assistant
        runs[run.id] = run
        drafts.remove(command.sessionId)
        bump()
        true
    }

    override suspend fun commitRegenerate(command: RegenerateCommit): Boolean = mutex.withLock {
        val session = sessions[command.sessionId] ?: return@withLock false
        val request = messages[command.requestMessageId] ?: return@withLock false
        if (request.role != MessageRole.USER || request.sessionId != command.sessionId) return@withLock false
        if (runs.values.any { it.sessionId == command.sessionId && it.status.isActive }) return@withLock false
        if (messages.containsKey(command.newAssistantMessageId)) return@withLock false
        val now = command.now
        val assistant = Message(
            id = command.newAssistantMessageId,
            sessionId = command.sessionId,
            parentId = command.requestMessageId,
            role = MessageRole.ASSISTANT,
            status = MessageStatus.PENDING,
            currentRunId = command.runId,
            createdAt = now,
            updatedAt = now,
        )
        val run = GenerationRun(
            id = command.runId,
            sessionId = command.sessionId,
            assistantMessageId = command.newAssistantMessageId,
            requestMessageId = command.requestMessageId,
            attemptNo = 1,
            modelId = command.model.modelId,
            modelDisplayName = command.model.displayName,
            status = RunStatus.CONNECTING,
            ownerInstanceId = command.ownerInstanceId,
            startedAt = now,
        )
        messages[assistant.id] = assistant
        runs[run.id] = run
        sessions[command.sessionId] = session.copy(
            status = SessionStatus.RUNNING,
            activeLeafId = command.newAssistantMessageId,
            modelOverride = command.modelRef,
            preview = previewOf(request.plainText),
            updatedAt = now,
            lastActivityAt = now,
        )
        bump()
        true
    }

    override suspend fun commitEditAndResend(command: EditResendCommit): Boolean = mutex.withLock {
        val session = sessions[command.sessionId] ?: return@withLock false
        val original = messages[command.originalUserMessageId] ?: return@withLock false
        if (original.role != MessageRole.USER || original.sessionId != command.sessionId) return@withLock false
        if (runs.values.any { it.sessionId == command.sessionId && it.status.isActive }) return@withLock false
        if (messages.containsKey(command.newUserMessageId) || messages.containsKey(command.newAssistantMessageId)) {
            return@withLock false
        }
        val now = command.now
        val user = Message(
            id = command.newUserMessageId,
            sessionId = command.sessionId,
            parentId = original.parentId,
            role = MessageRole.USER,
            status = MessageStatus.COMPLETE,
            content = MessageContent.text(command.text),
            plainText = command.text,
            createdAt = now,
            updatedAt = now,
            finishedAt = now,
        )
        val assistant = Message(
            id = command.newAssistantMessageId,
            sessionId = command.sessionId,
            parentId = command.newUserMessageId,
            role = MessageRole.ASSISTANT,
            status = MessageStatus.PENDING,
            currentRunId = command.runId,
            createdAt = now,
            updatedAt = now,
        )
        val run = GenerationRun(
            id = command.runId,
            sessionId = command.sessionId,
            assistantMessageId = command.newAssistantMessageId,
            requestMessageId = command.newUserMessageId,
            attemptNo = 1,
            modelId = command.model.modelId,
            modelDisplayName = command.model.displayName,
            status = RunStatus.CONNECTING,
            ownerInstanceId = command.ownerInstanceId,
            startedAt = now,
        )
        messages[user.id] = user
        messages[assistant.id] = assistant
        runs[run.id] = run
        sessions[command.sessionId] = session.copy(
            status = SessionStatus.RUNNING,
            activeLeafId = command.newAssistantMessageId,
            modelOverride = command.modelRef,
            preview = previewOf(command.text),
            updatedAt = now,
            lastActivityAt = now,
        )
        bump()
        true
    }

    override suspend fun commitRetry(command: RetryCommit): Boolean = mutex.withLock {
        val session = sessions[command.sessionId] ?: return@withLock false
        val message = messages[command.assistantMessageId] ?: return@withLock false
        if (message.role != MessageRole.ASSISTANT || message.sessionId != command.sessionId) return@withLock false
        if (message.status != MessageStatus.FAILED || session.activeLeafId != message.id) return@withLock false
        if (runs.values.any { it.sessionId == command.sessionId && it.status.isActive }) return@withLock false
        if (runs.containsKey(command.newRunId)) return@withLock false
        val request = message.parentId?.let { messages[it] } ?: return@withLock false
        val now = command.now
        val previousAttempt = message.currentRunId?.let { runs[it] }
        if (previousAttempt != null) {
            runs[previousAttempt.id] = previousAttempt.copy(contentText = message.plainText)
        }
        val attemptNo = (runs.values.filter { it.assistantMessageId == message.id }.maxOfOrNull { it.attemptNo } ?: 0) + 1
        val run = GenerationRun(
            id = command.newRunId,
            sessionId = command.sessionId,
            assistantMessageId = message.id,
            requestMessageId = request.id,
            attemptNo = attemptNo,
            modelId = command.model.modelId,
            modelDisplayName = command.model.displayName,
            status = RunStatus.CONNECTING,
            ownerInstanceId = command.ownerInstanceId,
            startedAt = now,
        )
        runs[run.id] = run
        messages[message.id] = message.copy(
            status = MessageStatus.PENDING,
            content = MessageContent.Empty,
            plainText = "",
            error = null,
            usage = null,
            modelSnapshot = command.model,
            currentRunId = command.newRunId,
            updatedAt = now,
            finishedAt = null,
        )
        sessions[command.sessionId] = session.copy(
            status = SessionStatus.RUNNING,
            activeLeafId = message.id,
            modelOverride = command.modelRef,
            preview = previewOf(request.plainText),
            updatedAt = now,
            lastActivityAt = now,
        )
        bump()
        true
    }

    override suspend fun markRunConnecting(runId: RunId, now: Long): Boolean = mutex.withLock {
        val run = runs[runId] ?: return@withLock false
        if (!run.status.isActive) return@withLock false
        runs[runId] = run.copy(status = RunStatus.CONNECTING)
        true
    }

    override suspend fun markRunStreaming(runId: RunId, firstTokenAt: Long): Boolean = mutex.withLock {
        val run = runs[runId] ?: return@withLock false
        if (!run.status.isActive) return@withLock false
        runs[runId] = run.copy(status = RunStatus.STREAMING, firstTokenAt = run.firstTokenAt ?: firstTokenAt)
        val message = messages[run.assistantMessageId]
        if (message != null && message.currentRunId == runId && message.status == MessageStatus.PENDING) {
            messages[message.id] = message.copy(status = MessageStatus.STREAMING, updatedAt = firstTokenAt)
        }
        bump()
        true
    }

    override suspend fun checkpoint(
        runId: RunId,
        assistantMessageId: MessageId,
        content: MessageContent,
        plainText: String,
        seq: Long,
        now: Long,
    ): Boolean = mutex.withLock {
        val run = runs[runId] ?: return@withLock false
        if (!run.status.isActive || run.assistantMessageId != assistantMessageId) return@withLock false
        val message = messages[assistantMessageId] ?: return@withLock false
        if (message.currentRunId != runId) return@withLock false
        messages[assistantMessageId] = message.copy(
            status = MessageStatus.STREAMING,
            content = content,
            plainText = plainText,
            updatedAt = now,
        )
        runs[runId] = run.copy(lastCheckpointSeq = seq)
        bump()
        true
    }

    override suspend fun markCancelRequested(runId: RunId, now: Long) {
        mutex.withLock {
            val run = runs[runId] ?: return@withLock
            if (run.status.isActive) {
                runs[runId] = run.copy(cancelRequestedAt = run.cancelRequestedAt ?: now)
            }
        }
    }

    override suspend fun finalizeRun(command: FinalizeRunCommand): Boolean = mutex.withLock {
        if (!command.status.isTerminal) return@withLock false
        val run = runs[command.runId] ?: return@withLock false
        if (!run.status.isActive) return@withLock false
        if (run.sessionId != command.sessionId || run.assistantMessageId != command.assistantMessageId) return@withLock false
        val message = messages[command.assistantMessageId] ?: return@withLock false
        if (message.currentRunId != command.runId) return@withLock false
        val now = command.now
        val messageStatus = when (command.status) {
            RunStatus.COMPLETED -> MessageStatus.COMPLETE
            RunStatus.STOPPED -> MessageStatus.STOPPED
            RunStatus.FAILED, RunStatus.INTERRUPTED -> MessageStatus.FAILED
            else -> return@withLock false
        }
        runs[command.runId] = run.copy(
            status = command.status,
            finishReason = command.finishReason,
            error = command.error,
            usage = command.usage,
            contentText = command.plainText.ifBlank { run.contentText },
            finishedAt = now,
        )
        messages[command.assistantMessageId] = message.copy(
            status = messageStatus,
            content = command.content,
            plainText = command.plainText,
            error = command.error,
            usage = command.usage,
            finishedAt = now,
            updatedAt = now,
        )
        val session = sessions[command.sessionId] ?: return@withLock false
        sessions[command.sessionId] = session.copy(
            status = if (command.status == RunStatus.FAILED) SessionStatus.FAILED else SessionStatus.IDLE,
            preview = command.plainText.ifBlank { session.preview }.let(::previewOf),
            updatedAt = now,
            lastActivityAt = now,
        )
        bump()
        true
    }

    override suspend fun renameSession(sessionId: SessionId, title: String, now: Long): Boolean = mutex.withLock {
        val session = sessions[sessionId] ?: return@withLock false
        sessions[sessionId] = session.copy(
            title = title.trim(),
            titleSource = TitleSource.MANUAL,
            updatedAt = now,
        )
        bump()
        true
    }

    override suspend fun setPinned(sessionId: SessionId, pinned: Boolean, now: Long): Boolean = mutex.withLock {
        val session = sessions[sessionId] ?: return@withLock false
        sessions[sessionId] = session.copy(pinnedAt = if (pinned) now else null, updatedAt = now)
        bump()
        true
    }

    override suspend fun setArchived(sessionId: SessionId, archived: Boolean, now: Long): Boolean = mutex.withLock {
        val session = sessions[sessionId] ?: return@withLock false
        sessions[sessionId] = session.copy(archivedAt = if (archived) now else null, updatedAt = now)
        bump()
        true
    }

    override suspend fun setModelOverride(sessionId: SessionId, modelRef: ModelRef?, now: Long): Boolean = mutex.withLock {
        val session = sessions[sessionId] ?: return@withLock false
        sessions[sessionId] = session.copy(modelOverride = modelRef, updatedAt = now)
        bump()
        true
    }

    override suspend fun deleteSession(sessionId: SessionId): Boolean = mutex.withLock {
        val removed = sessions.remove(sessionId) != null
        if (removed) {
            messages.values.removeAll { it.sessionId == sessionId }
            runs.values.removeAll { it.sessionId == sessionId }
            drafts.remove(sessionId)
            summaries.remove(sessionId)
            bump()
        }
        removed
    }

    override suspend fun updateAutoTitle(
        sessionId: SessionId,
        title: String,
        baseMessageId: MessageId,
        now: Long,
    ): Boolean = mutex.withLock {
        val session = sessions[sessionId] ?: return@withLock false
        if (session.titleSource != TitleSource.AUTO) return@withLock false
        sessions[sessionId] = session.copy(
            title = title,
            titleBaseMessageId = baseMessageId,
            updatedAt = now,
        )
        bump()
        true
    }

    override suspend fun recoverInterruptedRuns(currentInstanceId: String, now: Long): Int = mutex.withLock {
        var count = 0
        val activeRuns = runs.values.filter { it.status.isActive && it.ownerInstanceId != currentInstanceId }
        for (run in activeRuns) {
            val message = messages[run.assistantMessageId] ?: continue
            val session = sessions[run.sessionId] ?: continue
            val wasCancelled = run.cancelRequestedAt != null
            val runStatus = if (wasCancelled) RunStatus.STOPPED else RunStatus.INTERRUPTED
            val error = if (wasCancelled) null else GenerationError(
                code = GenerationErrorCode.PROCESS_INTERRUPTED,
                retryable = true,
            )
            val msgStatus = if (wasCancelled) MessageStatus.STOPPED else MessageStatus.FAILED
            runs[run.id] = run.copy(status = runStatus, finishedAt = now, error = error)
            messages[message.id] = message.copy(
                status = msgStatus,
                error = error,
                finishedAt = now,
                updatedAt = now,
            )
            sessions[run.sessionId] = session.copy(
                status = if (wasCancelled) SessionStatus.IDLE else SessionStatus.FAILED,
                updatedAt = now,
                lastActivityAt = now,
            )
            count++
        }
        if (count > 0) bump()
        count
    }

    private fun previewOf(text: String): String = text.replace(Regex("\\s+"), " ").trim().take(160)
}
