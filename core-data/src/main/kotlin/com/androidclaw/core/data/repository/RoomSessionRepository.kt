package com.androidclaw.core.data.repository

import android.database.sqlite.SQLiteConstraintException
import androidx.room.withTransaction
import com.androidclaw.agent.core.model.AttachmentId
import com.androidclaw.agent.core.model.ContextMeta
import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.GenerationError
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.GenerationRun
import com.androidclaw.agent.core.model.Message
import com.androidclaw.agent.core.model.MessageContent
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelSnapshot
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
import com.androidclaw.agent.core.model.TokenUsage
import com.androidclaw.agent.core.port.EditResendCommit
import com.androidclaw.agent.core.port.FinalizeRunCommand
import com.androidclaw.agent.core.port.RegenerateCommit
import com.androidclaw.agent.core.port.RetryCommit
import com.androidclaw.agent.core.port.SendCommit
import com.androidclaw.agent.core.port.SessionFilter
import com.androidclaw.agent.core.port.SessionRepository
import com.androidclaw.core.data.db.ClawDatabase
import com.androidclaw.core.data.db.GenerationRunEntity
import com.androidclaw.core.data.db.MessageEntity
import com.androidclaw.core.data.db.RollingSummaryEntity
import com.androidclaw.core.data.db.SessionDraftEntity
import com.androidclaw.core.data.db.SessionEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

private val JSON = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
}

private val WHITESPACE = Regex("\\s+")

/**
 * Room 实现的会话仓库。所有多表写入均在单个事务中完成，终态通过条件更新保证单调。
 * 单会话单活跃 run 除引擎互斥外，还由 generation_runs.active_slot 唯一索引兜底。
 */
class RoomSessionRepository(private val db: ClawDatabase) : SessionRepository {
    private val sessionDao = db.sessionDao()
    private val messageDao = db.messageDao()
    private val runDao = db.generationRunDao()
    private val draftDao = db.sessionDraftDao()
    private val summaryDao = db.rollingSummaryDao()

    override fun observeSessions(query: String, filter: SessionFilter): Flow<List<Session>> =
        sessionDao.observeSessions(filter.name, searchPattern(query)).map { rows ->
            rows.map { it.toDomain() }
        }

    override fun observeSession(sessionId: SessionId): Flow<Session?> =
        sessionDao.observeSession(sessionId.value).map { it?.toDomain() }

    override suspend fun getSession(sessionId: SessionId): Session? =
        sessionDao.getSession(sessionId.value)?.toDomain()

    override suspend fun getMessage(messageId: MessageId): Message? =
        messageDao.getMessage(messageId.value)?.toDomain()

    override suspend fun getActiveRun(sessionId: SessionId): GenerationRun? =
        runDao.getActiveRun(sessionId.value)?.toDomain()

    override suspend fun getRun(runId: RunId): GenerationRun? =
        runDao.getRun(runId.value)?.toDomain()

    override suspend fun getAttemptCount(assistantMessageId: MessageId): Int =
        runDao.getAttemptCount(assistantMessageId.value)

    override suspend fun getActivePath(sessionId: SessionId): List<Message> = db.withTransaction {
        val session = sessionDao.getSession(sessionId.value) ?: return@withTransaction emptyList()
        activePathLocked(sessionId.value, session.activeLeafId)
    }

    override suspend fun loadSnapshot(sessionId: SessionId): SessionDetailSnapshot? = db.withTransaction {
        val session = sessionDao.getSession(sessionId.value)?.toDomain() ?: return@withTransaction null
        SessionDetailSnapshot(
            session = session,
            messages = activePathLocked(sessionId.value, session.activeLeafId?.value),
        )
    }

    override suspend fun getDraft(sessionId: SessionId): SessionDraft? =
        draftDao.getDraft(sessionId.value)?.let { entity ->
            val attachmentIds = runCatching {
                JSON.decodeFromString(ListSerializer(AttachmentId.serializer()), entity.attachmentIdsJson)
            }.getOrDefault(emptyList())
            SessionDraft(
                sessionId = SessionId(entity.sessionId),
                text = entity.text,
                attachmentIds = attachmentIds,
                updatedAt = entity.updatedAt,
            )
        }

