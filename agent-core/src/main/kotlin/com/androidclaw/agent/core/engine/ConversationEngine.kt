package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.CommandOutcome
import com.androidclaw.agent.core.model.ContentBlock
import com.androidclaw.agent.core.model.CommandRejection
import com.androidclaw.agent.core.model.EditAndResendCommand
import com.androidclaw.agent.core.model.IdGenerator
import com.androidclaw.agent.core.model.MessageContent
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelSnapshot
import com.androidclaw.agent.core.model.RegenerateCommand
import com.androidclaw.agent.core.model.RetryCommand
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunSpec
import com.androidclaw.agent.core.model.SendMessageCommand
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.TaskCardStatus
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.EditResendCommit
import com.androidclaw.agent.core.port.RegenerateCommit
import com.androidclaw.agent.core.port.RetryCommit
import com.androidclaw.agent.core.port.SendCommit
import com.androidclaw.agent.core.port.SessionRepository
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 会话命令入口：校验前置条件、单事务落库、启动运行时。
 * 方法在「接受命令」后立即返回，不等待生成完成；所有变更按会话串行执行。
 */
class ConversationEngine(
    private val repository: SessionRepository,
    private val runtime: ConversationRuntime,
    private val gateway: ChatModelGateway,
    private val assembler: ContextAssembler,
    private val idGenerator: IdGenerator,
    private val clock: Clock,
    private val intentRouter: IntentRouter = IntentRouter(),
) {
    private val sessionLocks = ConcurrentHashMap<SessionId, Mutex>()

    private fun lockFor(sessionId: SessionId): Mutex =
        sessionLocks.computeIfAbsent(sessionId) { Mutex() }

    suspend fun resolveConfirmation(sessionId: SessionId, confirmationId: String, approve: Boolean): Boolean =
        lockFor(sessionId).withLock {
            runtime.resolveConfirmation(sessionId, confirmationId, approve)
        }

    suspend fun send(command: SendMessageCommand): CommandOutcome = lockFor(command.sessionId).withLock {
        runtime.ensureRecovered()
        if (command.attachmentIds.isNotEmpty()) {
            return@withLock CommandOutcome.Rejected(CommandRejection.UNSUPPORTED_ATTACHMENT)
        }
        if (command.text.isBlank()) {
            return@withLock CommandOutcome.Rejected(CommandRejection.EMPTY_INPUT)
        }
        val routed = intentRouter.route(
            utterance = command.text,
            activeRun = runtime.activeRunView(command.sessionId),
        )
        when (routed) {
            is RoutedIntent.Control -> {
                runtime.clearSuspendedTask(command.sessionId)
                runtime.cancel(command.sessionId, null)
                return@withLock CommandOutcome.Done
            }
            is RoutedIntent.ResumeSuspended -> {
                val suspended = runtime.suspendedTask(command.sessionId)
                runtime.clearSuspendedTask(command.sessionId)
                if (suspended != null) {
                    return@withLock sendInternal(
                        command = command,
                        taskGoal = suspended.goal,
                        taskAppName = suspended.appName,
                        taskPackageName = suspended.packageName,
                        resumeNote = routed.text,
                    )
                }
            }
            is RoutedIntent.AppTask -> {
                return@withLock sendInternal(
                    command = command,
                    taskGoal = routed.goal,
                    taskAppName = routed.appHint,
                    taskPackageName = null,
                    resumeNote = null,
                )
            }
            is RoutedIntent.Chat -> Unit
        }
        sendInternal(command)
    }

    private suspend fun sendInternal(
        command: SendMessageCommand,
        taskGoal: String? = null,
        taskAppName: String? = null,
        taskPackageName: String? = null,
        resumeNote: String? = null,
    ): CommandOutcome {
        val session = repository.getSession(command.sessionId)
        repository.getActiveRun(command.sessionId)?.let {
            return CommandOutcome.AlreadyRunning(it.id)
        }
        val effectiveOverride = command.modelOverride ?: session?.modelOverride
        val readiness = gateway.resolveReadiness(effectiveOverride)
        if (!readiness.ready || readiness.modelId.isNullOrBlank()) {
            return CommandOutcome.Rejected(CommandRejection.CONFIG_MISSING)
        }
        if (!fitsContext(command.text, readiness)) {
            return CommandOutcome.Rejected(CommandRejection.CONTEXT_OVERFLOW)
        }

        val assistantMessageId = MessageId(idGenerator.newId())
        val runId = RunId(idGenerator.newId())
        val model = readiness.toSnapshot()
        val initialContent = taskGoal?.let { goal ->
            MessageContent(
                blocks = listOf(
                    ContentBlock.TaskCard(
                        id = "card-${runId.value}",
                        goal = goal,
                        appName = taskAppName,
                        packageName = taskPackageName,
                        status = TaskCardStatus.RUNNING,
                        startedAt = command.requestedAt,
                    ),
                ),
            )
        }
        val committed = repository.commitSend(
            SendCommit(
                sessionId = command.sessionId,
                userMessageId = command.clientMessageId,
                assistantMessageId = assistantMessageId,
                runId = runId,
                text = command.text,
                titleDraft = TitleService.localTitle(command.text),
                modelRef = effectiveOverride,
                model = model,
                ownerInstanceId = runtime.processInstanceId,
                now = command.requestedAt,
                initialContent = initialContent,
            ),
        )
        if (!committed) {
            val active = repository.getActiveRun(command.sessionId)
            return when {
                active != null -> CommandOutcome.AlreadyRunning(active.id)
                repository.getMessage(command.clientMessageId) != null ->
                    CommandOutcome.Rejected(CommandRejection.STALE_STATE)
                else -> CommandOutcome.Rejected(CommandRejection.STORAGE_ERROR)
            }
        }
        val spec = buildSpec(
            sessionId = command.sessionId,
            runId = runId,
            assistantMessageId = assistantMessageId,
            requestMessageId = command.clientMessageId,
            override = effectiveOverride,
            readiness = readiness,
        )
        if (taskGoal != null) {
            runtime.launchTask(
                spec = spec,
                task = com.androidclaw.agent.core.port.TaskRunSpec(
                    sessionId = command.sessionId,
                    goal = taskGoal,
                    appName = taskAppName,
                    packageName = taskPackageName,
                    resumeNote = resumeNote,
                ),
            )
        } else {
            runtime.launch(spec)
        }
        return CommandOutcome.Accepted(
            sessionId = command.sessionId,
            runId = runId,
            assistantMessageId = assistantMessageId,
            userMessageId = command.clientMessageId,
        )
    }

    suspend fun stop(sessionId: SessionId, runId: RunId? = null): CommandOutcome =
        lockFor(sessionId).withLock {
            runtime.cancel(sessionId, runId)
            CommandOutcome.Done
        }

    suspend fun retry(command: RetryCommand): CommandOutcome = lockFor(command.sessionId).withLock {
        runtime.ensureRecovered()
        val session = repository.getSession(command.sessionId)
            ?: return@withLock CommandOutcome.Rejected(CommandRejection.SESSION_NOT_FOUND)
        val message = repository.getMessage(command.assistantMessageId)
            ?: return@withLock CommandOutcome.Rejected(CommandRejection.MESSAGE_NOT_FOUND)
        if (message.sessionId != command.sessionId ||
            message.role != MessageRole.ASSISTANT ||
            message.status != MessageStatus.FAILED ||
            session.activeLeafId != message.id
        ) {
            return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        repository.getActiveRun(command.sessionId)?.let {
            return@withLock CommandOutcome.AlreadyRunning(it.id)
        }
        val request = message.parentId?.let { repository.getMessage(it) }
            ?: return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        if (request.sessionId != command.sessionId || request.role != MessageRole.USER) {
            return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        val effectiveOverride = command.modelOverride ?: session.modelOverride
        val readiness = gateway.resolveReadiness(effectiveOverride)
        if (!readiness.ready || readiness.modelId.isNullOrBlank()) {
            return@withLock CommandOutcome.Rejected(CommandRejection.CONFIG_MISSING)
        }
        val newRunId = RunId(idGenerator.newId())
        val model = readiness.toSnapshot()
        val committed = repository.commitRetry(
            RetryCommit(
                sessionId = command.sessionId,
                assistantMessageId = message.id,
                newRunId = newRunId,
                modelRef = effectiveOverride,
                model = model,
                ownerInstanceId = runtime.processInstanceId,
                now = command.requestedAt,
            ),
        )
        if (!committed) {
            val active = repository.getActiveRun(command.sessionId)
            return@withLock if (active != null) CommandOutcome.AlreadyRunning(active.id)
            else CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        runtime.launch(
            buildSpec(
                sessionId = command.sessionId,
                runId = newRunId,
                assistantMessageId = message.id,
                requestMessageId = request.id,
                override = effectiveOverride,
                readiness = readiness,
            ),
        )
        CommandOutcome.Accepted(
            sessionId = command.sessionId,
            runId = newRunId,
            assistantMessageId = message.id,
            userMessageId = request.id,
        )
    }

    suspend fun regenerate(command: RegenerateCommand): CommandOutcome = lockFor(command.sessionId).withLock {
        runtime.ensureRecovered()
        val session = repository.getSession(command.sessionId)
            ?: return@withLock CommandOutcome.Rejected(CommandRejection.SESSION_NOT_FOUND)
        val target = repository.getMessage(command.assistantMessageId)
            ?: return@withLock CommandOutcome.Rejected(CommandRejection.MESSAGE_NOT_FOUND)
        if (target.sessionId != command.sessionId || target.role != MessageRole.ASSISTANT) {
            return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        val path = repository.getActivePath(command.sessionId)
        if (path.none { it.id == target.id }) {
            return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        val request = target.parentId?.let { repository.getMessage(it) }
            ?: return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        if (request.sessionId != command.sessionId || request.role != MessageRole.USER) {
            return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        repository.getActiveRun(command.sessionId)?.let {
            return@withLock CommandOutcome.AlreadyRunning(it.id)
        }
        val effectiveOverride = command.modelOverride ?: session.modelOverride
        val readiness = gateway.resolveReadiness(effectiveOverride)
        if (!readiness.ready || readiness.modelId.isNullOrBlank()) {
            return@withLock CommandOutcome.Rejected(CommandRejection.CONFIG_MISSING)
        }
        val newAssistantId = MessageId(idGenerator.newId())
        val newRunId = RunId(idGenerator.newId())
        val model = readiness.toSnapshot()
        val committed = repository.commitRegenerate(
            RegenerateCommit(
                sessionId = command.sessionId,
                requestMessageId = request.id,
                newAssistantMessageId = newAssistantId,
                runId = newRunId,
                modelRef = effectiveOverride,
                model = model,
                ownerInstanceId = runtime.processInstanceId,
                now = command.requestedAt,
            ),
        )
        if (!committed) {
            val active = repository.getActiveRun(command.sessionId)
            return@withLock if (active != null) CommandOutcome.AlreadyRunning(active.id)
            else CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        runtime.launch(
            buildSpec(
                sessionId = command.sessionId,
                runId = newRunId,
                assistantMessageId = newAssistantId,
                requestMessageId = request.id,
                override = effectiveOverride,
                readiness = readiness,
            ),
        )
        CommandOutcome.Accepted(
            sessionId = command.sessionId,
            runId = newRunId,
            assistantMessageId = newAssistantId,
            userMessageId = request.id,
        )
    }

    suspend fun editAndResend(command: EditAndResendCommand): CommandOutcome = lockFor(command.sessionId).withLock {
        runtime.ensureRecovered()
        if (command.attachmentIds.isNotEmpty()) {
            return@withLock CommandOutcome.Rejected(CommandRejection.UNSUPPORTED_ATTACHMENT)
        }
        if (command.text.isBlank()) {
            return@withLock CommandOutcome.Rejected(CommandRejection.EMPTY_INPUT)
        }
        val session = repository.getSession(command.sessionId)
            ?: return@withLock CommandOutcome.Rejected(CommandRejection.SESSION_NOT_FOUND)
        val target = repository.getMessage(command.messageId)
            ?: return@withLock CommandOutcome.Rejected(CommandRejection.MESSAGE_NOT_FOUND)
        if (target.sessionId != command.sessionId || target.role != MessageRole.USER) {
            return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        val path = repository.getActivePath(command.sessionId)
        if (path.none { it.id == target.id }) {
            return@withLock CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        repository.getActiveRun(command.sessionId)?.let {
            return@withLock CommandOutcome.AlreadyRunning(it.id)
        }
        val effectiveOverride = command.modelOverride ?: session.modelOverride
        val readiness = gateway.resolveReadiness(effectiveOverride)
        if (!readiness.ready || readiness.modelId.isNullOrBlank()) {
            return@withLock CommandOutcome.Rejected(CommandRejection.CONFIG_MISSING)
        }
        if (!fitsContext(command.text, readiness)) {
            return@withLock CommandOutcome.Rejected(CommandRejection.CONTEXT_OVERFLOW)
        }
        val newUserId = MessageId(idGenerator.newId())
        val newAssistantId = MessageId(idGenerator.newId())
        val newRunId = RunId(idGenerator.newId())
        val model = readiness.toSnapshot()
        val committed = repository.commitEditAndResend(
            EditResendCommit(
                sessionId = command.sessionId,
                originalUserMessageId = target.id,
                newUserMessageId = newUserId,
                newAssistantMessageId = newAssistantId,
                runId = newRunId,
                text = command.text,
                modelRef = effectiveOverride,
                model = model,
                ownerInstanceId = runtime.processInstanceId,
                now = command.requestedAt,
            ),
        )
        if (!committed) {
            val active = repository.getActiveRun(command.sessionId)
            return@withLock if (active != null) CommandOutcome.AlreadyRunning(active.id)
            else CommandOutcome.Rejected(CommandRejection.STALE_STATE)
        }
        runtime.launch(
            buildSpec(
                sessionId = command.sessionId,
                runId = newRunId,
                assistantMessageId = newAssistantId,
                requestMessageId = newUserId,
                override = effectiveOverride,
                readiness = readiness,
            ),
        )
        CommandOutcome.Accepted(
            sessionId = command.sessionId,
            runId = newRunId,
            assistantMessageId = newAssistantId,
            userMessageId = newUserId,
        )
    }

    private fun fitsContext(text: String, readiness: ModelReadiness): Boolean {
        val inputTokens = assembler.estimateTokens(text)
        val baseSystemTokens = assembler.estimateTokens(ContextAssembler.BASE_SYSTEM_PROMPT)
        val available = readiness.contextWindow - readiness.maxOutputTokens - baseSystemTokens -
            ContextAssembler.MESSAGE_OVERHEAD_TOKENS
        return inputTokens <= available
    }

    private fun ModelReadiness.toSnapshot(): ModelSnapshot = ModelSnapshot(
        modelId = requireNotNull(modelId),
        displayName = displayName,
        capabilities = capabilities,
    )

    private fun buildSpec(
        sessionId: SessionId,
        runId: RunId,
        assistantMessageId: MessageId,
        requestMessageId: MessageId,
        override: ModelRef?,
        readiness: ModelReadiness,
    ): RunSpec = RunSpec(
        sessionId = sessionId,
        runId = runId,
        assistantMessageId = assistantMessageId,
        requestMessageId = requestMessageId,
        modelOverride = override,
        modelId = requireNotNull(readiness.modelId),
        modelDisplayName = readiness.displayName,
        capabilities = readiness.capabilities,
        contextWindow = readiness.contextWindow,
        maxOutputTokens = readiness.maxOutputTokens,
    )
}
