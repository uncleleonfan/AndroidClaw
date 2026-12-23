package com.androidclaw.feature.session

import com.androidclaw.agent.core.model.CommandRejection
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelUnavailableReason
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunSnapshot
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.RuntimeEvent
import com.androidclaw.agent.core.model.SessionId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionReducerTest {
    private val reducer = SessionReducer()
    private val sessionId = SessionId("s1")
    private val meta = ActionMeta(clientId = "req-1", now = 1_000L)

    private fun readyState(
        modelReady: Boolean = true,
        composer: ComposerUi = ComposerUi(text = "", disabledReason = SendDisabledReason.EMPTY),
        messages: List<MessageUi> = emptyList(),
        generation: GenerationUi = GenerationUi.Idle,
    ): SessionUiState = SessionUiState(
        sessionId = sessionId,
        isNewUnsent = false,
        phase = LoadPhase.READY,
        hydrated = true,
        modelReady = modelReady,
        readinessLoaded = true,
        header = SessionHeaderUi(title = "会话标题", modelLabel = "DeepSeek · deepseek-chat"),
        composer = composer,
        messages = messages,
        generation = generation,
    )

    private fun uiMessage(
        id: String,
        role: MessageRole,
        status: MessageStatus,
        text: String,
    ): MessageUi = MessageUi(
        id = MessageId(id),
        role = role,
        blocks = listOf(MessageBlockUi.Text(text)),
        plainText = text,
        status = status,
        createdAt = 1L,
        actions = MessageActionsUi(
            canCopy = true,
            canShare = role == MessageRole.ASSISTANT,
            canEdit = role == MessageRole.USER,
            canRetry = role == MessageRole.ASSISTANT && status == MessageStatus.FAILED,
            canRegenerate = role == MessageRole.ASSISTANT &&
                status != MessageStatus.PENDING && status != MessageStatus.STREAMING,
        ),
    )

    private fun fromUi(state: SessionUiState, intent: SessionIntent, actionMeta: ActionMeta = meta): Pair<SessionUiState, List<SessionUiCommand>> {
        val result = reducer.reduce(state, SessionAction.FromUi(intent, actionMeta))
        return result.state to result.commands
    }

    @Test
    fun send_requires_model_and_content_and_enters_busy() {
        val notReady = readyState(modelReady = false, composer = ComposerUi(text = "你好"))
        val (stateBlocked, commandsBlocked) = fromUi(notReady, SessionIntent.Send("你好"))
        assertEquals(1, commandsBlocked.size)
        assertTrue((commandsBlocked.single() as SessionUiCommand.EmitEffect).effect is SessionEffect.ShowSnackbar)
        assertFalse(stateBlocked.isBusy)

        val ready = readyState()
        val (blankState, blankCommands) = fromUi(ready, SessionIntent.Send("   "))
        assertFalse(blankState.isBusy)
        assertTrue(blankCommands.single() is SessionUiCommand.EmitEffect)

        val (busyState, commands) = fromUi(ready, SessionIntent.Send("  你好  "))
        assertTrue(busyState.isBusy)
        assertEquals("", busyState.composer.text)
        assertFalse(busyState.composer.canSend)
        assertEquals(SendDisabledReason.GENERATING, busyState.composer.disabledReason)
        assertEquals("req-1", busyState.pendingSubmission?.requestId)
        assertEquals(SubmissionKind.SEND, busyState.pendingSubmission?.kind)
        val send = commands.single() as SessionUiCommand.Send
        assertEquals(sessionId, send.sessionId)
        assertEquals("你好", send.text)
        assertEquals("req-1", send.requestId)
        assertEquals(1_000L, send.now)
    }

    @Test
    fun snapshot_streaming_and_terminal_update_visible_messages() {
        val (busyState, _) = fromUi(readyState(), SessionIntent.Send("问题"))
        val assistantId = MessageId("a1")
        val runId = RunId("r1")

        val connecting = reducer.reduce(
            busyState,
            SessionAction.RunSnapshotArrived(
                RunSnapshot(
                    sessionId = sessionId,
                    runId = runId,
                    assistantMessageId = assistantId,
                    seq = 1,
                    phase = RunStatus.CONNECTING,
                    content = "",
                    startedAt = 900,
                    firstTokenAt = null,
                ),
            ),
        ).state
        assertEquals(GenerationUi.Busy(runId = runId, assistantMessageId = assistantId), connecting.generation)
        assertEquals(MessageStatus.PENDING, connecting.messages.single().status)

        val streaming = reducer.reduce(
            connecting,
            SessionAction.RunSnapshotArrived(
                RunSnapshot(
                    sessionId = sessionId,
                    runId = runId,
                    assistantMessageId = assistantId,
                    seq = 2,
                    phase = RunStatus.STREAMING,
                    content = "你好",
                    startedAt = 900,
                    firstTokenAt = 950,
                ),
            ),
        ).state
        assertEquals("你好", streaming.messages.single().plainText)
        assertEquals(MessageStatus.STREAMING, streaming.messages.single().status)

        val stale = reducer.reduce(
            streaming,
            SessionAction.RunSnapshotArrived(
                RunSnapshot(
                    sessionId = sessionId,
                    runId = RunId("other"),
                    assistantMessageId = MessageId("other-a"),
                    seq = 1,
                    phase = RunStatus.STREAMING,
                    content = "迟到",
                    startedAt = 900,
                    firstTokenAt = null,
                ),
            ),
        ).state
        assertEquals("你好", stale.messages.single().plainText)
        assertEquals(1, stale.messages.size)

        val (terminalState, commands) = reducer.reduce(
            streaming,
            SessionAction.RunTerminal(
                RuntimeEvent.Terminal(
                    sessionId = sessionId,
                    runId = runId,
                    assistantMessageId = assistantId,
                    status = RunStatus.COMPLETED,
                ),
            ),
        ).let { it.state to it.commands }
        assertEquals(GenerationUi.Idle, terminalState.generation)
        assertNull(terminalState.pendingSubmission)
        assertNull(terminalState.activeRunSnapshot)
        assertEquals(MessageStatus.COMPLETE, terminalState.messages.single().status)
        assertTrue(terminalState.composer.disabledReason != SendDisabledReason.GENERATING)
        assertEquals(SessionUiCommand.LoadPath(sessionId), commands.single())
    }

    @Test
    fun snapshot_carries_reasoning_text_to_visible_message() {
        val (busyState, _) = fromUi(readyState(), SessionIntent.Send("问题"))
        val snapshot = RunSnapshot(
            sessionId = sessionId,
            runId = RunId("r1"),
            assistantMessageId = MessageId("a1"),
            seq = 1,
            phase = RunStatus.STREAMING,
            content = "回答",
            reasoning = "推理中",
            startedAt = 900,
            firstTokenAt = 910,
        )
        val state = reducer.reduce(busyState, SessionAction.RunSnapshotArrived(snapshot)).state
        assertEquals("回答", state.messages.single().plainText)
        assertEquals("推理中", state.messages.single().reasoningText)
    }

    @Test
    fun stop_marks_stopping_and_is_idempotent() {
        val (busyState, _) = fromUi(readyState(), SessionIntent.Send("问题"))
        val (stopping, commands) = fromUi(busyState, SessionIntent.Stop())
        val generation = stopping.generation as GenerationUi.Busy
        assertTrue(generation.stopping)
        assertEquals(SessionUiCommand.Stop(sessionId, null), commands.single())

        val (again, againCommands) = fromUi(stopping, SessionIntent.Stop())
        assertEquals(stopping, again)
        assertTrue(againCommands.isEmpty())

        val (idle, idleCommands) = fromUi(readyState(), SessionIntent.Stop())
        assertTrue(idleCommands.isEmpty())
        assertEquals(GenerationUi.Idle, idle.generation)
    }

    @Test
    fun send_failure_restores_composer_and_persists_draft() {
        val initial = readyState(composer = ComposerUi(text = "草稿内容", canSend = true))
        val (busy, _) = fromUi(initial, SessionIntent.Send("草稿内容"))
        assertEquals("", busy.composer.text)

        val mismatch = reducer.reduce(
            busy,
            SessionAction.CommandFailed(requestId = "other", rejection = CommandRejection.STORAGE_ERROR, now = 2_000),
        )
        assertTrue(mismatch.state.isBusy)

        val result = reducer.reduce(
            busy,
            SessionAction.CommandFailed(
                requestId = "req-1",
                rejection = CommandRejection.CONFIG_MISSING,
                now = 2_000,
            ),
        )
        assertFalse(result.state.isBusy)
        assertEquals("草稿内容", result.state.composer.text)
        assertTrue(result.state.composer.canSend)
        assertNull(result.state.pendingSubmission)
        assertTrue(result.commands.any { it is SessionUiCommand.EmitEffect && it.effect is SessionEffect.ShowSnackbar })
        assertTrue(result.commands.contains(SessionUiCommand.PersistDraft(sessionId, "草稿内容", 2_000)))
    }

    @Test
    fun retry_regenerate_and_edit_require_valid_message_and_idle() {
        val failed = uiMessage("a1", MessageRole.ASSISTANT, MessageStatus.FAILED, "部分")
        val completed = uiMessage("a2", MessageRole.ASSISTANT, MessageStatus.COMPLETE, "完整")
        val streaming = uiMessage("a3", MessageRole.ASSISTANT, MessageStatus.STREAMING, "生成中")
        val user = uiMessage("u1", MessageRole.USER, MessageStatus.COMPLETE, "旧问题")
        val state = readyState(messages = listOf(user, completed, failed, streaming))

        val (retryState, retryCommands) = fromUi(state, SessionIntent.RetryGeneration(MessageId("a1")))
        assertEquals(GenerationUi.Busy(assistantMessageId = MessageId("a1")), retryState.generation)
        assertEquals(SubmissionKind.RETRY, retryState.pendingSubmission?.kind)
        assertEquals(SessionUiCommand.Retry(sessionId, MessageId("a1"), "req-1", 1_000), retryCommands.single())

        val (regenState, regenCommands) = fromUi(state, SessionIntent.Regenerate(MessageId("a2")))
        assertEquals(SubmissionKind.REGENERATE, regenState.pendingSubmission?.kind)
        assertEquals(SessionUiCommand.Regenerate(sessionId, MessageId("a2"), "req-1", 1_000), regenCommands.single())

        val (_, regenStreaming) = fromUi(state, SessionIntent.Regenerate(MessageId("a3")))
        assertTrue(regenStreaming.isEmpty())

        val (_, retryBusy) = fromUi(regenState, SessionIntent.RetryGeneration(MessageId("a1")))
        assertTrue(retryBusy.isEmpty())

        val (editState, editCommands) = fromUi(state, SessionIntent.BeginEdit(MessageId("u1")))
        assertTrue(editState.composer.isEditing)
        assertEquals(MessageId("u1"), editState.composer.editingMessageId)
        assertEquals("旧问题", editState.composer.text)
        assertTrue(editState.composer.canSend)
        assertTrue(editCommands.isEmpty())
    }

    @Test
    fun edit_submit_clears_composer_and_failure_restores_editing_state() {
        val user = uiMessage("u1", MessageRole.USER, MessageStatus.COMPLETE, "旧问题")
        val (editing, _) = fromUi(readyState(messages = listOf(user)), SessionIntent.BeginEdit(MessageId("u1")))
        val (busy, commands) = fromUi(editing, SessionIntent.SubmitEdit("新问题"))
        assertTrue(busy.isBusy)
        assertFalse(busy.composer.isEditing)
        assertEquals("", busy.composer.text)
        val edit = commands.single() as SessionUiCommand.EditAndResend
        assertEquals(MessageId("u1"), edit.messageId)
        assertEquals("新问题", edit.text)
        assertEquals("req-1", edit.requestId)

        val (restored, restoreCommands) = reducer.reduce(
            busy,
            SessionAction.CommandFailed(requestId = "req-1", rejection = CommandRejection.STALE_STATE, now = 2_000),
        ).let { it.state to it.commands }
        assertFalse(restored.isBusy)
        assertTrue(restored.composer.isEditing)
        assertEquals("旧问题", restored.composer.text)
        assertTrue(restoreCommands.none { it is SessionUiCommand.PersistDraft })
    }

    @Test
    fun draft_updates_debounce_only_when_not_editing_and_cancel_clears() {
        val (typed, typedCommands) = fromUi(readyState(), SessionIntent.UpdateDraft("你好"))
        assertEquals("你好", typed.composer.text)
        assertTrue(typed.composer.canSend)
        assertEquals(SessionUiCommand.PersistDraft(sessionId, "你好", 1_000), typedCommands.single())

        val user = uiMessage("u1", MessageRole.USER, MessageStatus.COMPLETE, "原消息")
        val (editing, _) = fromUi(readyState(messages = listOf(user)), SessionIntent.BeginEdit(MessageId("u1")))
        val (editTyped, editCommands) = fromUi(editing, SessionIntent.UpdateDraft("编辑中"))
        assertEquals("编辑中", editTyped.composer.text)
        assertTrue(editCommands.isEmpty())

        val (cancelled, cancelCommands) = fromUi(editTyped, SessionIntent.CancelEdit)
        assertFalse(cancelled.composer.isEditing)
        assertEquals("", cancelled.composer.text)
        assertFalse(cancelled.composer.canSend)
        assertEquals(SessionUiCommand.PersistDraft(sessionId, "", 1_000), cancelCommands.single())
    }

    @Test
    fun readiness_controls_model_notice_and_send_availability() {
        val initial = SessionUiState(
            sessionId = sessionId,
            phase = LoadPhase.READY,
            hydrated = true,
            isNewUnsent = true,
        )
        val first = reducer.reduce(initial, SessionAction.HeaderObserved(null))
        assertEquals(SessionUiCommand.ResolveReadiness(null), first.commands.single())

        val (resolvedMissing, _) = reducer.reduce(
            first.state,
            SessionAction.ReadinessResolved(
                readiness = ModelReadiness(ready = false, reason = ModelUnavailableReason.MISSING_API_KEY),
                override = null,
            ),
        ).let { it.state to it.commands }
        assertFalse(resolvedMissing.modelReady)
        assertNotNull(resolvedMissing.modelNotice)
        assertEquals(ModelSettingsReason.AUTH_FAILED, resolvedMissing.modelNotice?.reason)
        assertEquals("未配置模型", resolvedMissing.header.modelLabel)
        assertEquals(SendDisabledReason.MODEL_NOT_CONFIGURED, resolvedMissing.composer.disabledReason)

        val secondHeader = reducer.reduce(resolvedMissing, SessionAction.HeaderObserved(null))
        assertTrue(secondHeader.commands.isEmpty())

        val configChanged = reducer.reduce(resolvedMissing, SessionAction.ConfigChanged)
        assertEquals(SessionUiCommand.ResolveReadiness(null), configChanged.commands.single())

        val (ready, _) = reducer.reduce(
            resolvedMissing,
            SessionAction.ReadinessResolved(
                readiness = ModelReadiness(ready = true, displayName = "DeepSeek", modelId = "deepseek-chat"),
                override = null,
            ),
        ).let { it.state to it.commands }
        assertTrue(ready.modelReady)
        assertNull(ready.modelNotice)
        assertEquals("DeepSeek · deepseek-chat", ready.header.modelLabel)
        assertEquals(SendDisabledReason.EMPTY, ready.composer.disabledReason)

        val staleReadiness = reducer.reduce(
            ready,
            SessionAction.ReadinessResolved(
                readiness = ModelReadiness(ready = false, reason = ModelUnavailableReason.MISSING_MODEL),
                override = com.androidclaw.agent.core.model.ModelRef("other"),
            ),
        ).state
        assertTrue(staleReadiness.modelReady)
    }

    @Test
    fun rename_delete_copy_and_share_emit_expected_commands() {
        val user = uiMessage("u1", MessageRole.USER, MessageStatus.COMPLETE, "用户内容")
        val assistant = uiMessage("a1", MessageRole.ASSISTANT, MessageStatus.COMPLETE, "助手内容")
        val state = readyState(messages = listOf(user, assistant))

        val (dialogState, _) = fromUi(state, SessionIntent.OpenRenameDialog)
        assertEquals(SessionDialogUi.Rename("会话标题"), dialogState.dialog)

        val (_, invalidCommands) = fromUi(dialogState, SessionIntent.Rename("   "))
        assertTrue((invalidCommands.single() as SessionUiCommand.EmitEffect).effect is SessionEffect.ShowSnackbar)

        val (renamed, renameCommands) = fromUi(dialogState, SessionIntent.Rename("  新标题  "))
        assertNull(renamed.dialog)
        assertEquals(SessionUiCommand.RenameSession(sessionId, "新标题", "req-1", 1_000), renameCommands.single())

        val (deleteDialog, _) = fromUi(state, SessionIntent.RequestDelete)
        val delete = deleteDialog.dialog as SessionDialogUi.DeleteConfirm
        assertFalse(delete.isRunning)
        val (afterConfirm, deleteCommands) = fromUi(deleteDialog, SessionIntent.ConfirmDelete)
        assertNull(afterConfirm.dialog)
        assertEquals(SessionUiCommand.DeleteSession(sessionId, "req-1"), deleteCommands.single())

        val (_, copyCommands) = fromUi(state, SessionIntent.CopyMessage(MessageId("a1")))
        assertEquals(SessionEffect.CopyText("助手内容"), (copyCommands.single() as SessionUiCommand.EmitEffect).effect)

        val (_, shareCommands) = fromUi(state, SessionIntent.ShareMessage(MessageId("u1")))
        assertEquals(SessionEffect.ShareText("用户内容"), (shareCommands.single() as SessionUiCommand.EmitEffect).effect)
    }

    @Test
    fun path_loaded_marks_new_unsent_ready_and_overlays_active_snapshot() {
        val initial = SessionUiState(sessionId = sessionId)
        val (unsent, _) = reducer.reduce(initial, SessionAction.PathLoaded(null)).let { it.state to it.commands }
        assertTrue(unsent.isNewUnsent)
        assertEquals(LoadPhase.READY, unsent.phase)
        assertEquals("新对话", unsent.header.title)
        assertTrue(unsent.hydrated)

        val (busyState, _) = fromUi(readyState(), SessionIntent.Send("问题"))
        val snapshot = RunSnapshot(
            sessionId = sessionId,
            runId = RunId("r1"),
            assistantMessageId = MessageId("a1"),
            seq = 1,
            phase = RunStatus.STREAMING,
            content = "流式内容",
            startedAt = 900,
            firstTokenAt = 910,
        )
        val streaming = reducer.reduce(busyState, SessionAction.RunSnapshotArrived(snapshot)).state
        val snapshotWithMessages = com.androidclaw.agent.core.model.SessionDetailSnapshot(
            session = com.androidclaw.agent.core.model.Session(
                id = sessionId,
                title = "问题",
                createdAt = 900,
                updatedAt = 900,
                lastActivityAt = 900,
            ),
            messages = listOf(
                com.androidclaw.agent.core.model.Message(
                    id = MessageId("u1"),
                    sessionId = sessionId,
                    parentId = null,
                    role = MessageRole.USER,
                    status = MessageStatus.COMPLETE,
                    plainText = "问题",
                    createdAt = 900,
                    updatedAt = 900,
                ),
                com.androidclaw.agent.core.model.Message(
                    id = MessageId("a1"),
                    sessionId = sessionId,
                    parentId = MessageId("u1"),
                    role = MessageRole.ASSISTANT,
                    status = MessageStatus.PENDING,
                    plainText = "",
                    createdAt = 900,
                    updatedAt = 900,
                ),
            ),
        )
        val (withPath, _) = reducer.reduce(streaming, SessionAction.PathLoaded(snapshotWithMessages)).let { it.state to it.commands }
        assertEquals(2, withPath.messages.size)
        assertEquals("流式内容", withPath.messages[1].plainText)
        assertEquals(MessageStatus.STREAMING, withPath.messages[1].status)
        assertFalse(withPath.isNewUnsent)
        assertEquals("问题", withPath.header.title)
    }
}
