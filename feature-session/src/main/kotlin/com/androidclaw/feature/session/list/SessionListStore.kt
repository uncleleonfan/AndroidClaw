package com.androidclaw.feature.session.list

import com.androidclaw.agent.core.engine.ConversationEngine
import com.androidclaw.agent.core.engine.SessionCommandExecutor
import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.IdGenerator
import com.androidclaw.agent.core.port.SessionRepository
import com.androidclaw.feature.session.ActionMeta
import com.androidclaw.feature.session.toListItem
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
 * 会话列表的单 actor MVI Store。搜索输入 250ms 防抖并取消旧查询；
 * 重命名/置顶/归档/删除均在应用级命令队列中按会话串行执行。
 */
class SessionListStore(
    private val repository: SessionRepository,
    private val engine: ConversationEngine,
    private val commandExecutor: SessionCommandExecutor,
    private val clock: Clock,
    private val idGenerator: IdGenerator,
    private val scope: CoroutineScope,
) {
    private val inbox = Channel<SessionListAction>(Channel.UNLIMITED)
    private val _state = MutableStateFlow(SessionListUiState())
    val state: StateFlow<SessionListUiState> = _state.asStateFlow()

    private val _effects = Channel<SessionListEffect>(Channel.UNLIMITED)
    val effects: Flow<SessionListEffect> = _effects.receiveAsFlow()

    private var observeJob: Job? = null

    init {
        scope.launch {
            for (action in inbox) {
                val result = SessionListReducer.reduce(_state.value, action)
                _state.value = result.state
                for (command in result.commands) {
                    handle(command)
                }
            }
        }
        val initial = _state.value
        reloadObserver(initial.query, initial.filter, 0)
    }

    fun onIntent(intent: SessionListIntent) {
        inbox.trySend(
            SessionListAction.FromUi(
                intent = intent,
                meta = ActionMeta(clientId = idGenerator.newId(), now = clock.now()),
            ),
        )
    }

    fun close() {
        observeJob?.cancel()
        observeJob = null
        scope.cancel()
    }

    private suspend fun handle(command: SessionListCommand) {
        when (command) {
            is SessionListCommand.EmitEffect -> {
                _effects.trySend(command.effect)
            }

            is SessionListCommand.ObserveSessions -> {
                reloadObserver(command.query, command.filter, command.debounceMs)
            }

            is SessionListCommand.RenameSession -> {
                commandExecutor.submit(command.sessionId) {
                    val ok = runCatching {
                        repository.renameSession(command.sessionId, command.title, command.now)
                    }.getOrDefault(false)
                    if (!ok) {
                        inbox.trySend(SessionListAction.CommandFailed(command.requestId, "重命名失败，请重试"))
                    }
                }
            }

            is SessionListCommand.SetPinned -> {
                commandExecutor.submit(command.sessionId) {
                    val ok = runCatching {
                        repository.setPinned(command.sessionId, command.pinned, command.now)
                    }.getOrDefault(false)
                    if (!ok) {
                        inbox.trySend(
                            SessionListAction.CommandFailed(
                                command.requestId,
                                if (command.pinned) "置顶失败，请重试" else "取消置顶失败，请重试",
                            ),
                        )
                    }
                }
            }

            is SessionListCommand.SetArchived -> {
                commandExecutor.submit(command.sessionId) {
                    if (command.archived) {
                        runCatching { engine.stop(command.sessionId, null) }
                    }
                    val ok = runCatching {
                        repository.setArchived(command.sessionId, command.archived, command.now)
                    }.getOrDefault(false)
                    if (!ok) {
                        inbox.trySend(
                            SessionListAction.CommandFailed(
                                command.requestId,
                                if (command.archived) "归档失败，请重试" else "取消归档失败，请重试",
                            ),
                        )
                    }
                }
            }

            is SessionListCommand.DeleteSession -> {
                commandExecutor.submit(command.sessionId) {
                    runCatching { engine.stop(command.sessionId, null) }
                    val removed = runCatching {
                        repository.deleteSession(command.sessionId)
                    }.getOrDefault(false)
                    if (removed) {
                        inbox.trySend(SessionListAction.SessionRemoved(command.sessionId))
                    } else {
                        inbox.trySend(SessionListAction.CommandFailed(command.requestId, "删除会话失败，请重试"))
                    }
                }
            }
        }
    }

    private fun reloadObserver(query: String, filter: com.androidclaw.agent.core.port.SessionFilter, debounceMs: Long) {
        observeJob?.cancel()
        observeJob = scope.launch {
            if (debounceMs > 0) delay(debounceMs)
            try {
                repository.observeSessions(query, filter).collect { sessions ->
                    inbox.send(
                        SessionListAction.SessionsObserved(
                            query = query,
                            filter = filter,
                            sessions = sessions.map { it.toListItem() },
                        ),
                    )
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                inbox.send(
                    SessionListAction.LoadFailed(
                        query = query,
                        filter = filter,
                        message = t.message ?: "加载会话列表失败",
                    ),
                )
            }
        }
    }
}
