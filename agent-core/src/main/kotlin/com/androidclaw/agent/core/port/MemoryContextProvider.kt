package com.androidclaw.agent.core.port

import com.androidclaw.agent.core.model.Session
import com.androidclaw.agent.core.model.SessionId

data class MemoryItem(
    val id: String,
    val content: String,
)

/** 长时记忆检索端口；首期使用空实现，记忆模块落地后注入真实实现。 */
interface MemoryContextProvider {
    suspend fun recall(session: Session?, query: String, limitTokens: Int): List<MemoryItem>
}

object NoOpMemoryContextProvider : MemoryContextProvider {
    override suspend fun recall(session: Session?, query: String, limitTokens: Int): List<MemoryItem> = emptyList()
}
