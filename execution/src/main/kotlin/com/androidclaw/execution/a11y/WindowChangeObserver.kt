package com.androidclaw.execution.a11y

import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** 把无障碍窗口事件转成一次性的「界面已变化」信号。 */
class WindowChangeObserver {
    private val changes = MutableSharedFlow<Unit>(
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    fun onEvent(event: AccessibilityEvent) {
        if (event.eventType in WATCHED_EVENTS) {
            changes.tryEmit(Unit)
        }
    }

    suspend fun awaitChange(timeoutMs: Long): Boolean = withTimeoutOrNull(timeoutMs) {
        changes.first()
        true
    } ?: false

    private companion object {
        val WATCHED_EVENTS = setOf(
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_VIEW_CLICKED,
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED,
        )
    }
}
