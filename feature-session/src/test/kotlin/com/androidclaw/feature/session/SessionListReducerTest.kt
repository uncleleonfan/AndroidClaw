package com.androidclaw.feature.session

import com.androidclaw.agent.core.model.Session
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.SessionMode
import com.androidclaw.agent.core.model.SessionStatus
import com.androidclaw.agent.core.port.SessionFilter
import com.androidclaw.feature.session.list.SessionListAction
import com.androidclaw.feature.session.list.SessionListCommand
import com.androidclaw.feature.session.list.SessionListDialogUi
import com.androidclaw.feature.session.list.SessionListEffect
import com.androidclaw.feature.session.list.SessionListEmpty
import com.androidclaw.feature.session.list.SessionListIntent
import com.androidclaw.feature.session.list.SessionListReducer
import com.androidclaw.feature.session.list.SessionListUiState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionListReducerTest {
    private val meta = ActionMeta("list-req", 1_000L)
    private val sessionId = SessionId("s1")

    private fun item(
        id: String = "s1",
        status: SessionStatus = SessionStatus.IDLE,
        archived: Boolean = false,
        pinned: Boolean = false,
    ) = Session(
        id = SessionId(id),
        title = "标题 $id",
        status = status,
        pinnedAt = if (pinned) 900L else null,
        archivedAt = if (archived) 950L else null,
        createdAt = 100,
        updatedAt = 100,
        lastActivityAt = 100,
    ).toListItem()

    private fun intent(state: SessionListUiState, value: SessionListIntent): Pair<SessionListUiState, List<SessionListCommand>> {
        val result = SessionListReducer.reduce(state, SessionListAction.FromUi(value, meta))
        return result.state to result.commands
    }

    @Test
    fun query_changes_use_debounce_and_stale_results_are_dropped() {
        val initial = SessionListUiState(isLoading = true)
        val (typed, typedCommands) = intent(initial, SessionListIntent.QueryChanged("kotlin"))
        assertEquals("kotlin", typed.query)
        assertEquals(
            SessionListCommand.ObserveSessions("kotlin", SessionFilter.ALL, 250),
            typedCommands.single(),
        )

        val (filtered, filterCommands) = intent(typed, SessionListIntent.FilterChanged(SessionFilter.CHAT))
        assertEquals(
            SessionListCommand.ObserveSessions("kotlin", SessionFilter.CHAT, 0),
            filterCommands.single(),
        )

        val stale = SessionListReducer.reduce(
            filtered,
            SessionListAction.SessionsObserved("old", SessionFilter.CHAT, listOf(item())),
        )
        assertTrue(stale.state.sessions.isEmpty())
        assertTrue(stale.state.isLoading)

        val fresh = SessionListReducer.reduce(
            filtered,
            SessionListAction.SessionsObserved("kotlin", SessionFilter.CHAT, listOf(item())),
        )
        assertEquals(1, fresh.state.sessions.size)
        assertTrue(!fresh.state.isLoading)
        assertNull(fresh.state.emptyState)
        assertNull(fresh.state.loadError)
    }

    @Test
    fun empty_and_error_states_are_derived_from_query_and_filter() {
        val noSessions = SessionListReducer.reduce(
            SessionListUiState(),
            SessionListAction.SessionsObserved("", SessionFilter.ALL, emptyList()),
        ).state
        assertEquals(SessionListEmpty.NO_SESSIONS, noSessions.emptyState)

        val noMatch = SessionListReducer.reduce(
            SessionListUiState(query = "缺失"),
            SessionListAction.SessionsObserved("缺失", SessionFilter.ALL, emptyList()),
        ).state
        assertEquals(SessionListEmpty.NO_MATCH, noMatch.emptyState)

        val noArchived = SessionListReducer.reduce(
            SessionListUiState(filter = SessionFilter.ARCHIVED),
            SessionListAction.SessionsObserved("", SessionFilter.ARCHIVED, emptyList()),
        ).state
        assertEquals(SessionListEmpty.NO_ARCHIVED, noArchived.emptyState)

        val failed = SessionListReducer.reduce(
            SessionListUiState(),
            SessionListAction.LoadFailed("", SessionFilter.ALL, "数据库异常"),
        ).state
        assertTrue(!failed.isLoading)
        assertEquals("数据库异常", failed.loadError?.message)
        assertNull(failed.emptyState)
    }

    @Test
    fun rename_pin_archive_and_delete_follow_dialog_rules() {
        val running = item(status = SessionStatus.RUNNING)
        val state = SessionListUiState(
            sessions = listOf(running),
            isLoading = false,
        )

        val (renameDialog, _) = intent(state, SessionListIntent.RequestRename(running.id))
        assertEquals(SessionListDialogUi.Rename(running.id, "标题 s1"), renameDialog.dialog)

        val (_, invalidRename) = intent(renameDialog, SessionListIntent.ConfirmRename(running.id, "  "))
        assertTrue(
            (invalidRename.single() as SessionListCommand.EmitEffect).effect is SessionListEffect.ShowSnackbar,
        )

        val (renamed, renameCommands) = intent(renameDialog, SessionListIntent.ConfirmRename(running.id, "  新标题 "))
        assertNull(renamed.dialog)
        assertEquals(
            SessionListCommand.RenameSession(running.id, "新标题", "list-req", 1_000),
            renameCommands.single(),
        )

        val (_, pinCommands) = intent(state, SessionListIntent.TogglePin(running.id))
        assertEquals(
            SessionListCommand.SetPinned(running.id, true, 1_000, "list-req"),
            pinCommands.single(),
        )
        val archivedItem = state.copy(sessions = listOf(item(archived = true)), isLoading = false)
        val (_, archivedPin) = intent(archivedItem, SessionListIntent.TogglePin(running.id))
        assertTrue(archivedPin.isEmpty())

        val (archiveDialog, archiveDialogCommands) = intent(state, SessionListIntent.ToggleArchive(running.id))
        assertTrue(archiveDialogCommands.isEmpty())
        assertEquals(
            SessionListDialogUi.ArchiveConfirm(running.id, "标题 s1"),
            archiveDialog.dialog,
        )
        val (afterArchive, archiveCommands) = intent(archiveDialog, SessionListIntent.ConfirmArchive(running.id))
        assertNull(afterArchive.dialog)
        assertEquals(
            SessionListCommand.SetArchived(running.id, true, 1_000, "list-req"),
            archiveCommands.single(),
        )

        val idle = state.copy(sessions = listOf(item()), isLoading = false)
        val (_, idleArchiveCommands) = intent(idle, SessionListIntent.ToggleArchive(sessionId))
        assertEquals(
            SessionListCommand.SetArchived(sessionId, true, 1_000, "list-req"),
            idleArchiveCommands.single(),
        )

        val (deleteDialog, _) = intent(state, SessionListIntent.RequestDelete(sessionId))
        val dialog = deleteDialog.dialog as SessionListDialogUi.DeleteConfirm
        assertTrue(dialog.isRunning)
        val (afterDelete, deleteCommands) = intent(deleteDialog, SessionListIntent.ConfirmDelete(sessionId))
        assertNull(afterDelete.dialog)
        assertEquals(
            SessionListCommand.DeleteSession(sessionId, "list-req"),
            deleteCommands.single(),
        )

        val (dismissed, _) = intent(renameDialog, SessionListIntent.DismissDialog)
        assertNull(dismissed.dialog)
    }

    @Test
    fun command_failure_emits_snackbar() {
        val result = SessionListReducer.reduce(
            SessionListUiState(),
            SessionListAction.CommandFailed("req", "删除会话失败，请重试"),
        )
        assertEquals(
            SessionListEffect.ShowSnackbar("删除会话失败，请重试"),
            (result.commands.single() as SessionListCommand.EmitEffect).effect,
        )
    }
}
