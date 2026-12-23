package com.androidclaw.feature.session

import androidx.compose.runtime.Immutable
import com.androidclaw.agent.core.model.AttachmentId
import com.androidclaw.agent.core.model.ContentBlock
import com.androidclaw.agent.core.model.GenerationError
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.agent.core.model.ModelCapability
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelUnavailableReason
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunSnapshot
import com.androidclaw.agent.core.model.RuntimeEvent
import com.androidclaw.agent.core.model.Session
import com.androidclaw.agent.core.model.SessionDetailSnapshot
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.SessionMode
import com.androidclaw.agent.core.model.SessionStatus
import com.androidclaw.agent.core.model.CommandRejection
import com.androidclaw.agent.core.model.TaskPhase
import com.androidclaw.agent.core.model.TitleSource
import com.androidclaw.feature.session.list.SessionListItemUi

enum class LoadPhase { LOADING, READY, FAILED }

enum class SendDisabledReason { EMPTY, GENERATING, MODEL_NOT_CONFIGURED, LOADING }

enum class SessionNoticeAction { OPEN_SETTINGS, RETRY_LOAD }

enum class ModelSettingsReason { USER, NOT_CONFIGURED, AUTH_FAILED }

@Immutable
data class UiError(val message: String)

/** 助手消息中的操作类内容块；Text / Reasoning 仍由 plainText / reasoningText 单独渲染。 */
sealed interface MessageBlockUi {
    @Immutable
    data class Text(val text: String) : MessageBlockUi

    @Immutable
    data class TaskCard(val data: ContentBlock.TaskCard) : MessageBlockUi

    @Immutable
    data class OperationStep(val data: ContentBlock.OperationStep) : MessageBlockUi

    @Immutable
    data class Confirmation(val data: ContentBlock.Confirmation) : MessageBlockUi

    @Immutable
    data class Handoff(val data: ContentBlock.Handoff) : MessageBlockUi
}

fun List<ContentBlock>.toOperationBlocks(): List<MessageBlockUi> = mapNotNull { block ->
    when (block) {
        is ContentBlock.TaskCard -> MessageBlockUi.TaskCard(block)
        is ContentBlock.OperationStep -> MessageBlockUi.OperationStep(block)
        is ContentBlock.Confirmation -> MessageBlockUi.Confirmation(block)
        is ContentBlock.Handoff -> MessageBlockUi.Handoff(block)
        is ContentBlock.Text, is ContentBlock.Reasoning, is ContentBlock.Image -> null
    }
}

@Immutable
data class MessageActionsUi(
    val canCopy: Boolean = true,
    val canShare: Boolean = false,
    val canEdit: Boolean = false,
    val canRetry: Boolean = false,
    val canRegenerate: Boolean = false,
)

@Immutable
data class MessageUi(
    val id: MessageId,
    val role: MessageRole,
    val blocks: List<MessageBlockUi>,
    val plainText: String,
    val reasoningText: String = "",
    val status: MessageStatus,
    val createdAt: Long,
    val modelLabel: String? = null,
    val usageLabel: String? = null,
    val error: GenerationError? = null,
    val notices: List<String> = emptyList(),
    val actions: MessageActionsUi = MessageActionsUi(),
)

@Immutable
data class ComposerUi(
    val text: String = "",
    val isEditing: Boolean = false,
    val editingMessageId: MessageId? = null,
    val canSend: Boolean = false,
    val disabledReason: SendDisabledReason? = null,
)

sealed interface GenerationUi {
    data object Idle : GenerationUi

    data class Busy(
        val runId: RunId? = null,
        val assistantMessageId: MessageId? = null,
        val stopping: Boolean = false,
        val taskPhase: TaskPhase? = null,
        val pendingConfirmationId: String? = null,
    ) : GenerationUi
}

@Immutable
data class SessionHeaderUi(
    val title: String = "新对话",
    val modelLabel: String = "",
    val modelCapabilities: Set<ModelCapability> = emptySet(),
    val isPinned: Boolean = false,
    val isArchived: Boolean = false,
)

@Immutable
data class ModelNoticeUi(
    val message: String,
    val actionLabel: String = "去配置",
    val reason: ModelSettingsReason = ModelSettingsReason.NOT_CONFIGURED,
)