    override suspend fun saveDraft(
        sessionId: SessionId,
        text: String,
        attachmentIds: List<AttachmentId>,
        now: Long,
    ) {
        draftDao.upsert(
            SessionDraftEntity(
                sessionId = sessionId.value,
                text = text,
                attachmentIdsJson = JSON.encodeToString(ListSerializer(AttachmentId.serializer()), attachmentIds),
                updatedAt = now,
            ),
        )
    }

    override suspend fun deleteDraft(sessionId: SessionId) {
        draftDao.delete(sessionId.value)
    }

    override suspend fun getRollingSummary(sessionId: SessionId): RollingSummary? =
        summaryDao.getSummary(sessionId.value)?.let { entity ->
            RollingSummary(
                sessionId = SessionId(entity.sessionId),
                coveredToMessageId = MessageId(entity.coveredToMessageId),
                summaryText = entity.summaryText,
                tokenCount = entity.tokenCount,
                updatedAt = entity.updatedAt,
            )
        }

    override suspend fun saveRollingSummary(summary: RollingSummary) {
        summaryDao.upsert(
            RollingSummaryEntity(
                sessionId = summary.sessionId.value,
                coveredToMessageId = summary.coveredToMessageId.value,
                summaryText = summary.summaryText,
                tokenCount = summary.tokenCount,
                updatedAt = summary.updatedAt,
            ),
        )
    }

