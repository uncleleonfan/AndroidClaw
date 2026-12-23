package com.androidclaw.feature.session.list

import androidx.compose.runtime.Immutable
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.SessionMode
import com.androidclaw.agent.core.model.SessionStatus
import com.androidclaw.agent.core.model.TitleSource
import com.androidclaw.agent.core.port.SessionFilter
import com.androidclaw.feature.session.ActionMeta
import com.androidclaw.feature.session.UiError
import com.androidclaw.feature.session.toListItem

@Immutable
data class SessionListItemUi(
    val id: SessionId,
    val title: String,
    val preview: String,
    val lastActivityAt: Long,
    val isPinned: Boolean,
    val isArchived: Boolean,
    val status: SessionStatus,
    val mode: SessionMode,
    val titleSource: TitleSource,
)

enum class SessionListEmpty { NO_SESSIONS, NO_MATCH, NO_ARCHIVED }

sealed interface SessionListDialogUi {
    data class Rename(val sessionId: SessionId, val currentTitle: String) : SessionListDialogUi
    data class DeleteConfirm(
        val sessionId: SessionId,
        val title: String,
        val isRunning: Boolean,
    ) : SessionListDialogUi

    data class ArchiveConfirm(val sessionId: SessionId, val title: String) : SessionListDialogUi
}

@Immutable
data class SessionListUiState(
    val query: String = "",
    val filter: SessionFilter = SessionFilter.ALL,
    val sessions: List<SessionListItemUi> = emptyList(),
    val isLoading: Boolean = true,
    val loadError: UiError? = null,
    val emptyState: SessionListEmpty? = null,
    val dialog: SessionListDialogUi? = null,
)

sealed interface SessionListIntent {
    data class QueryChanged(val query: String) : SessionListIntent
    data class FilterChanged(val filter: SessionFilter) : SessionListIntent
    data object RetryLoad : SessionListIntent
    data class RequestRename(val id: SessionId) : SessionListIntent
    data class ConfirmRename(val id: SessionId, val title: String) : SessionListIntent
    data class TogglePin(val id: SessionId) : SessionListIntent
    data class ToggleArchive(val id: SessionId) : SessionListIntent
    data class RequestDelete(val id: SessionId) : SessionListIntent
    data class ConfirmDelete(val id: SessionId) : SessionListIntent
    data class ConfirmArchive(val id: SessionId) : SessionListIntent
    data object DismissDialog : SessionListIntent
}

sealed interface SessionListEffect {
    data class ShowSnackbar(val message: String) : SessionListEffect
    data class SessionRemoved(val sessionId: SessionId) : SessionListEffect
}

sealed interface SessionListAction {
    data class FromUi(val intent: SessionListIntent, val meta: ActionMeta) : SessionListAction
    data class SessionsObserved(
        val query: String,
        val filter: SessionFilter,
        val sessions: List<SessionListItemUi>,
    ) : SessionListAction

    data class LoadFailed(
        val query: String,
        val filter: SessionFilter,
        val message: String,
    ) : SessionListAction

    data class CommandFailed(val requestId: String, val message: String) : SessionListAction
    data class SessionRemoved(val sessionId: SessionId) : SessionListAction
}

sealed interface SessionListCommand {
    data class EmitEffect(val effect: SessionListEffect) : SessionListCommand
    data class ObserveSessions(
        val query: String,
        val filter: SessionFilter,
        val debounceMs: Long,
    ) : SessionListCommand

    data class RenameSession(
        val sessionId: SessionId,
        val title: String,
        val requestId: String,
        val now: Long,
    ) : SessionListCommand

    data class SetPinned(
        val sessionId: SessionId,
        val pinned: Boolean,
        val now: Long,
        val requestId: String,
    ) : SessionListCommand

    data class SetArchived(
        val sessionId: SessionId,
        val archived: Boolean,
        val now: Long,
        val requestId: String,
    ) : SessionListCommand

    data class DeleteSession(val sessionId: SessionId, val requestId: String) : SessionListCommand
}

data class SessionListReduceResult(
    val state: SessionListUiState,
    val commands: List<SessionListCommand> = emptyList(),
)

object SessionListReducer {
    private const val SEARCH_DEBOUNCE_MS = 250L
    private const val MAX_TITLE_LENGTH = 80