@Immutable
data class NoticeUi(
    val message: String,
    val actionLabel: String? = null,
    val action: SessionNoticeAction? = null,
)

sealed interface SessionDialogUi {
    data class Rename(val currentTitle: String) : SessionDialogUi
    data class DeleteConfirm(
        val sessionId: SessionId,
        val title: String,
        val isRunning: Boolean,
    ) : SessionDialogUi
}

enum class SubmissionKind { SEND, RETRY, REGENERATE, EDIT }

@Immutable
data class PendingSubmission(
    val requestId: String,
    val kind: SubmissionKind,
    val composerBefore: ComposerUi,
)

@Immutable
data class SessionUiState(
    val sessionId: SessionId,
    val isNewUnsent: Boolean = true,
    val phase: LoadPhase = LoadPhase.LOADING,
    val loadError: UiError? = null,
    val header: SessionHeaderUi = SessionHeaderUi(),
    val messages: List<MessageUi> = emptyList(),
    val generation: GenerationUi = GenerationUi.Idle,
    val composer: ComposerUi = ComposerUi(),
    val modelNotice: ModelNoticeUi? = null,
    val notice: NoticeUi? = null,
    val dialog: SessionDialogUi? = null,
    val modelOverride: ModelRef? = null,
    val modelReady: Boolean = false,
    val activeRunSnapshot: RunSnapshot? = null,
    val pendingSubmission: PendingSubmission? = null,
    val readinessLoaded: Boolean = false,
    val hydrated: Boolean = false,
) {
    val isBusy: Boolean get() = generation is GenerationUi.Busy
}

sealed interface SessionEffect {
    data class OpenModelSettings(val reason: ModelSettingsReason = ModelSettingsReason.USER) : SessionEffect
    data class CopyText(val text: String) : SessionEffect
    data class ShareText(val text: String) : SessionEffect
    data class OpenLink(val url: String) : SessionEffect
    data class ShowSnackbar(val message: String) : SessionEffect
    data object NavigateBack : SessionEffect
    data object OpenAccessibilitySettings : SessionEffect
}

sealed interface SessionIntent {
    data class Load(val sessionId: SessionId) : SessionIntent
    data class Send(val text: String, val attachmentIds: List<AttachmentId> = emptyList()) : SessionIntent
    data class Stop(val runId: RunId? = null) : SessionIntent
    data class ResolveConfirmation(val confirmationId: String, val approve: Boolean) : SessionIntent
    data object OpenAccessibilitySettings : SessionIntent
    data class RetryGeneration(val assistantMessageId: MessageId) : SessionIntent
    data class Regenerate(val assistantMessageId: MessageId) : SessionIntent
    data class BeginEdit(val messageId: MessageId) : SessionIntent
    data class UpdateDraft(val text: String) : SessionIntent
    data class AddImageUris(val uris: List<String>) : SessionIntent
    data class RemoveAttachment(val attachmentId: AttachmentId) : SessionIntent
    data class SubmitEdit(val text: String, val attachmentIds: List<AttachmentId> = emptyList()) : SessionIntent
    data object CancelEdit : SessionIntent
    data class CopyMessage(val messageId: MessageId) : SessionIntent
    data class ShareMessage(val messageId: MessageId) : SessionIntent
    data class SelectModel(val ref: ModelRef) : SessionIntent
    data object OpenRenameDialog : SessionIntent
    data class Rename(val title: String) : SessionIntent
    data class TogglePin(val sessionId: SessionId) : SessionIntent
    data class ToggleArchive(val sessionId: SessionId) : SessionIntent
    data object RequestDelete : SessionIntent
    data object ConfirmDelete : SessionIntent
    data object DismissDialog : SessionIntent
    data object DismissNotice : SessionIntent
    data object RetryLoad : SessionIntent
    data class OpenModelSettings(
        val reason: ModelSettingsReason = ModelSettingsReason.USER,
    ) : SessionIntent
}

@Immutable
data class ActionMeta(val clientId: String, val now: Long)

