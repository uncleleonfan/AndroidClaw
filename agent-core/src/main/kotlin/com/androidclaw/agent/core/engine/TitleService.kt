package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.ModelRole
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.RunTerminalHook
import com.androidclaw.agent.core.model.RuntimeEvent
import com.androidclaw.agent.core.model.TitleSource
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.SessionRepository
import com.androidclaw.agent.core.port.TextCompletionRequest
import kotlinx.coroutines.CancellationException

/**
 * 自动标题：只在会话仍为 AUTO 且首轮对话正常完成后尝试；失败、超时或返回空内容时静默保留本地标题。
 * 通过 updateAutoTitle 的 CAS 条件保证不会覆盖用户手动重命名。
 */
class TitleService(
    private val repository: SessionRepository,
    private val gateway: ChatModelGateway,
    private val clock: Clock,
) : RunTerminalHook {
    override suspend fun onTerminal(event: RuntimeEvent.Terminal) {
        if (event.status != RunStatus.COMPLETED) return
        val session = repository.getSession(event.sessionId) ?: return
        if (session.titleSource != TitleSource.AUTO) return

        val path = repository.getActivePath(event.sessionId)
        val firstUser = path.firstOrNull { it.role == MessageRole.USER } ?: return
        val assistant = path.firstOrNull { it.id == event.assistantMessageId } ?: return
        // 仅在首轮回答完成时生成标题，避免多轮或重试过程中的额外模型调用。
        if (assistant.parentId != firstUser.id) return

        val prompt = firstUser.plainText.ifBlank { firstUser.content.toPlainText() }
            .replace(Regex("\\s+"), " ")
            .trim()
            .take(TAIL_CHARS)
        if (prompt.isEmpty()) return

        val result = try {
            gateway.completeText(
                role = ModelRole.SUMMARY,
                request = TextCompletionRequest(
                    systemPrompt = TITLE_SYSTEM_PROMPT,
                    userPrompt = prompt,
                    maxOutputTokens = 48,
                    temperature = 0.3,
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            return
        }
        val title = sanitizeTitle(result.text) ?: return
        if (title == session.title) return
        repository.updateAutoTitle(event.sessionId, title, firstUser.id, clock.now())
    }

    companion object {
        private const val TAIL_CHARS = 500
        private const val TITLE_SYSTEM_PROMPT =
            "Summarize the user's request as a short conversation title in the same language. " +
                "Output only the title, no quotes, no prefix, no newline, at most 16 Chinese characters or 8 English words."

        /** 会话创建时的本地临时标题：压缩空白并截断。 */
        fun localTitle(text: String): String {
            val cleaned = text.replace(Regex("\\s+"), " ").trim()
            if (cleaned.isEmpty()) return "新对话"
            return cleaned.take(24)
        }

        fun sanitizeTitle(raw: String): String? {
            var value = raw.replace(Regex("\\s+"), " ").trim()
            value = value.removePrefix("标题：").removePrefix("标题:").removePrefix("Title:").removePrefix("title:")
            value = value.trim().trim('"', '\'', '“', '”', '「', '」', '《', '》', '.', '。', ':', '：')
            if (value.isEmpty()) return null
            return value.take(24)
        }
    }
}
