package com.androidclaw.feature.session

import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.agent.core.model.RunSnapshot
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.RuntimeEvent
import com.androidclaw.agent.core.model.Session
import com.androidclaw.agent.core.model.SessionDetailSnapshot

class SessionReducer {
    fun reduce(state: SessionUiState, action: SessionAction): ReduceResult = when (action) {
        is SessionAction.FromUi -> reduceIntent(state, action.intent, action.meta)
        is SessionAction.RunSnapshotArrived -> reduceSnapshot(state, action.snapshot)
        is SessionAction.RunTerminal -> reduceTerminal(state, action.event)
        is SessionAction.HeaderObserved -> reduceHeader(state, action.session)
        is SessionAction.PathLoaded -> reducePath(state, action.snapshot)
        is SessionAction.PathLoadFailed -> if (state.messages.isEmpty()) {
            ReduceResult(
                state.copy(
                    phase = LoadPhase.FAILED,
                    loadError = UiError(action.message),
                    hydrated = false,
                ),
            )
        } else {
            ReduceResult(
                state.copy(notice = NoticeUi(action.message)),
                listOf(SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar(action.message))),
            )
        }

        is SessionAction.ReadinessResolved -> reduceReadiness(state, action)
        SessionAction.ConfigChanged -> ReduceResult(
            state,
            listOf(SessionUiCommand.ResolveReadiness(state.modelOverride)),
        )

        is SessionAction.CommandAccepted -> {
            if (state.pendingSubmission?.requestId != action.requestId) {
                ReduceResult(state)
            } else {
                ReduceResult(
                    state.copy(pendingSubmission = null),
                    listOf(SessionUiCommand.LoadPath(state.sessionId)),
                )
            }
        }