sealed interface SessionAction {
    data class FromUi(val intent: SessionIntent, val meta: ActionMeta) : SessionAction
    data class RunSnapshotArrived(val snapshot: RunSnapshot?) : SessionAction
    data class RunTerminal(val event: RuntimeEvent.Terminal) : SessionAction
    data class HeaderObserved(val session: Session?) : SessionAction
    data class PathLoaded(val snapshot: SessionDetailSnapshot?) : SessionAction
    data class PathLoadFailed(val message: String) : SessionAction
    data class ReadinessResolved(val readiness: ModelReadiness, val override: ModelRef?) : SessionAction
    data object ConfigChanged : SessionAction
    data class CommandAccepted(val requestId: String) : SessionAction
    data class CommandFailed(
        val requestId: String,
        val rejection: CommandRejection? = null,
        val message: String? = null,
        val now: Long = 0L,
    ) : SessionAction
    data class OperationFailed(val message: String) : SessionAction
    data object SessionDeleted : SessionAction
}

sealed interface SessionUiCommand {
    data class EmitEffect(val effect: SessionEffect) : SessionUiCommand
    data class LoadPath(val sessionId: SessionId) : SessionUiCommand
    data class Send(
        val sessionId: SessionId,
        val text: String,
        val requestId: String,
        val now: Long,
    ) : SessionUiCommand

    data class Stop(val sessionId: SessionId, val runId: RunId?) : SessionUiCommand
    data class ResolveConfirmation(
        val sessionId: SessionId,
        val confirmationId: String,
        val approve: Boolean,
    ) : SessionUiCommand
    data class Retry(
        val sessionId: SessionId,
        val assistantMessageId: MessageId,
        val requestId: String,
        val now: Long,
    ) : SessionUiCommand

    data class Regenerate(
        val sessionId: SessionId,
        val assistantMessageId: MessageId,
        val requestId: String,
        val now: Long,
    ) : SessionUiCommand

    data class EditAndResend(
        val sessionId: SessionId,
        val messageId: MessageId,
        val text: String,
        val requestId: String,
        val now: Long,
    ) : SessionUiCommand

    data class PersistDraft(val sessionId: SessionId, val text: String, val now: Long) : SessionUiCommand
    data class RenameSession(
        val sessionId: SessionId,
        val title: String,
        val requestId: String,
        val now: Long,
    ) : SessionUiCommand

    data class SetPinned(val sessionId: SessionId, val pinned: Boolean, val now: Long) : SessionUiCommand
    data class SetArchived(val sessionId: SessionId, val archived: Boolean, val now: Long) : SessionUiCommand
    data class SetModelOverride(val sessionId: SessionId, val ref: ModelRef?, val now: Long) : SessionUiCommand
    data class DeleteSession(val sessionId: SessionId, val requestId: String) : SessionUiCommand
    data class ResolveReadiness(val override: ModelRef?) : SessionUiCommand
}

data class ReduceResult(
    val state: SessionUiState,
    val commands: List<SessionUiCommand> = emptyList(),
)

fun ModelReadiness.toModelLabel(): String {
    val name = displayName?.takeIf { it.isNotBlank() }
    val id = modelId?.takeIf { it.isNotBlank() }
    return when {
        name != null && id != null -> "$name · $id"
        name != null -> name
        id != null -> id
        else -> "未配置模型"
    }
}

fun ModelReadiness.toNotice(): ModelNoticeUi? {
    if (ready) return null
    val message = when (reason) {
        ModelUnavailableReason.NOT_CONFIGURED -> "尚未配置模型，配置后即可开始对话"
        ModelUnavailableReason.MISSING_API_KEY -> "模型密钥缺失，请重新填写 API Key"
        ModelUnavailableReason.MISSING_MODEL -> "尚未填写模型 ID"
        ModelUnavailableReason.INVALID_BASE_URL -> "Base URL 无效，请检查配置"
        null -> "模型当前不可用，请检查配置"
    }
    val settingsReason = if (reason == ModelUnavailableReason.MISSING_API_KEY) {
        ModelSettingsReason.AUTH_FAILED
    } else {
        ModelSettingsReason.NOT_CONFIGURED
    }
    return ModelNoticeUi(message = message, reason = settingsReason)
}

fun CommandRejection.toUserMessage(): String = when (this) {
    CommandRejection.EMPTY_INPUT -> "请输入内容后再发送"
    CommandRejection.CONFIG_MISSING -> "尚未配置模型，请先完成模型设置"
    CommandRejection.SESSION_NOT_FOUND -> "会话不存在或已被删除"
    CommandRejection.MESSAGE_NOT_FOUND -> "目标消息不存在"
    CommandRejection.STALE_STATE -> "会话状态已变化，请重试"
    CommandRejection.UNSUPPORTED_ATTACHMENT -> "当前版本暂不支持图片附件"
    CommandRejection.CONTEXT_OVERFLOW -> "内容超出模型上下文限制，请缩短后重试"
    CommandRejection.STORAGE_ERROR -> "保存失败，请检查存储空间后重试"
}

