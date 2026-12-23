package com.androidclaw.feature.session

import com.androidclaw.agent.core.engine.ConversationEngine
import com.androidclaw.agent.core.engine.ConversationRuntime
import com.androidclaw.agent.core.engine.SessionCommandExecutor
import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.CommandOutcome
import com.androidclaw.agent.core.model.CommandRejection
import com.androidclaw.agent.core.model.EditAndResendCommand
import com.androidclaw.agent.core.model.IdGenerator
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelUnavailableReason
import com.androidclaw.agent.core.model.RegenerateCommand
import com.androidclaw.agent.core.model.RetryCommand
import com.androidclaw.agent.core.model.RuntimeEvent
import com.androidclaw.agent.core.model.SendMessageCommand
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.ModelConfigStore
import com.androidclaw.agent.core.port.SessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * 会话详情页的单 actor MVI Store。Reducer 纯函数产出内部命令；EffectHandler 在 Store 协程内顺序执行，
 * 变更类命令提交给应用级 SessionCommandExecutor，页面关闭不会取消已提交的写入与生成。
 */
class SessionStore(
    private val sessionId: SessionId,
    private val repository: SessionRepository,
    private val engine: ConversationEngine,
    private val runtime: ConversationRuntime,
    private val gateway: ChatModelGateway,
    private val modelConfigStore: ModelConfigStore,
    private val commandExecutor: SessionCommandExecutor,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val scope: CoroutineScope,
    private val reducer: SessionReducer = SessionReducer(),
) {
    private val inbox = Channel<SessionAction>(Channel.UNLIMITED)
    private val _state = MutableStateFlow(SessionUiState(sessionId = sessionId))
    val state: StateFlow<SessionUiState> = _state.asStateFlow()

    private val _effects = Channel<SessionEffect>(Channel.UNLIMITED)
    val effects: Flow<SessionEffect> = _effects.receiveAsFlow()

    private var draftJob: Job? = null
    private var closed = false

    init {
        scope.launch {
            for (action in inbox) {
                val result = reducer.reduce(_state.value, action)
                _state.value = result.state
                for (command in result.commands) {
                    handle(command)
                }
            }
        }
        scope.launch {
            runtime.runState(sessionId).collect { snapshot ->
                inbox.send(SessionAction.RunSnapshotArrived(snapshot))
            }
        }
        scope.launch {
            runtime.events(sessionId).collect { event ->
                if (event is RuntimeEvent.Terminal) {
                    inbox.send(SessionAction.RunTerminal(event))
                }
            }
        }
        scope.launch {
            try {
                repository.observeSession(sessionId).collect { session ->
                    inbox.send(SessionAction.HeaderObserved(session))
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                inbox.send(SessionAction.PathLoadFailed("会话加载失败，请重试"))
            }
        }
        scope.launch {
            try {
                modelConfigStore.observeConfigView().collect {
                    inbox.send(SessionAction.ConfigChanged)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                Unit
            }
        }
        onIntent(SessionIntent.Load(sessionId))
    }

    fun onIntent(intent: SessionIntent) {
        inbox.trySend(
            SessionAction.FromUi(
                intent = intent,
                meta = ActionMeta(clientId = idGenerator.newId(), now = clock.now()),
            ),
        )
    }

    /** 页面离开或进入后台时调用：把尚未落库的草稿提交到会话命令队列，避免与发送事务乱序。 */
    fun flushDraft() {
        val composer = _state.value.composer
        if (composer.isEditing) return
        val text = composer.text
        val now = clock.now()
        commandExecutor.submit(sessionId) {
            runCatching {
                if (text.isBlank()) {
                    repository.deleteDraft(sessionId)
                } else {
                    repository.saveDraft(sessionId, text, emptyList(), now)
                }
            }
        }
    }

    fun close() {
        if (closed) return
        closed = true
        flushDraft()
        draftJob?.cancel()
        draftJob = null
        scope.cancel()
    }

    private suspend fun handle(command: SessionUiCommand) {
        when (command) {
            is SessionUiCommand.EmitEffect -> {
                _effects.trySend(command.effect)
            }

            is SessionUiCommand.LoadPath -> {
                loadPath(command.sessionId)
            }

            is SessionUiCommand.Send -> {
                submitSend(command)
            }

            is SessionUiCommand.Stop -> {
                commandExecutor.submit(sessionId) {
                    runCatching { engine.stop(sessionId, command.runId) }
                }
            }

            is SessionUiCommand.ResolveConfirmation -> {
                commandExecutor.submit(sessionId) {
                    runCatching {
                        engine.resolveConfirmation(sessionId, command.confirmationId, command.approve)
                    }
                }
            }

            is SessionUiCommand.Retry -> {
                submitCommand(command.requestId, command.now) {
                    engine.retry(
                        RetryCommand(
                            sessionId = command.sessionId,
                            assistantMessageId = command.assistantMessageId,
                            modelOverride = null,
                            requestedAt = command.now,
                        ),
                    )
                }
            }

            is SessionUiCommand.Regenerate -> {
                submitCommand(command.requestId, command.now) {
                    engine.regenerate(
                        RegenerateCommand(
                            sessionId = command.sessionId,
                            assistantMessageId = command.assistantMessageId,
                            modelOverride = null,
                            requestedAt = command.now,
                        ),
                    )
                }
            }

            is SessionUiCommand.EditAndResend -> {
                submitCommand(command.requestId, command.now) {
                    engine.editAndResend(
                        EditAndResendCommand(
                            sessionId = command.sessionId,
                            messageId = command.messageId,
                            text = command.text,
                            attachmentIds = emptyList(),
                            modelOverride = null,
                            requestedAt = command.now,
                        ),
                    )
                }
            }

            is SessionUiCommand.PersistDraft -> {
                scheduleDraft(command)
            }

            is SessionUiCommand.RenameSession -> {
                commandExecutor.submit(sessionId) {
                    val ok = runCatching {
                        repository.renameSession(command.sessionId, command.title, command.now)
                    }.getOrDefault(false)
                    if (!ok) {
                        inbox.trySend(SessionAction.OperationFailed("重命名失败，请重试"))
                    }
                }
            }

            is SessionUiCommand.SetPinned -> {
                commandExecutor.submit(sessionId) {
                    val ok = runCatching {
                        repository.setPinned(command.sessionId, command.pinned, command.now)
                    }.getOrDefault(false)
                    if (!ok) {
                        inbox.trySend(SessionAction.OperationFailed("操作失败，请重试"))
                    }
                }
            }

            is SessionUiCommand.SetArchived -> {
                commandExecutor.submit(sessionId) {
                    if (command.archived) {
                        runCatching { engine.stop(sessionId, null) }
                    }
                    val ok = runCatching {
                        repository.setArchived(command.sessionId, command.archived, command.now)
                    }.getOrDefault(false)
                    if (!ok) {
                        inbox.trySend(
                            SessionAction.OperationFailed(
                                if (command.archived) "归档失败，请重试" else "取消归档失败，请重试",
                            ),
                        )
                    }
                }
            }

            is SessionUiCommand.SetModelOverride -> {
                commandExecutor.submit(sessionId) {
                    val ok = runCatching {
                        repository.setModelOverride(command.sessionId, command.ref, command.now)
                    }.getOrDefault(false)
                    if (!ok) {
                        inbox.trySend(SessionAction.OperationFailed("切换模型失败，请重试"))
                    }
                }
            }

            is SessionUiCommand.DeleteSession -> {
                commandExecutor.submit(sessionId) {
                    runCatching { engine.stop(sessionId, null) }
                    val removed = runCatching {
                        repository.deleteSession(sessionId)
                    }.getOrDefault(false)
                    inbox.trySend(
                        if (removed) SessionAction.SessionDeleted else SessionAction.OperationFailed("删除会话失败，请重试"),
                    )
                }
            }

            is SessionUiCommand.ResolveReadiness -> {
                resolveReadiness(command.override)
            }
        }
    }

    private suspend fun loadPath(id: SessionId) {
        val snapshot = try {
            repository.loadSnapshot(id)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            inbox.send(SessionAction.PathLoadFailed(t.message ?: "会话加载失败，请重试"))
            return
        }
        inbox.send(SessionAction.PathLoaded(snapshot))
    }

    private fun submitSend(command: SessionUiCommand.Send) {
        cancelDraftJob()
        val sendCommand = SendMessageCommand(
            sessionId = command.sessionId,
            clientMessageId = MessageId(command.requestId),
            text = command.text,
            attachmentIds = emptyList(),
            modelOverride = null,
            requestedAt = command.now,
        )
        commandExecutor.submit(sessionId) {
            val outcome = try {
                engine.send(sendCommand)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                CommandOutcome.Rejected(CommandRejection.STORAGE_ERROR)
            }
            reportOutcome(command.requestId, command.now, outcome)
        }
    }

    private fun submitCommand(requestId: String, now: Long, block: suspend () -> CommandOutcome) {
        commandExecutor.submit(sessionId) {
            val outcome = try {
                block()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                CommandOutcome.Rejected(CommandRejection.STORAGE_ERROR)
            }
            reportOutcome(requestId, now, outcome)
        }
    }

    private suspend fun reportOutcome(requestId: String, now: Long, outcome: CommandOutcome) {
        when (outcome) {
            is CommandOutcome.Accepted, CommandOutcome.Done -> {
                inbox.send(SessionAction.CommandAccepted(requestId))
            }

            is CommandOutcome.AlreadyRunning -> {
                inbox.send(
                    SessionAction.CommandFailed(
                        requestId = requestId,
                        message = "当前会话正在生成中，请等待完成或先停止",
                        now = now,
                    ),
                )
            }

            is CommandOutcome.Rejected -> {
                inbox.send(
                    SessionAction.CommandFailed(
                        requestId = requestId,
                        rejection = outcome.reason,
                        now = now,
                    ),
                )
            }
        }
    }

    private fun scheduleDraft(command: SessionUiCommand.PersistDraft) {
        cancelDraftJob()
        draftJob = scope.launch {
            delay(DRAFT_DEBOUNCE_MS)
            runCatching {
                if (command.text.isBlank()) {
                    repository.deleteDraft(command.sessionId)
                } else {
                    repository.saveDraft(command.sessionId, command.text, emptyList(), command.now)
                }
            }
        }
    }

    private fun cancelDraftJob() {
        draftJob?.cancel()
        draftJob = null
    }

    private fun resolveReadiness(override: ModelRef?) {
        scope.launch {
            val readiness = try {
                gateway.resolveReadiness(override)
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                ModelReadiness(ready = false, reason = ModelUnavailableReason.NOT_CONFIGURED)
            }
            inbox.send(SessionAction.ReadinessResolved(readiness, override))
        }
    }

    companion object {
        private const val DRAFT_DEBOUNCE_MS = 300L
    }
}
