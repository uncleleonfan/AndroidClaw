package com.androidclaw.feature.session

import androidx.lifecycle.ViewModel
import com.androidclaw.feature.session.list.SessionListEffect
import com.androidclaw.feature.session.list.SessionListIntent
import com.androidclaw.feature.session.list.SessionListStore
import com.androidclaw.feature.session.list.SessionListUiState
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

class SessionViewModel(private val store: SessionStore) : ViewModel() {
    val state: StateFlow<SessionUiState> = store.state
    val effects: Flow<SessionEffect> = store.effects

    fun onIntent(intent: SessionIntent) = store.onIntent(intent)
    fun flushDraft() = store.flushDraft()
    fun close() = store.close()

    override fun onCleared() {
        close()
    }
}

class SessionListViewModel(private val store: SessionListStore) : ViewModel() {
    val state: StateFlow<SessionListUiState> = store.state
    val effects: Flow<SessionListEffect> = store.effects

    fun onIntent(intent: SessionListIntent) = store.onIntent(intent)

    override fun onCleared() {
        store.close()
    }
}