fun GenerationError.userMessage(): String {
    val code = this.code
    return when (code) {
        GenerationErrorCode.NO_NETWORK -> "网络不可用，请检查网络连接"
        GenerationErrorCode.CONNECT_TIMEOUT -> "连接模型服务超时"
        GenerationErrorCode.STREAM_TIMEOUT -> "生成响应超时"
        GenerationErrorCode.STREAM_INTERRUPTED -> "响应意外中断，已保留部分内容"
        GenerationErrorCode.RATE_LIMITED -> "请求过于频繁，请稍后重试"
        GenerationErrorCode.QUOTA_EXCEEDED -> "额度不足或账户受限，请检查服务商账户"
        GenerationErrorCode.AUTH_FAILED -> "鉴权失败，请检查 API Key"
        GenerationErrorCode.MODEL_NOT_FOUND -> "模型不存在或当前不可用"
        GenerationErrorCode.INVALID_REQUEST -> "请求参数无效"
        GenerationErrorCode.CONTEXT_OVERFLOW -> "上下文超出模型限制，请缩短对话或新开会话"
        GenerationErrorCode.CONTENT_FILTERED -> "内容被服务商安全策略拦截"
        GenerationErrorCode.PROVIDER_ERROR -> "模型服务暂时不可用"
        GenerationErrorCode.INVALID_RESPONSE -> "模型返回了无法解析的响应"
        GenerationErrorCode.CONFIG_MISSING -> "尚未配置模型，请先完成模型设置"
        GenerationErrorCode.PROCESS_INTERRUPTED -> "生成被系统中断"
        GenerationErrorCode.STORAGE_ERROR -> "本地存储异常"
        GenerationErrorCode.UNKNOWN -> "生成失败，请重试"
    }
}

fun Session.toHeaderUi(
    modelLabel: String = "",
    capabilities: Set<ModelCapability> = emptySet(),
): SessionHeaderUi = SessionHeaderUi(
    title = title,
    modelLabel = modelLabel,
    modelCapabilities = capabilities,
    isPinned = isPinned,
    isArchived = isArchived,
)

fun Session.toListItem(): SessionListItemUi = SessionListItemUi(
    id = id,
    title = title,
    preview = preview.ifBlank { "新对话" },
    lastActivityAt = lastActivityAt,
    isPinned = isPinned,
    isArchived = isArchived,
    status = status,
    mode = mode,
    titleSource = titleSource,
)

fun SessionDetailSnapshot.messagesToUi(): List<MessageUi> = messages.map { message ->
    val actions = when (message.role) {
        MessageRole.USER -> MessageActionsUi(canCopy = true, canEdit = true)
        MessageRole.ASSISTANT -> MessageActionsUi(
            canCopy = true,
            canShare = true,
            canRetry = message.status == MessageStatus.FAILED,
            canRegenerate = message.status != MessageStatus.PENDING && message.status != MessageStatus.STREAMING,
        )
        MessageRole.TOOL -> MessageActionsUi(canCopy = true)
    }
    val notices = buildList {
        if (message.status == MessageStatus.STOPPED) add("已停止生成")
        if (message.status == MessageStatus.FAILED && message.plainText.isNotBlank()) add("内容可能不完整")
    }
    MessageUi(
        id = message.id,
        role = message.role,
        blocks = message.content.blocks.toOperationBlocks(),
        plainText = message.plainText,
        reasoningText = message.content.reasoningText(),
        status = message.status,
        createdAt = message.createdAt,
        modelLabel = message.modelSnapshot?.displayName ?: message.modelSnapshot?.modelId,
        usageLabel = message.usage?.let { usage ->
            val prompt = usage.promptTokens
            val completion = usage.completionTokens
            if (prompt != null || completion != null) "输入 ${prompt ?: "-"} · 输出 ${completion ?: "-"}" else null
        },
        error = message.error,
        notices = notices,
        actions = actions,
    )
}