    override suspend fun commitSend(command: SendCommit): Boolean = guardConstraint {
        db.withTransaction {
            if (messageDao.getMessage(command.userMessageId.value) != null) return@withTransaction false
            if (runDao.getActiveRun(command.sessionId.value) != null) return@withTransaction false
            val existing = sessionDao.getSession(command.sessionId.value)
            val now = command.now
            val preview = previewOf(command.text)
            val base = existing?.toDomain() ?: Session(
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
                parentId = existing?.activeLeafId?.let(::MessageId),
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
                modelSnapshot = command.model,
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
            val updatedSession = base.copy(
                status = SessionStatus.RUNNING,
                activeLeafId = command.assistantMessageId,
                modelOverride = command.modelRef,
                preview = preview,
                updatedAt = now,
                lastActivityAt = now,
            )
            if (existing == null) {
                sessionDao.insert(updatedSession.toEntity())
            } else {
                sessionDao.update(updatedSession.toEntity())
            }
            messageDao.insert(user.toEntity())
            messageDao.insert(assistant.toEntity())
            runDao.insert(run.toEntity())
            draftDao.delete(command.sessionId.value)
            true
        }
    }

    override suspend fun commitRegenerate(command: RegenerateCommit): Boolean = guardConstraint {
        db.withTransaction {
            val session = sessionDao.getSession(command.sessionId.value)?.toDomain()
                ?: return@withTransaction false
            val request = messageDao.getMessage(command.requestMessageId.value)?.toDomain()
                ?: return@withTransaction false
            if (request.role != MessageRole.USER || request.sessionId != command.sessionId) {
                return@withTransaction false
            }
            if (runDao.getActiveRun(command.sessionId.value) != null) return@withTransaction false
            if (messageDao.getMessage(command.newAssistantMessageId.value) != null) return@withTransaction false
            val now = command.now
            val assistant = Message(
                id = command.newAssistantMessageId,
                sessionId = command.sessionId,
                parentId = command.requestMessageId,
                role = MessageRole.ASSISTANT,
                status = MessageStatus.PENDING,
                modelSnapshot = command.model,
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
            messageDao.insert(assistant.toEntity())
            runDao.insert(run.toEntity())
            sessionDao.update(
                session.copy(
                    status = SessionStatus.RUNNING,
                    activeLeafId = command.newAssistantMessageId,
                    modelOverride = command.modelRef,
                    preview = previewOf(request.plainText),
                    updatedAt = now,
                    lastActivityAt = now,
                ).toEntity(),
            )
            true
        }
    }

    override suspend fun commitEditAndResend(command: EditResendCommit): Boolean = guardConstraint {
        db.withTransaction {
            val session = sessionDao.getSession(command.sessionId.value)?.toDomain()
                ?: return@withTransaction false
            val original = messageDao.getMessage(command.originalUserMessageId.value)?.toDomain()
                ?: return@withTransaction false
            if (original.role != MessageRole.USER || original.sessionId != command.sessionId) {
                return@withTransaction false
            }
            if (runDao.getActiveRun(command.sessionId.value) != null) return@withTransaction false
            if (messageDao.getMessage(command.newUserMessageId.value) != null ||
                messageDao.getMessage(command.newAssistantMessageId.value) != null
            ) {
                return@withTransaction false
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
                modelSnapshot = command.model,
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
            messageDao.insert(user.toEntity())
            messageDao.insert(assistant.toEntity())
            runDao.insert(run.toEntity())
            sessionDao.update(
                session.copy(
                    status = SessionStatus.RUNNING,
                    activeLeafId = command.newAssistantMessageId,
                    modelOverride = command.modelRef,
                    preview = previewOf(command.text),
                    updatedAt = now,
                    lastActivityAt = now,
                ).toEntity(),
            )
            true
        }
    }

    override suspend fun commitRetry(command: RetryCommit): Boolean = guardConstraint {
        db.withTransaction {
            val session = sessionDao.getSession(command.sessionId.value)?.toDomain()
                ?: return@withTransaction false
            val message = messageDao.getMessage(command.assistantMessageId.value)?.toDomain()
                ?: return@withTransaction false
            if (message.role != MessageRole.ASSISTANT || message.sessionId != command.sessionId) {
                return@withTransaction false
            }
            if (message.status != MessageStatus.FAILED || session.activeLeafId != message.id) {
                return@withTransaction false
            }
            if (runDao.getActiveRun(command.sessionId.value) != null) return@withTransaction false
            if (runDao.getRun(command.newRunId.value) != null) return@withTransaction false
            val request = message.parentId?.let { parent ->
                messageDao.getMessage(parent.value)?.toDomain()
            } ?: return@withTransaction false
            val now = command.now
            message.currentRunId?.let { previousRunId ->
                runDao.updateContentText(previousRunId.value, message.plainText)
            }
            val attemptNo = runDao.maxAttemptNo(message.id.value) + 1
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
            runDao.insert(run.toEntity())
            messageDao.resetForRetry(
                id = message.id.value,
                runId = command.newRunId.value,
                emptyContentJson = JSON.encodeToString(MessageContent.serializer(), MessageContent.Empty),
                modelSnapshotJson = JSON.encodeToString(ModelSnapshot.serializer(), command.model),
                now = now,
            )
            sessionDao.update(
                session.copy(
                    status = SessionStatus.RUNNING,
                    activeLeafId = message.id,
                    modelOverride = command.modelRef,
                    preview = previewOf(request.plainText),
                    updatedAt = now,
                    lastActivityAt = now,
                ).toEntity(),
            )
            true
        }
    }

    override suspend fun markRunConnecting(runId: RunId, now: Long): Boolean =
        runDao.markConnecting(runId.value) == 1

    override suspend fun markRunStreaming(runId: RunId, firstTokenAt: Long): Boolean = db.withTransaction {
        val run = runDao.getRun(runId.value)?.toDomain() ?: return@withTransaction false
        if (!run.status.isActive) return@withTransaction false
        if (runDao.markStreaming(runId.value, firstTokenAt) == 0) return@withTransaction false
        messageDao.markStreaming(run.assistantMessageId.value, runId.value, firstTokenAt)
        true
    }

    override suspend fun checkpoint(
        runId: RunId,
        assistantMessageId: MessageId,
        content: MessageContent,
        plainText: String,
        seq: Long,
        now: Long,
    ): Boolean = db.withTransaction {
        val run = runDao.getRun(runId.value)?.toDomain() ?: return@withTransaction false
        if (!run.status.isActive || run.assistantMessageId != assistantMessageId) {
            return@withTransaction false
        }
        val message = messageDao.getMessage(assistantMessageId.value) ?: return@withTransaction false
        if (message.currentRunId != runId.value) return@withTransaction false
        val contentJson = JSON.encodeToString(MessageContent.serializer(), content)
        if (messageDao.checkpoint(assistantMessageId.value, runId.value, contentJson, plainText, now) == 0) {
            return@withTransaction false
        }
        if (runDao.updateCheckpointSeq(runId.value, assistantMessageId.value, seq) == 0) {
            return@withTransaction false
        }
        true
    }

    override suspend fun markCancelRequested(runId: RunId, now: Long) {
        runDao.markCancelRequested(runId.value, now)
    }

    override suspend fun finalizeRun(command: FinalizeRunCommand): Boolean {
        if (!command.status.isTerminal) return false
        return guardConstraint {
            db.withTransaction {
                val run = runDao.getRun(command.runId.value)?.toDomain()
                    ?: return@withTransaction false
                if (!run.status.isActive) return@withTransaction false
                if (run.sessionId != command.sessionId || run.assistantMessageId != command.assistantMessageId) {
                    return@withTransaction false
                }
                val message = messageDao.getMessage(command.assistantMessageId.value)?.toDomain()
                    ?: return@withTransaction false
                if (message.currentRunId != command.runId) return@withTransaction false
                val session = sessionDao.getSession(command.sessionId.value)?.toDomain()
                    ?: return@withTransaction false
                val messageStatus = when (command.status) {
                    RunStatus.COMPLETED -> MessageStatus.COMPLETE
                    RunStatus.STOPPED -> MessageStatus.STOPPED
                    RunStatus.FAILED, RunStatus.INTERRUPTED -> MessageStatus.FAILED
                    else -> return@withTransaction false
                }
                val errorJson = command.error?.let {
                    JSON.encodeToString(GenerationError.serializer(), it)
                }
                val usageJson = command.usage?.let {
                    JSON.encodeToString(TokenUsage.serializer(), it)
                }
                val contentText = command.plainText.ifBlank { run.contentText }
                val finalized = runDao.finalize(
                    id = run.id.value,
                    status = command.status.name,
                    finishReason = command.finishReason?.name,
                    errorJson = errorJson,
                    contentText = contentText,
                    promptTokens = command.usage?.promptTokens,
                    completionTokens = command.usage?.completionTokens,
                    cachedTokens = command.usage?.cachedTokens,
                    now = command.now,
                )
                if (finalized == 0) return@withTransaction false
                val contentJson = JSON.encodeToString(MessageContent.serializer(), command.content)
                val updatedMessage = messageDao.finalize(
                    id = message.id.value,
                    runId = command.runId.value,
                    status = messageStatus.name,
                    contentJson = contentJson,
                    plainText = command.plainText,
                    errorJson = errorJson,
                    usageJson = usageJson,
                    now = command.now,
                )
                if (updatedMessage == 0) return@withTransaction false
                val newPreview = previewOf(command.plainText.ifBlank { session.preview })
                sessionDao.update(
                    session.copy(
                        status = if (command.status == RunStatus.FAILED) SessionStatus.FAILED else SessionStatus.IDLE,
                        preview = newPreview,
                        updatedAt = command.now,
                        lastActivityAt = command.now,
                    ).toEntity(),
                )
                true
            }
        }
    }

    override suspend fun renameSession(sessionId: SessionId, title: String, now: Long): Boolean =
        sessionDao.rename(sessionId.value, title.trim(), now) > 0

    override suspend fun setPinned(sessionId: SessionId, pinned: Boolean, now: Long): Boolean =
        sessionDao.setPinned(sessionId.value, if (pinned) now else null, now) > 0

    override suspend fun setArchived(sessionId: SessionId, archived: Boolean, now: Long): Boolean =
        sessionDao.setArchived(sessionId.value, if (archived) now else null, now) > 0

    override suspend fun setModelOverride(sessionId: SessionId, modelRef: ModelRef?, now: Long): Boolean {
        val json = modelRef?.let { JSON.encodeToString(ModelRef.serializer(), it) }
        return sessionDao.setModelOverride(sessionId.value, json, now) > 0
    }

    override suspend fun deleteSession(sessionId: SessionId): Boolean = db.withTransaction {
        val removed = sessionDao.delete(sessionId.value) > 0
        if (removed) draftDao.delete(sessionId.value)
        removed
    }

    override suspend fun updateAutoTitle(
        sessionId: SessionId,
        title: String,
        baseMessageId: MessageId,
        now: Long,
    ): Boolean = sessionDao.updateAutoTitle(sessionId.value, title, baseMessageId.value, now) > 0

    override suspend fun recoverInterruptedRuns(currentInstanceId: String, now: Long): Int = db.withTransaction {
        var count = 0
        for (runEntity in runDao.activeRunsNotOwnedBy(currentInstanceId)) {
            val messageEntity = messageDao.getMessage(runEntity.assistantMessageId) ?: continue
            val sessionEntity = sessionDao.getSession(runEntity.sessionId) ?: continue
            val wasCancelled = runEntity.cancelRequestedAt != null
            val runStatus = if (wasCancelled) RunStatus.STOPPED else RunStatus.INTERRUPTED
            val error = if (wasCancelled) {
                null
            } else {
                GenerationError(code = GenerationErrorCode.PROCESS_INTERRUPTED, retryable = true)
            }
            val errorJson = error?.let { JSON.encodeToString(GenerationError.serializer(), it) }
            val messageStatus = if (wasCancelled) MessageStatus.STOPPED else MessageStatus.FAILED
            if (runDao.markRecovered(runEntity.id, runStatus.name, errorJson, now) == 0) continue
            messageDao.update(
                messageEntity.copy(
                    status = messageStatus.name,
                    errorJson = errorJson,
                    finishedAt = now,
                    updatedAt = now,
                ),
            )
            sessionDao.update(
                sessionEntity.toDomain().copy(
                    status = if (wasCancelled) SessionStatus.IDLE else SessionStatus.FAILED,
                    updatedAt = now,
                    lastActivityAt = now,
                ).toEntity(),
            )
            count++
        }
        count
    }

    private suspend fun activePathLocked(sessionId: String, leafId: String?): List<Message> {
        if (leafId == null) return emptyList()
        return messageDao.activePath(sessionId, leafId).map { it.toDomain() }
    }

    private suspend fun guardConstraint(block: suspend () -> Boolean): Boolean = try {
        block()
    } catch (_: SQLiteConstraintException) {
        false
    }

    private fun previewOf(text: String): String = text.replace(WHITESPACE, " ").trim().take(160)

    private fun searchPattern(query: String): String {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return ""
        val escaped = buildString(trimmed.length + 8) {
            for (ch in trimmed) {
                if (ch == '!' || ch == '%' || ch == '_') append('!')
                append(ch)
            }
        }
        return "%$escaped%"
    }
}

private inline fun <reified E : Enum<E>> parseEnum(raw: String, default: E): E =
    runCatching { enumValueOf<E>(raw) }.getOrDefault(default)

private inline fun <reified E : Enum<E>> parseEnumOrNull(raw: String?): E? =
    raw?.let { runCatching { enumValueOf<E>(it) }.getOrNull() }

private fun SessionEntity.toDomain(): Session = Session(
    id = SessionId(id),
    title = title,
    titleSource = parseEnum(titleSource, TitleSource.AUTO),
    titleBaseMessageId = titleBaseMessageId?.let(::MessageId),
    mode = parseEnum(mode, SessionMode.CHAT),
    status = parseEnum(status, SessionStatus.IDLE),
    activeLeafId = activeLeafId?.let(::MessageId),
    modelOverride = modelOverrideJson?.let { raw ->
        runCatching { JSON.decodeFromString(ModelRef.serializer(), raw) }.getOrNull()
    },
    instructionOverride = instructionOverride,
    memoryEnabled = memoryEnabled,
    incognito = incognito,
    locked = locked,
    preview = preview,
    pinnedAt = pinnedAt,
    archivedAt = archivedAt,
    createdAt = createdAt,
    updatedAt = updatedAt,
    lastActivityAt = lastActivityAt,
)

private fun Session.toEntity(): SessionEntity = SessionEntity(
    id = id.value,
    title = title,
    titleSource = titleSource.name,
    titleBaseMessageId = titleBaseMessageId?.value,
    mode = mode.name,
    status = status.name,
    activeLeafId = activeLeafId?.value,
    modelOverrideJson = modelOverride?.let { JSON.encodeToString(ModelRef.serializer(), it) },
    instructionOverride = instructionOverride,
    memoryEnabled = memoryEnabled,
    incognito = incognito,
    locked = locked,
    preview = preview,
    pinnedAt = pinnedAt,
    archivedAt = archivedAt,
    createdAt = createdAt,
    updatedAt = updatedAt,
    lastActivityAt = lastActivityAt,
)

private fun MessageEntity.toDomain(): Message {
    val decodedContent = runCatching {
        JSON.decodeFromString(MessageContent.serializer(), contentJson)
    }.getOrNull() ?: if (plainText.isEmpty()) {
        MessageContent.Empty
    } else {
        MessageContent.text(plainText)
    }
    return Message(
        id = MessageId(id),
        sessionId = SessionId(sessionId),
        parentId = parentId?.let(::MessageId),
        role = parseEnum(role, MessageRole.ASSISTANT),
        status = parseEnum(status, MessageStatus.FAILED),
        content = decodedContent,
        plainText = plainText,
        contextMeta = contextMetaJson?.let { raw ->
            runCatching { JSON.decodeFromString(ContextMeta.serializer(), raw) }.getOrNull()
        },
        modelSnapshot = modelSnapshotJson?.let { raw ->
            runCatching { JSON.decodeFromString(ModelSnapshot.serializer(), raw) }.getOrNull()
        },
        usage = usageJson?.let { raw ->
            runCatching { JSON.decodeFromString(TokenUsage.serializer(), raw) }.getOrNull()
        },
        error = errorJson?.let { raw ->
            runCatching { JSON.decodeFromString(GenerationError.serializer(), raw) }.getOrNull()
        },
        currentRunId = currentRunId?.let(::RunId),
        createdAt = createdAt,
        updatedAt = updatedAt,
        finishedAt = finishedAt,
    )
}

private fun Message.toEntity(): MessageEntity = MessageEntity(
    id = id.value,
    sessionId = sessionId.value,
    parentId = parentId?.value,
    role = role.name,
    status = status.name,
    contentJson = JSON.encodeToString(MessageContent.serializer(), content),
    plainText = plainText,
    contextMetaJson = contextMeta?.let { JSON.encodeToString(ContextMeta.serializer(), it) },
    modelSnapshotJson = modelSnapshot?.let { JSON.encodeToString(ModelSnapshot.serializer(), it) },
    usageJson = usage?.let { JSON.encodeToString(TokenUsage.serializer(), it) },
    errorJson = error?.let { JSON.encodeToString(GenerationError.serializer(), it) },
    currentRunId = currentRunId?.value,
    createdAt = createdAt,
    updatedAt = updatedAt,
    finishedAt = finishedAt,
)

private fun GenerationRunEntity.toDomain(): GenerationRun {
    val decodedUsage = if (promptTokens != null || completionTokens != null || cachedTokens != null) {
        TokenUsage(
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cachedTokens = cachedTokens,
        )
    } else {
        null
    }
    return GenerationRun(
        id = RunId(id),
        sessionId = SessionId(sessionId),
        assistantMessageId = MessageId(assistantMessageId),
        requestMessageId = MessageId(requestMessageId),
        attemptNo = attemptNo,
        modelId = modelId,
        modelDisplayName = modelDisplayName,
        status = parseEnum(status, RunStatus.INTERRUPTED),
        ownerInstanceId = ownerInstanceId,
        cancelRequestedAt = cancelRequestedAt,
        finishReason = parseEnumOrNull<FinishReason>(finishReason),
        error = errorJson?.let { raw ->
            runCatching { JSON.decodeFromString(GenerationError.serializer(), raw) }.getOrNull()
        },
        contentText = contentText,
        lastCheckpointSeq = lastCheckpointSeq,
        usage = decodedUsage,
        startedAt = startedAt,
        firstTokenAt = firstTokenAt,
        finishedAt = finishedAt,
    )
}

private fun GenerationRun.toEntity(): GenerationRunEntity = GenerationRunEntity(
    id = id.value,
    sessionId = sessionId.value,
    assistantMessageId = assistantMessageId.value,
    requestMessageId = requestMessageId.value,
    attemptNo = attemptNo,
    modelId = modelId,
    modelDisplayName = modelDisplayName,
    status = status.name,
    ownerInstanceId = ownerInstanceId,
    activeSlot = if (status.isActive) sessionId.value else null,
    cancelRequestedAt = cancelRequestedAt,
    finishReason = finishReason?.name,
    errorJson = error?.let { JSON.encodeToString(GenerationError.serializer(), it) },
    contentText = contentText,
    lastCheckpointSeq = lastCheckpointSeq,
    promptTokens = usage?.promptTokens,
    completionTokens = usage?.completionTokens,
    cachedTokens = usage?.cachedTokens,
    startedAt = startedAt,
    firstTokenAt = firstTokenAt,
    finishedAt = finishedAt,
)