        is SessionAction.CommandFailed -> reduceCommandFailed(state, action)
        is SessionAction.OperationFailed -> ReduceResult(
            state.copy(notice = NoticeUi(action.message)),
            listOf(SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar(action.message))),
        )

        SessionAction.SessionDeleted -> ReduceResult(
            state,
            listOf(
                SessionUiCommand.EmitEffect(SessionEffect.NavigateBack),
                SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar("会话已删除")),
            ),
        )
    }

    private fun reduceIntent(
        state: SessionUiState,
        intent: SessionIntent,
        meta: ActionMeta,
    ): ReduceResult = when (intent) {
        is SessionIntent.Load -> ReduceResult(
            state.copy(
                phase = LoadPhase.LOADING,
                loadError = null,
                hydrated = false,
            ),
            listOf(SessionUiCommand.LoadPath(state.sessionId)),
        )

        is SessionIntent.UpdateDraft -> {
            val composer = state.composer.copy(text = intent.text)
            val updated = state.copy(composer = composer).recomputeComposer()
            val commands = if (state.composer.isEditing) {
                emptyList()
            } else {
                listOf(SessionUiCommand.PersistDraft(state.sessionId, intent.text, meta.now))
            }
            ReduceResult(updated, commands)
        }

        is SessionIntent.Send -> reduceSend(state, intent, meta)
        is SessionIntent.Stop -> {
            val busy = state.generation as? GenerationUi.Busy
            if (busy == null || busy.stopping) {
                ReduceResult(state)
            } else {
                ReduceResult(
                    state.copy(generation = busy.copy(stopping = true)).recomputeComposer(),
                    listOf(SessionUiCommand.Stop(state.sessionId, intent.runId ?: busy.runId)),
                )
            }
        }

        is SessionIntent.ResolveConfirmation -> ReduceResult(
            state,
            listOf(
                SessionUiCommand.ResolveConfirmation(state.sessionId, intent.confirmationId, intent.approve),
            ),
        )

        SessionIntent.OpenAccessibilitySettings -> ReduceResult(
            state,
            listOf(SessionUiCommand.EmitEffect(SessionEffect.OpenAccessibilitySettings)),
        )

        is SessionIntent.RetryGeneration -> {
            val target = state.messages.firstOrNull { it.id == intent.assistantMessageId }
            if (state.isBusy || target == null || target.role != MessageRole.ASSISTANT ||
                target.status != MessageStatus.FAILED
            ) {
                ReduceResult(state)
            } else {
                val pending = PendingSubmission(meta.clientId, SubmissionKind.RETRY, state.composer)
                ReduceResult(
                    state.copy(
                        generation = GenerationUi.Busy(assistantMessageId = target.id),
                        pendingSubmission = pending,
                        activeRunSnapshot = null,
                        notice = null,
                    ).recomputeComposer(),
                    listOf(
                        SessionUiCommand.Retry(state.sessionId, target.id, meta.clientId, meta.now),
                    ),
                )
            }
        }

        is SessionIntent.Regenerate -> {
            val target = state.messages.firstOrNull { it.id == intent.assistantMessageId }
            if (state.isBusy || target == null || target.role != MessageRole.ASSISTANT ||
                target.status == MessageStatus.PENDING || target.status == MessageStatus.STREAMING
            ) {
                ReduceResult(state)
            } else {
                val pending = PendingSubmission(meta.clientId, SubmissionKind.REGENERATE, state.composer)
                ReduceResult(
                    state.copy(
                        generation = GenerationUi.Busy(assistantMessageId = target.id),
                        pendingSubmission = pending,
                        activeRunSnapshot = null,
                        notice = null,
                    ).recomputeComposer(),
                    listOf(
                        SessionUiCommand.Regenerate(state.sessionId, target.id, meta.clientId, meta.now),
                    ),
                )
            }
        }

        is SessionIntent.BeginEdit -> {
            val target = state.messages.firstOrNull { it.id == intent.messageId }
            if (state.isBusy || state.phase != LoadPhase.READY || target == null || target.role != MessageRole.USER) {
                ReduceResult(state)
            } else {
                val composer = state.composer.copy(
                    text = target.plainText,
                    isEditing = true,
                    editingMessageId = target.id,
                )
                ReduceResult(state.copy(composer = composer).recomputeComposer())
            }
        }

        is SessionIntent.CancelEdit -> {
            if (!state.composer.isEditing) {
                ReduceResult(state)
            } else {
                val updated = state.copy(
                    composer = state.composer.copy(
                        text = "",
                        isEditing = false,
                        editingMessageId = null,
                    ),
                ).recomputeComposer()
                ReduceResult(
                    updated,
                    listOf(SessionUiCommand.PersistDraft(state.sessionId, "", meta.now)),
                )
            }
        }

        is SessionIntent.SubmitEdit -> reduceSubmitEdit(state, intent, meta)
        is SessionIntent.AddImageUris -> ReduceResult(
            state,
            listOf(
                SessionUiCommand.EmitEffect(
                    SessionEffect.ShowSnackbar("当前版本暂不支持图片附件"),
                ),
            ),
        )

        is SessionIntent.RemoveAttachment -> ReduceResult(state)
        is SessionIntent.CopyMessage -> {
            val target = state.messages.firstOrNull { it.id == intent.messageId }
            if (target == null || target.plainText.isBlank()) {
                ReduceResult(
                    state,
                    listOf(SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar("暂无可复制内容"))),
                )
            } else {
                ReduceResult(
                    state,
                    listOf(SessionUiCommand.EmitEffect(SessionEffect.CopyText(target.plainText))),
                )
            }
        }

        is SessionIntent.ShareMessage -> {
            val target = state.messages.firstOrNull { it.id == intent.messageId }
            if (target == null || target.plainText.isBlank()) {
                ReduceResult(
                    state,
                    listOf(SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar("暂无可分享内容"))),
                )
            } else {
                ReduceResult(
                    state,
                    listOf(SessionUiCommand.EmitEffect(SessionEffect.ShareText(target.plainText))),
                )
            }
        }

        is SessionIntent.SelectModel -> {
            if (state.isBusy) {
                ReduceResult(
                    state,
                    listOf(SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar("生成过程中不能切换模型"))),
                )
            } else {
                ReduceResult(
                    state.copy(modelOverride = intent.ref, readinessLoaded = true),
                    listOf(
                        SessionUiCommand.SetModelOverride(state.sessionId, intent.ref, meta.now),
                        SessionUiCommand.ResolveReadiness(intent.ref),
                    ),
                )
            }
        }

        SessionIntent.OpenRenameDialog -> ReduceResult(
            state.copy(dialog = SessionDialogUi.Rename(state.header.title)),
        )

        is SessionIntent.Rename -> {
            val title = intent.title.trim()
            if (title.isEmpty() || title.length > MAX_TITLE_LENGTH) {
                ReduceResult(
                    state,
                    listOf(
                        SessionUiCommand.EmitEffect(
                            SessionEffect.ShowSnackbar("标题长度需为 1–$MAX_TITLE_LENGTH 个字符"),
                        ),
                    ),
                )
            } else {
                ReduceResult(
                    state.copy(dialog = null),
                    listOf(
                        SessionUiCommand.RenameSession(state.sessionId, title, meta.clientId, meta.now),
                    ),
                )
            }
        }

        is SessionIntent.TogglePin -> {
            if (intent.sessionId != state.sessionId) {
                ReduceResult(state)
            } else {
                ReduceResult(
                    state,
                    listOf(
                        SessionUiCommand.SetPinned(state.sessionId, !state.header.isPinned, meta.now),
                    ),
                )
            }
        }

        is SessionIntent.ToggleArchive -> {
            if (intent.sessionId != state.sessionId) {
                ReduceResult(state)
            } else {
                ReduceResult(
                    state,
                    listOf(
                        SessionUiCommand.SetArchived(state.sessionId, !state.header.isArchived, meta.now),
                    ),
                )
            }
        }

        SessionIntent.RequestDelete -> ReduceResult(
            state.copy(
                dialog = SessionDialogUi.DeleteConfirm(
                    sessionId = state.sessionId,
                    title = state.header.title,
                    isRunning = state.isBusy,
                ),
            ),
        )

        SessionIntent.ConfirmDelete -> if (state.isNewUnsent) {
            ReduceResult(
                state.copy(dialog = null),
                listOf(SessionUiCommand.EmitEffect(SessionEffect.NavigateBack)),
            )
        } else {
            ReduceResult(
                state.copy(dialog = null),
                listOf(SessionUiCommand.DeleteSession(state.sessionId, meta.clientId)),
            )
        }

        SessionIntent.DismissDialog -> ReduceResult(state.copy(dialog = null))
        SessionIntent.DismissNotice -> ReduceResult(state.copy(notice = null))
        SessionIntent.RetryLoad -> ReduceResult(
            state.copy(phase = LoadPhase.LOADING, loadError = null, hydrated = false),
            listOf(SessionUiCommand.LoadPath(state.sessionId)),
        )

        is SessionIntent.OpenModelSettings -> ReduceResult(
            state,
            listOf(SessionUiCommand.EmitEffect(SessionEffect.OpenModelSettings(intent.reason))),
        )
    }

    private fun reduceSend(
        state: SessionUiState,
        intent: SessionIntent.Send,
        meta: ActionMeta,
    ): ReduceResult {
        if (intent.attachmentIds.isNotEmpty()) {
            return ReduceResult(
                state,
                listOf(
                    SessionUiCommand.EmitEffect(
                        SessionEffect.ShowSnackbar("当前版本暂不支持图片附件"),
                    ),
                ),
            )
        }
        val text = intent.text.trim()
        val disabled = when {
            state.phase != LoadPhase.READY -> SendDisabledReason.LOADING
            state.isBusy -> SendDisabledReason.GENERATING
            !state.modelReady -> SendDisabledReason.MODEL_NOT_CONFIGURED
            text.isEmpty() -> SendDisabledReason.EMPTY
            else -> null
        }
        if (disabled != null) {
            val message = when (disabled) {
                SendDisabledReason.EMPTY -> "请输入内容后再发送"
                SendDisabledReason.GENERATING -> "当前回答生成中，请先等待或停止"
                SendDisabledReason.MODEL_NOT_CONFIGURED -> "尚未配置模型，请先完成模型设置"
                SendDisabledReason.LOADING -> "会话加载中，请稍候"
            }
            return ReduceResult(
                state,
                listOf(SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar(message))),
            )
        }
        val pending = PendingSubmission(meta.clientId, SubmissionKind.SEND, state.composer)
        val composer = state.composer.copy(
            text = "",
            isEditing = false,
            editingMessageId = null,
        )
        return ReduceResult(
            state.copy(
                generation = GenerationUi.Busy(),
                composer = composer,
                pendingSubmission = pending,
                activeRunSnapshot = null,
                notice = null,
            ).recomputeComposer(),
            listOf(
                SessionUiCommand.Send(state.sessionId, text, meta.clientId, meta.now),
            ),
        )
    }

    private fun reduceSubmitEdit(
        state: SessionUiState,
        intent: SessionIntent.SubmitEdit,
        meta: ActionMeta,
    ): ReduceResult {
        if (intent.attachmentIds.isNotEmpty()) {
            return ReduceResult(
                state,
                listOf(
                    SessionUiCommand.EmitEffect(
                        SessionEffect.ShowSnackbar("当前版本暂不支持图片附件"),
                    ),
                ),
            )
        }
        val editingId = state.composer.editingMessageId
        val text = intent.text.trim()
        val rejection = when {
            !state.composer.isEditing || editingId == null -> "当前不在编辑状态"
            state.isBusy -> "当前回答生成中，暂不能编辑消息"
            !state.modelReady -> "尚未配置模型，请先完成模型设置"
            text.isEmpty() -> "请输入内容后再发送"
            else -> null
        }
        if (rejection != null) {
            return ReduceResult(
                state,
                listOf(SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar(rejection))),
            )
        }
        val pending = PendingSubmission(meta.clientId, SubmissionKind.EDIT, state.composer)
        val composer = state.composer.copy(
            text = "",
            isEditing = false,
            editingMessageId = null,
        )
        return ReduceResult(
            state.copy(
                generation = GenerationUi.Busy(),
                composer = composer,
                pendingSubmission = pending,
                activeRunSnapshot = null,
                notice = null,
            ).recomputeComposer(),
            listOf(
                SessionUiCommand.EditAndResend(
                    sessionId = state.sessionId,
                    messageId = requireNotNull(editingId),
                    text = text,
                    requestId = meta.clientId,
                    now = meta.now,
                ),
            ),
        )
    }

    private fun reduceSnapshot(state: SessionUiState, snapshot: RunSnapshot?): ReduceResult {
        if (snapshot == null) return ReduceResult(state)
        val busy = state.generation as? GenerationUi.Busy
        if (busy?.runId != null && busy.runId != snapshot.runId) {
            return ReduceResult(state)
        }
        val generation = GenerationUi.Busy(
            runId = snapshot.runId,
            assistantMessageId = snapshot.assistantMessageId,
            stopping = busy?.stopping ?: false,
            taskPhase = snapshot.taskPhase,
            pendingConfirmationId = snapshot.pendingConfirmationId,
        )
        val messages = applyStreamingSnapshot(state.messages, snapshot)
        return ReduceResult(
            state.copy(
                generation = generation,
                messages = messages,
                activeRunSnapshot = snapshot,
            ).recomputeComposer(),
        )
    }

    private fun reduceTerminal(state: SessionUiState, event: RuntimeEvent.Terminal): ReduceResult {
        val busy = state.generation as? GenerationUi.Busy
        if (busy?.runId != null && busy.runId != event.runId) {
            return ReduceResult(state)
        }
        val finalStatus = when (event.status) {
            RunStatus.COMPLETED -> MessageStatus.COMPLETE
            RunStatus.STOPPED -> MessageStatus.STOPPED
            else -> MessageStatus.FAILED
        }
        val messages = state.messages.map { message ->
            if (message.id == event.assistantMessageId) {
                message.copy(status = finalStatus)
            } else {
                message
            }
        }
        return ReduceResult(
            state.copy(
                generation = GenerationUi.Idle,
                messages = messages,
                activeRunSnapshot = null,
                pendingSubmission = null,
            ).recomputeComposer(),
            listOf(SessionUiCommand.LoadPath(state.sessionId)),
        )
    }

    private fun reduceHeader(state: SessionUiState, session: Session?): ReduceResult {
        val commands = mutableListOf<SessionUiCommand>()
        val targetOverride = session?.modelOverride
        var updated = state.copy(
            isNewUnsent = if (session == null) state.isNewUnsent && state.messages.isEmpty() else false,
            header = state.header.copy(
                title = session?.title ?: if (state.isNewUnsent) "新对话" else state.header.title,
                isPinned = session?.isPinned ?: false,
                isArchived = session?.isArchived ?: false,
            ),
        )
        if (!state.readinessLoaded || targetOverride != state.modelOverride) {
            updated = updated.copy(modelOverride = targetOverride, readinessLoaded = true)
            commands += SessionUiCommand.ResolveReadiness(targetOverride)
        }
        return ReduceResult(updated, commands)
    }

    private fun reducePath(state: SessionUiState, snapshot: SessionDetailSnapshot?): ReduceResult {
        if (snapshot == null) {
            return ReduceResult(
                state.copy(
                    isNewUnsent = true,
                    phase = LoadPhase.READY,
                    loadError = null,
                    hydrated = true,
                    messages = emptyList(),
                    header = state.header.copy(title = "新对话", isPinned = false, isArchived = false),
                ).recomputeComposer(),
            )
        }
        val session = snapshot.session
        var baseMessages = snapshot.messagesToUi()
        state.activeRunSnapshot?.let { active ->
            baseMessages = applyStreamingSnapshot(baseMessages, active)
        }
        val commands = mutableListOf<SessionUiCommand>()
        var updated = state.copy(
            isNewUnsent = false,
            phase = LoadPhase.READY,
            loadError = null,
            hydrated = true,
            header = state.header.copy(
                title = session.title,
                isPinned = session.isPinned,
                isArchived = session.isArchived,
            ),
            messages = baseMessages,
        )
        if (session.modelOverride != state.modelOverride || !state.readinessLoaded) {
            updated = updated.copy(modelOverride = session.modelOverride, readinessLoaded = true)
            commands += SessionUiCommand.ResolveReadiness(session.modelOverride)
        }
        return ReduceResult(updated.recomputeComposer(), commands)
    }

    private fun reduceReadiness(
        state: SessionUiState,
        action: SessionAction.ReadinessResolved,
    ): ReduceResult {
        if (action.override != state.modelOverride) return ReduceResult(state)
        val readiness = action.readiness
        val updated = state.copy(
            header = state.header.copy(
                modelLabel = readiness.toModelLabel(),
                modelCapabilities = readiness.capabilities,
            ),
            modelReady = readiness.ready,
            modelNotice = readiness.toNotice(),
            readinessLoaded = true,
        ).recomputeComposer()
        return ReduceResult(updated)
    }

    private fun reduceCommandFailed(
        state: SessionUiState,
        action: SessionAction.CommandFailed,
    ): ReduceResult {
        val pending = state.pendingSubmission
        if (pending == null || pending.requestId != action.requestId) {
            return ReduceResult(state)
        }
        val message = action.message ?: action.rejection?.toUserMessage() ?: "操作失败，请重试"
        val restored = state.copy(
            generation = GenerationUi.Idle,
            pendingSubmission = null,
            activeRunSnapshot = null,
            composer = pending.composerBefore,
        ).recomputeComposer()
        val commands = mutableListOf<SessionUiCommand>(
            SessionUiCommand.EmitEffect(SessionEffect.ShowSnackbar(message)),
        )
        if (!pending.composerBefore.isEditing) {
            commands += SessionUiCommand.PersistDraft(
                state.sessionId,
                pending.composerBefore.text,
                action.now,
            )
        }
        return ReduceResult(restored, commands)
    }

    private fun applyStreamingSnapshot(
        messages: List<MessageUi>,
        snapshot: RunSnapshot,
    ): List<MessageUi> {
        val streamingStatus = if (snapshot.phase == RunStatus.STREAMING) {
            MessageStatus.STREAMING
        } else {
            MessageStatus.PENDING
        }
        val operationBlocks = snapshot.blocks.toOperationBlocks()
        val index = messages.indexOfFirst { it.id == snapshot.assistantMessageId }
        if (index >= 0) {
            val existing = messages[index]
            val updated = existing.copy(
                blocks = operationBlocks,
                plainText = snapshot.content,
                reasoningText = snapshot.reasoning,
                status = streamingStatus,
                notices = emptyList(),
                error = null,
                actions = existing.actions.copy(canRegenerate = false, canRetry = false),
            )
            return messages.toMutableList().also { it[index] = updated }
        }
        val placeholder = MessageUi(
            id = snapshot.assistantMessageId,
            role = MessageRole.ASSISTANT,
            blocks = operationBlocks,
            plainText = snapshot.content,
            reasoningText = snapshot.reasoning,
            status = streamingStatus,
            createdAt = snapshot.startedAt,
            modelLabel = null,
            notices = emptyList(),
            actions = MessageActionsUi(canCopy = true, canShare = true),
        )
        return messages + placeholder
    }

    private fun SessionUiState.recomputeComposer(): SessionUiState {
        val reason = when {
            phase != LoadPhase.READY -> SendDisabledReason.LOADING
            isBusy -> SendDisabledReason.GENERATING
            !modelReady -> SendDisabledReason.MODEL_NOT_CONFIGURED
            composer.text.isBlank() -> SendDisabledReason.EMPTY
            else -> null
        }
        return copy(
            composer = composer.copy(
                canSend = reason == null,
                disabledReason = reason,
            ),
        )
    }

    companion object {
        private const val MAX_TITLE_LENGTH = 80
    }
}