    fun reduce(state: SessionListUiState, action: SessionListAction): SessionListReduceResult {
        return when (action) {
            is SessionListAction.FromUi -> reduceIntent(state, action.intent, action.meta)
            is SessionListAction.SessionsObserved -> {
                if (action.query != state.query || action.filter != state.filter) {
                    SessionListReduceResult(state)
                } else {
                    val empty = when {
                        action.sessions.isNotEmpty() -> null
                        action.filter == SessionFilter.ARCHIVED -> SessionListEmpty.NO_ARCHIVED
                        action.query.isNotBlank() -> SessionListEmpty.NO_MATCH
                        else -> SessionListEmpty.NO_SESSIONS
                    }
                    SessionListReduceResult(
                        state.copy(
                            sessions = action.sessions,
                            isLoading = false,
                            loadError = null,
                            emptyState = empty,
                        ),
                    )
                }
            }

            is SessionListAction.LoadFailed -> {
                if (action.query != state.query || action.filter != state.filter) {
                    SessionListReduceResult(state)
                } else {
                    SessionListReduceResult(
                        state.copy(
                            isLoading = false,
                            loadError = UiError(action.message),
                            emptyState = null,
                        ),
                    )
                }
            }

            is SessionListAction.CommandFailed -> SessionListReduceResult(
                state,
                listOf(SessionListCommand.EmitEffect(SessionListEffect.ShowSnackbar(action.message))),
            )

            is SessionListAction.SessionRemoved -> SessionListReduceResult(
                state,
                listOf(
                    SessionListCommand.EmitEffect(SessionListEffect.SessionRemoved(action.sessionId)),
                    SessionListCommand.EmitEffect(SessionListEffect.ShowSnackbar("会话已删除")),
                ),
            )
        }
    }

    private fun reduceIntent(
        state: SessionListUiState,
        intent: SessionListIntent,
        meta: ActionMeta,
    ): SessionListReduceResult {
        return when (intent) {
        is SessionListIntent.QueryChanged -> SessionListReduceResult(
            state.copy(query = intent.query),
            listOf(SessionListCommand.ObserveSessions(intent.query, state.filter, SEARCH_DEBOUNCE_MS)),
        )

        is SessionListIntent.FilterChanged -> SessionListReduceResult(
            state.copy(filter = intent.filter),
            listOf(SessionListCommand.ObserveSessions(state.query, intent.filter, 0)),
        )

        SessionListIntent.RetryLoad -> SessionListReduceResult(
            state.copy(isLoading = true, loadError = null),
            listOf(SessionListCommand.ObserveSessions(state.query, state.filter, 0)),
        )

        is SessionListIntent.RequestRename -> {
            val item = state.sessions.firstOrNull { it.id == intent.id } ?: return SessionListReduceResult(state)
            SessionListReduceResult(state.copy(dialog = SessionListDialogUi.Rename(item.id, item.title)))
        }

        is SessionListIntent.ConfirmRename -> {
            val title = intent.title.trim()
            if (title.isEmpty() || title.length > MAX_TITLE_LENGTH) {
                SessionListReduceResult(
                    state,
                    listOf(
                        SessionListCommand.EmitEffect(
                            SessionListEffect.ShowSnackbar("标题长度需为 1–$MAX_TITLE_LENGTH 个字符"),
                        ),
                    ),
                )
            } else {
                SessionListReduceResult(
                    state.copy(dialog = null),
                    listOf(
                        SessionListCommand.RenameSession(intent.id, title, meta.clientId, meta.now),
                    ),
                )
            }
        }

        is SessionListIntent.TogglePin -> {
            val item = state.sessions.firstOrNull { it.id == intent.id } ?: return SessionListReduceResult(state)
            if (item.isArchived) return SessionListReduceResult(state)
            SessionListReduceResult(
                state,
                listOf(SessionListCommand.SetPinned(item.id, !item.isPinned, meta.now, meta.clientId)),
            )
        }

        is SessionListIntent.ToggleArchive -> {
            val item = state.sessions.firstOrNull { it.id == intent.id } ?: return SessionListReduceResult(state)
            if (!item.isArchived && item.status == SessionStatus.RUNNING) {
                SessionListReduceResult(state.copy(dialog = SessionListDialogUi.ArchiveConfirm(item.id, item.title)))
            } else {
                SessionListReduceResult(
                    state,
                    listOf(SessionListCommand.SetArchived(item.id, !item.isArchived, meta.now, meta.clientId)),
                )
            }
        }

        is SessionListIntent.RequestDelete -> {
            val item = state.sessions.firstOrNull { it.id == intent.id } ?: return SessionListReduceResult(state)
            SessionListReduceResult(
                state.copy(
                    dialog = SessionListDialogUi.DeleteConfirm(
                        sessionId = item.id,
                        title = item.title,
                        isRunning = item.status == SessionStatus.RUNNING,
                    ),
                ),
            )
        }

        is SessionListIntent.ConfirmDelete -> SessionListReduceResult(
            state.copy(dialog = null),
            listOf(SessionListCommand.DeleteSession(intent.id, meta.clientId)),
        )

        is SessionListIntent.ConfirmArchive -> SessionListReduceResult(
            state.copy(dialog = null),
            listOf(SessionListCommand.SetArchived(intent.id, true, meta.now, meta.clientId)),
        )

        SessionListIntent.DismissDialog -> SessionListReduceResult(state.copy(dialog = null))
        }
    }
}
