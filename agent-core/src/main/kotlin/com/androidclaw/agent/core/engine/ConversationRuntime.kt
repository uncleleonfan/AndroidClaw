@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogLevel
import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.ConfirmStatus
import com.androidclaw.agent.core.model.ContentBlock
import com.androidclaw.agent.core.model.ContextOverflowException
import com.androidclaw.agent.core.model.ErrorAction
import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.GenerationError
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.HandoffAction
import com.androidclaw.agent.core.model.HandoffReason
import com.androidclaw.agent.core.model.MessageContent
import com.androidclaw.agent.core.model.ModelCallException
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.OperationLayer
import com.androidclaw.agent.core.model.OperationRiskLevel
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunSnapshot
import com.androidclaw.agent.core.model.RunSpec
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.RunTerminalHook
import com.androidclaw.agent.core.model.RuntimeEvent
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.StepStatus
import com.androidclaw.agent.core.model.TaskCardStatus
import com.androidclaw.agent.core.model.TaskPhase
import com.androidclaw.agent.core.model.TokenUsage
import com.androidclaw.agent.core.port.AppLaunchResult
import com.androidclaw.agent.core.port.AppLauncherPort
import com.androidclaw.agent.core.port.AppResolution
import com.androidclaw.agent.core.port.AppResolverPort
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.ChatRequest
import com.androidclaw.agent.core.port.ConfirmationDecision
import com.androidclaw.agent.core.port.DeviceTaskRunner
import com.androidclaw.agent.core.port.FinalizeRunCommand
import com.androidclaw.agent.core.port.ModelStreamEvent
import com.androidclaw.agent.core.port.ResolutionContext
import com.androidclaw.agent.core.port.SessionRepository
import com.androidclaw.agent.core.port.StepEvent
import com.androidclaw.agent.core.port.TaskEventSink
import com.androidclaw.agent.core.port.TaskOutcome
import com.androidclaw.agent.core.port.TaskRunSpec
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

data class TaskProgress(
    val running: Boolean = false,
    val stepIndex: Int = 0,
    val message: String = "",
)

data class RuntimeLimits(
    val maxConcurrentRuns: Int = 3,
    val flushIntervalMs: Long = 50,
    val checkpointIntervalMs: Long = 500,
    val checkpointChars: Int = 2048,
)

/**
 * 应用级会话运行时：负责活跃 run 的排队、模型流消费、快照发布、节流检查点、取消与进程恢复。
 * 生命周期与页面无关；页面通过 runState 快照与 events 终态事件观察生成过程。
 */
class ConversationRuntime(
    private val gateway: ChatModelGateway,
    private val repository: SessionRepository,
    private val assembler: ContextAssembler,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val limits: RuntimeLimits = RuntimeLimits(),
    private val terminalHook: RunTerminalHook? = null,
    val processInstanceId: String = java.util.UUID.randomUUID().toString(),
    private val appResolver: AppResolverPort? = null,
    private val appLauncher: AppLauncherPort? = null,
    private val taskRunner: DeviceTaskRunner? = null,
) {
    private class ActiveRun(val spec: RunSpec) {
        @Volatile
        var cancelRequested: Boolean = false

        @Volatile
        var job: Job? = null
    }

    private class RunSupersededException : Exception()

    private sealed interface ReceiveOutcome {
        data class Event(val event: ModelStreamEvent) : ReceiveOutcome
        data object Timeout : ReceiveOutcome
        data object Closed : ReceiveOutcome
    }

    private val semaphore = Semaphore(limits.maxConcurrentRuns)
    private val active = ConcurrentHashMap<SessionId, ActiveRun>()
    private val activeLock = Any()
    private val runStates = ConcurrentHashMap<SessionId, MutableStateFlow<RunSnapshot?>>()
    private val pendingConfirmations = ConcurrentHashMap<String, CompletableDeferred<ConfirmationDecision>>()
    private val suspendedTasks = ConcurrentHashMap<SessionId, TaskRunSpec>()
    private val activeTaskSessions = ConcurrentHashMap.newKeySet<SessionId>()
    private val _taskProgress = MutableStateFlow(TaskProgress())
    val taskProgress: StateFlow<TaskProgress> = _taskProgress.asStateFlow()
    private val _events = MutableSharedFlow<RuntimeEvent>(
        extraBufferCapacity = 64,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )

    private val recovery: Deferred<Int> = scope.async(start = CoroutineStart.LAZY) {
        repository.recoverInterruptedRuns(processInstanceId, clock.now())
    }

    /** 等待进程启动恢复完成；任何变更入口在写库前都应先等待。 */
    suspend fun ensureRecovered(): Int = recovery.await()

    suspend fun recoverInterruptedRuns(): Int = ensureRecovered()

    /** 最新全量快照；无活跃 run 时为 null。同一会话的调用方拿到同一个 StateFlow。 */
    fun runState(sessionId: SessionId): StateFlow<RunSnapshot?> =
        runStates.computeIfAbsent(sessionId) { MutableStateFlow(null) }

    /** 终态事件流（无粘性重放）；新页面通过订阅 + 读取 DB 快照完成对齐。 */
    fun events(sessionId: SessionId): Flow<RuntimeEvent> =
        _events.asSharedFlow().filter { it.sessionId == sessionId }

    /**
     * 启动一个已在数据库中创建为活跃态的 run。
     * 由 ConversationEngine 在提交事务之后调用；任务失败时由 Engine 转换为 CommandOutcome。
     */
    internal fun launch(spec: RunSpec) {
        val holder = ActiveRun(spec)
        synchronized(activeLock) {
            check(!active.containsKey(spec.sessionId)) { "Session ${spec.sessionId} already has an active run" }
            val job = scope.launch(start = CoroutineStart.LAZY) { execute(holder) }
            holder.job = job
            active[spec.sessionId] = holder
            job.start()
        }
    }

    /** 请求停止并等待终态提交完成；没有匹配的活跃 run 时直接返回。 */
    suspend fun cancel(sessionId: SessionId, runId: RunId? = null) {
        val holder = active[sessionId] ?: return
        if (runId != null && holder.spec.runId != runId) return
        holder.cancelRequested = true
        withContext(NonCancellable) {
            runCatching { repository.markCancelRequested(holder.spec.runId, clock.now()) }
        }
        val job = holder.job
        job?.cancel()
        job?.join()
    }

    /** 对话是否处于活跃执行或等待用户接管/澄清状态。 */
    fun activeRunView(sessionId: SessionId): ActiveRunView? = when {
        active.containsKey(sessionId) -> ActiveRunView(
            sessionId = sessionId,
            awaitingUser = false,
            isDeviceTask = activeTaskSessions.contains(sessionId),
        )
        suspendedTasks.containsKey(sessionId) -> ActiveRunView(
            sessionId = sessionId,
            awaitingUser = true,
            isDeviceTask = true,
        )
        else -> null
    }

    fun suspendedTask(sessionId: SessionId): TaskRunSpec? = suspendedTasks[sessionId]

    fun clearSuspendedTask(sessionId: SessionId) {
        suspendedTasks.remove(sessionId)
    }

    /** 启动一个由对话触发的设备操作 run；与聊天 run 共用活跃槽、取消与检查点机制。 */
    internal fun launchTask(spec: RunSpec, task: TaskRunSpec) {
        val holder = ActiveRun(spec)
        synchronized(activeLock) {
            check(!active.containsKey(spec.sessionId)) { "Session ${spec.sessionId} already has an active run" }
            val job = scope.launch(start = CoroutineStart.LAZY) { executeTask(holder, task) }
            holder.job = job
            active[spec.sessionId] = holder
            activeTaskSessions.add(spec.sessionId)
            job.start()
        }
    }

    /** 急停所有活跃 run（悬浮球 / 通知栏调用）。 */
    suspend fun cancelAll() {
        active.keys.toList().forEach { sessionId -> cancel(sessionId) }
    }

    /** UI 点击内联确认卡片后调用，唤醒挂起的确认等待。 */
    fun resolveConfirmation(sessionId: SessionId, confirmationId: String, approve: Boolean): Boolean {
        val deferred = pendingConfirmations.remove(confirmationId) ?: return false
        return deferred.complete(if (approve) ConfirmationDecision.APPROVED else ConfirmationDecision.REJECTED)
    }

    private suspend fun executeTask(holder: ActiveRun, task: TaskRunSpec) {
        val spec = holder.spec
        val snapshotFlow = runStates.computeIfAbsent(spec.sessionId) { MutableStateFlow(null) }
        val startedAt = clock.now()
        val blocks = mutableListOf<ContentBlock>()
        val cardId = "card-${spec.runId.value}"
        val card = ContentBlock.TaskCard(
            id = cardId,
            goal = task.goal,
            appName = task.appName,
            packageName = task.packageName,
            status = TaskCardStatus.RUNNING,
            startedAt = startedAt,
        )
        blocks += card
        var seq = 0L
        var stepIndex = 0
        var taskPhase = TaskPhase.RESOLVE
        var pendingConfirmationId: String? = null
        var finalized = false
        _taskProgress.value = TaskProgress(running = true, message = "准备执行")
        OperationLog.task(
            "设备任务启动",
            detail = "runId=${spec.runId.value}\n目标：${task.goal}\n应用：${task.appName ?: "待解析"}, 包名：${task.packageName ?: "待解析"}" +
                (task.resumeNote?.let { "\n续接说明：$it" } ?: ""),
        )

        fun updateCard(transform: (ContentBlock.TaskCard) -> ContentBlock.TaskCard) {
            val index = blocks.indexOfFirst { it is ContentBlock.TaskCard && it.id == cardId }
            if (index >= 0) {
                blocks[index] = transform(blocks[index] as ContentBlock.TaskCard)
            }
        }

        fun currentContent(): MessageContent = MessageContent(blocks = blocks.toList())

        fun plainText(): String = blocks.filterIsInstance<ContentBlock.Text>()
            .joinToString("\n") { it.text }

        fun publish(phase: RunStatus) {
            seq += 1
            snapshotFlow.value = RunSnapshot(
                sessionId = spec.sessionId,
                runId = spec.runId,
                assistantMessageId = spec.assistantMessageId,
                seq = seq,
                phase = phase,
                content = plainText(),
                reasoning = "",
                startedAt = startedAt,
                firstTokenAt = null,
                blocks = blocks.toList(),
                taskPhase = taskPhase,
                pendingConfirmationId = pendingConfirmationId,
            )
        }

        suspend fun checkpoint(phase: RunStatus) {
            publish(phase)
            val ok = repository.checkpoint(
                runId = spec.runId,
                assistantMessageId = spec.assistantMessageId,
                content = currentContent(),
                plainText = plainText(),
                seq = seq,
                now = clock.now(),
            )
            if (!ok) throw RunSupersededException()
        }

        suspend fun addStep(
            phase: TaskPhase,
            title: String,
            detail: String? = null,
            layer: OperationLayer? = null,
            status: StepStatus = StepStatus.DONE,
            durationMs: Long? = null,
        ) {
            stepIndex += 1
            taskPhase = phase
            blocks += ContentBlock.OperationStep(
                id = "step-${spec.runId.value}-$stepIndex",
                phase = phase,
                stepIndex = stepIndex,
                title = title,
                detail = detail,
                layer = layer,
                status = status,
                durationMs = durationMs,
                timestamp = clock.now(),
            )
            updateCard { it.copy(stepCount = stepIndex) }
            _taskProgress.value = TaskProgress(running = true, stepIndex = stepIndex, message = title)
            OperationLog.task(
                "写入操作步骤 · 第 $stepIndex 步",
                detail = listOfNotNull(
                    title,
                    detail,
                    layer?.let { "层级=$it" },
                    durationMs?.let { "耗时=${it}ms" },
                ).joinToString(" | "),
            )
            checkpoint(RunStatus.STREAMING)
        }

        suspend fun handoff(
            reason: HandoffReason,
            message: String,
            cardStatus: TaskCardStatus = TaskCardStatus.WAITING_USER,
            suspendTask: TaskRunSpec? = null,
            action: HandoffAction? = null,
        ) {
            taskPhase = TaskPhase.REPORT
            blocks += ContentBlock.Handoff(
                id = "handoff-${spec.runId.value}",
                reason = reason,
                message = message,
                resumeHint = if (suspendTask != null) "继续" else "",
                action = action,
            )
            updateCard { it.copy(status = cardStatus, finishedAt = clock.now(), summary = message) }
            if (suspendTask != null) suspendedTasks[spec.sessionId] = suspendTask
            OperationLog.task(
                title = "任务挂起等待用户 · ${reason.name}",
                level = OperationLogLevel.WARN,
                detail = "卡片状态=$cardStatus, 可续接=${suspendTask != null}\n$message",
            )
            checkpoint(RunStatus.STREAMING)
        }

        val sink = object : TaskEventSink {
            override suspend fun onStep(event: StepEvent) {
                addStep(
                    phase = TaskPhase.EXECUTE,
                    title = event.title,
                    detail = event.detail,
                    layer = event.layer,
                    durationMs = event.durationMs,
                )
            }

            override suspend fun requestConfirmation(
                title: String,
                description: String,
                riskLevel: OperationRiskLevel,
            ): ConfirmationDecision {
                val id = "confirm-${spec.runId.value}-${blocks.size}"
                val deferred = CompletableDeferred<ConfirmationDecision>()
                pendingConfirmations[id] = deferred
                pendingConfirmationId = id
                OperationLog.task(
                    title = "请求用户确认 · ${riskLevel}",
                    level = OperationLogLevel.WARN,
                    detail = "$title：$description",
                )
                blocks += ContentBlock.Confirmation(
                    id = id,
                    title = title,
                    description = description,
                    riskLevel = riskLevel,
                    status = ConfirmStatus.PENDING,
                    expiresAt = clock.now() + CONFIRMATION_TIMEOUT_MS,
                )
                updateCard { it.copy(status = TaskCardStatus.WAITING_USER) }
                checkpoint(RunStatus.STREAMING)
                val decision = withTimeoutOrNull(CONFIRMATION_TIMEOUT_MS) { deferred.await() }
                    ?: ConfirmationDecision.TIMEOUT
                OperationLog.task(
                    title = "确认结果：${decision.name}",
                    level = if (decision == ConfirmationDecision.APPROVED) OperationLogLevel.INFO else OperationLogLevel.WARN,
                    detail = "$title：$description",
                )
                pendingConfirmations.remove(id)
                pendingConfirmationId = null
                val confirmStatus = when (decision) {
                    ConfirmationDecision.APPROVED -> ConfirmStatus.APPROVED
                    ConfirmationDecision.REJECTED -> ConfirmStatus.REJECTED
                    ConfirmationDecision.TIMEOUT -> ConfirmStatus.TIMEOUT
                }
                val index = blocks.indexOfFirst { it is ContentBlock.Confirmation && it.id == id }
                if (index >= 0) {
                    blocks[index] = (blocks[index] as ContentBlock.Confirmation).copy(status = confirmStatus)
                }
                updateCard { it.copy(status = TaskCardStatus.RUNNING) }
                checkpoint(RunStatus.STREAMING)
                return decision
            }
        }

        suspend fun finalizeNow(status: RunStatus, error: GenerationError?): RuntimeEvent.Terminal? {
            if (finalized) return null
            finalized = true
            return withContext(NonCancellable) {
                val won = repository.finalizeRun(
                    FinalizeRunCommand(
                        runId = spec.runId,
                        sessionId = spec.sessionId,
                        assistantMessageId = spec.assistantMessageId,
                        status = status,
                        content = currentContent(),
                        plainText = plainText(),
                        finishReason = if (status == RunStatus.COMPLETED) FinishReason.STOP else null,
                        usage = null,
                        error = error,
                        now = clock.now(),
                    ),
                )
                if (!won) {
                    null
                } else {
                    val event = RuntimeEvent.Terminal(
                        sessionId = spec.sessionId,
                        runId = spec.runId,
                        assistantMessageId = spec.assistantMessageId,
                        status = status,
                        finishReason = if (status == RunStatus.COMPLETED) FinishReason.STOP else null,
                        error = error,
                    )
                    active.remove(spec.sessionId, holder)
                    clearRunState(spec.sessionId)
                    _events.tryEmit(event)
                    terminalHook?.let { hook ->
                        scope.launch { runCatching { hook.onTerminal(event) } }
                    }
                    event
                }
            }
        }

        try {
            ensureRecovered()
            semaphore.withPermit {
                if (holder.cancelRequested) throw CancellationException("Run cancelled before start")
                if (!repository.markRunConnecting(spec.runId, clock.now())) throw RunSupersededException()
                checkpoint(RunStatus.CONNECTING)

                val resolver = appResolver
                val launcher = appLauncher
                val runner = taskRunner
                if (resolver == null || launcher == null || runner == null) {
                    handoff(HandoffReason.EXECUTION_FAILED, "设备执行能力尚未就绪，请开启无障碍服务后重试")
                    finalizeNow(RunStatus.COMPLETED, null)
                    return@withPermit
                }

                val resolution = if (task.packageName != null) {
                    AppResolution.Resolved(
                        appName = task.appName.orEmpty(),
                        packageName = task.packageName,
                        confidence = 1f,
                        matchedBy = com.androidclaw.agent.core.port.MatchSource.CONTEXT,
                    )
                } else {
                    val primary = resolver.resolve(task.goal, ResolutionContext(recentAppNames = emptyList()))
                    // 澄清挂起后用户回复的是 App 名称，优先按这条回复解析目标 App。
                    if (primary is AppResolution.Ambiguous && !task.resumeNote.isNullOrBlank()) {
                        OperationLog.task(
                            "根据澄清回复重新解析应用",
                            detail = "原话语：${task.goal}\n澄清回复：${task.resumeNote}",
                        )
                        when (val followUp = resolver.resolve(task.resumeNote, ResolutionContext(recentAppNames = emptyList()))) {
                            is AppResolution.Resolved -> followUp
                            else -> primary
                        }
                    } else {
                        primary
                    }
                }
                when (resolution) {
                    is AppResolution.Ambiguous -> {
                        val names = resolution.candidates.joinToString("、") { it.appName }
                        val message = if (names.isBlank()) {
                            "你想用哪个 App？请告诉我应用名称，我会继续执行。"
                        } else {
                            "你想用哪个 App？可选：$names。回复 App 名称即可继续。"
                        }
                        handoff(
                            reason = HandoffReason.CLARIFICATION,
                            message = message,
                            suspendTask = task,
                        )
                        finalizeNow(RunStatus.COMPLETED, null)
                        return@withPermit
                    }
                    is AppResolution.NotInstalled -> {
                        handoff(
                            reason = HandoffReason.NOT_INSTALLED,
                            message = "没有找到「${resolution.appName}」，请先安装后再让我操作，或换个 App。",
                            cardStatus = TaskCardStatus.FAILED,
                        )
                        finalizeNow(RunStatus.COMPLETED, null)
                        return@withPermit
                    }
                    is AppResolution.Resolved -> {
                        updateCard { it.copy(appName = resolution.appName, packageName = resolution.packageName) }
                        addStep(
                            phase = TaskPhase.RESOLVE,
                            title = "已识别应用「${resolution.appName}」",
                            detail = resolution.packageName,
                        )
                        val effectiveTask = task.copy(
                            appName = resolution.appName,
                            packageName = resolution.packageName,
                        )
                        when (val launched = launcher.launch(resolution.packageName)) {
                            is AppLaunchResult.Ready -> {
                                addStep(
                                    phase = TaskPhase.LAUNCH,
                                    title = "已打开${resolution.appName}",
                                    detail = launched.packageName,
                                )
                            }
                            is AppLaunchResult.NeedsUserAction -> {
                                handoff(
                                    reason = HandoffReason.PERMISSION,
                                    message = launched.reason,
                                    suspendTask = effectiveTask,
                                )
                                finalizeNow(RunStatus.COMPLETED, null)
                                return@withPermit
                            }
                            is AppLaunchResult.NeedsSetup -> {
                                val action = when (launched.setup) {
                                    com.androidclaw.agent.core.port.SetupAction.OPEN_ACCESSIBILITY_SETTINGS ->
                                        HandoffAction.OPEN_ACCESSIBILITY_SETTINGS
                                }
                                handoff(
                                    reason = HandoffReason.PERMISSION,
                                    message = launched.reason,
                                    suspendTask = effectiveTask,
                                    action = action,
                                )
                                finalizeNow(RunStatus.COMPLETED, null)
                                return@withPermit
                            }
                            is AppLaunchResult.Failed -> {
                                handoff(
                                    reason = HandoffReason.EXECUTION_FAILED,
                                    message = launched.reason,
                                    cardStatus = TaskCardStatus.FAILED,
                                )
                                finalizeNow(RunStatus.COMPLETED, null)
                                return@withPermit
                            }
                        }
                        when (val outcome = runner.run(effectiveTask, sink)) {
                            is TaskOutcome.Completed -> {
                                taskPhase = TaskPhase.REPORT
                                if (outcome.summary.isNotBlank()) {
                                    blocks += ContentBlock.Text(outcome.summary)
                                }
                                OperationLog.task(
                                    "设备任务完成",
                                    level = OperationLogLevel.SUCCESS,
                                    detail = outcome.summary,
                                )
                                updateCard {
                                    it.copy(
                                        status = TaskCardStatus.COMPLETED,
                                        finishedAt = clock.now(),
                                        summary = outcome.summary,
                                    )
                                }
                                checkpoint(RunStatus.STREAMING)
                                finalizeNow(RunStatus.COMPLETED, null)
                            }
                            is TaskOutcome.Partial -> {
                                if (outcome.summary.isNotBlank()) {
                                    blocks += ContentBlock.Text(outcome.summary)
                                }
                                handoff(
                                    reason = outcome.reason,
                                    message = outcome.message,
                                    suspendTask = effectiveTask.copy(resumeNote = outcome.message),
                                )
                                finalizeNow(RunStatus.COMPLETED, null)
                            }
                            is TaskOutcome.Failed -> {
                                val needsA11y = outcome.reason.contains("无障碍")
                                handoff(
                                    reason = if (needsA11y) HandoffReason.PERMISSION else HandoffReason.EXECUTION_FAILED,
                                    message = outcome.reason,
                                    cardStatus = TaskCardStatus.FAILED,
                                    suspendTask = if (needsA11y) effectiveTask else null,
                                    action = if (needsA11y) HandoffAction.OPEN_ACCESSIBILITY_SETTINGS else null,
                                )
                                finalizeNow(RunStatus.COMPLETED, null)
                            }
                            is TaskOutcome.Stopped -> {
                                updateCard {
                                    it.copy(
                                        status = TaskCardStatus.STOPPED,
                                        finishedAt = clock.now(),
                                        summary = outcome.summary,
                                    )
                                }
                                blocks += ContentBlock.Text(outcome.summary)
                                OperationLog.task("设备任务已停止", level = OperationLogLevel.WARN, detail = outcome.summary)
                                checkpoint(RunStatus.STREAMING)
                                finalizeNow(RunStatus.STOPPED, null)
                            }
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                runCatching {
                    updateCard { it.copy(status = TaskCardStatus.STOPPED, finishedAt = clock.now()) }
                    blocks += ContentBlock.Text("已停止执行")
                    OperationLog.task("设备任务已取消", level = OperationLogLevel.WARN, detail = "runId=${spec.runId.value}")
                    finalizeNow(RunStatus.STOPPED, null)
                }
            }
            throw ce
        } catch (_: RunSupersededException) {
            Unit
        } catch (t: Throwable) {
            withContext(NonCancellable) {
                runCatching {
                    OperationLog.task(
                        "设备任务异常终止",
                        level = OperationLogLevel.ERROR,
                        detail = "${t.javaClass.simpleName}: ${t.message ?: "执行异常"}",
                    )
                    handoff(
                        reason = HandoffReason.EXECUTION_FAILED,
                        message = t.message ?: "执行异常",
                        cardStatus = TaskCardStatus.FAILED,
                    )
                    finalizeNow(
                        RunStatus.FAILED,
                        GenerationError(
                            code = GenerationErrorCode.UNKNOWN,
                            retryable = true,
                            detail = t.message?.take(160),
                        ),
                    )
                }
            }
        } finally {
            pendingConfirmations.values.forEach { it.complete(ConfirmationDecision.REJECTED) }
            pendingConfirmations.clear()
            active.remove(spec.sessionId, holder)
            activeTaskSessions.remove(spec.sessionId)
            clearRunState(spec.sessionId)
            _taskProgress.value = TaskProgress(running = false)
        }
    }

    private suspend fun execute(holder: ActiveRun) {
        val spec = holder.spec
        val snapshotFlow = runStates.computeIfAbsent(spec.sessionId) { MutableStateFlow(null) }
        val startedAt = clock.now()
        val buffer = StringBuilder()
        val reasoningBuffer = StringBuilder()
        var seq = 0L
        var firstTokenAt: Long? = null
        var finishReason: FinishReason? = null
        var usage: TokenUsage? = null
        var lastCheckpointAt = startedAt
        var lastCheckpointLength = 0
        var lastPublishAt = startedAt
        var dirty = false
        var finalized = false

        fun currentContent(): MessageContent = MessageContent(
            blocks = buildList {
                reasoningBuffer.toString().takeIf { it.isNotEmpty() }
                    ?.let { add(ContentBlock.Reasoning(it)) }
                buffer.toString().takeIf { it.isNotEmpty() }
                    ?.let { add(ContentBlock.Text(it)) }
            },
        )

        fun publish(phase: RunStatus, now: Long) {
            seq += 1
            lastPublishAt = now
            snapshotFlow.value = RunSnapshot(
                sessionId = spec.sessionId,
                runId = spec.runId,
                assistantMessageId = spec.assistantMessageId,
                seq = seq,
                phase = phase,
                content = buffer.toString(),
                reasoning = reasoningBuffer.toString(),
                startedAt = startedAt,
                firstTokenAt = firstTokenAt,
            )
        }

        suspend fun flush(forceCheckpoint: Boolean) {
            if (!dirty && !forceCheckpoint) return
            val now = clock.now()
            val text = buffer.toString()
            val totalLength = reasoningBuffer.length + text.length
            publish(RunStatus.STREAMING, now)
            if (forceCheckpoint ||
                now - lastCheckpointAt >= limits.checkpointIntervalMs ||
                totalLength - lastCheckpointLength >= limits.checkpointChars
            ) {
                val persisted = repository.checkpoint(
                    runId = spec.runId,
                    assistantMessageId = spec.assistantMessageId,
                    content = currentContent(),
                    plainText = text,
                    seq = seq,
                    now = now,
                )
                if (!persisted) throw RunSupersededException()
                lastCheckpointAt = now
                lastCheckpointLength = totalLength
            }
            dirty = false
        }

        suspend fun acceptDelta(text: String, reasoning: Boolean) {
            if (text.isEmpty()) return
            val now = clock.now()
            val isFirst = firstTokenAt == null
            if (reasoning) reasoningBuffer.append(text) else buffer.append(text)
            dirty = true
            if (isFirst) {
                firstTokenAt = now
                if (!repository.markRunStreaming(spec.runId, now)) {
                    throw RunSupersededException()
                }
            }
            val shouldCheckpointHard = isFirst ||
                reasoningBuffer.length + buffer.length - lastCheckpointLength >= limits.checkpointChars
            if (shouldCheckpointHard) {
                flush(forceCheckpoint = true)
            } else if (now - lastPublishAt >= limits.flushIntervalMs) {
                flush(forceCheckpoint = false)
            }
        }

        suspend fun finalizeNow(status: RunStatus, error: GenerationError?): RuntimeEvent.Terminal? {
            if (finalized) return null
            finalized = true
            return withContext(NonCancellable) {
                val now = clock.now()
                val text = buffer.toString()
                val won = repository.finalizeRun(
                    FinalizeRunCommand(
                        runId = spec.runId,
                        sessionId = spec.sessionId,
                        assistantMessageId = spec.assistantMessageId,
                        status = status,
                        content = currentContent(),
                        plainText = text,
                        finishReason = finishReason,
                        usage = usage,
                        error = error,
                        now = now,
                    ),
                )
                if (!won) {
                    null
                } else {
                    val event = RuntimeEvent.Terminal(
                        sessionId = spec.sessionId,
                        runId = spec.runId,
                        assistantMessageId = spec.assistantMessageId,
                        status = status,
                        finishReason = finishReason,
                        error = error,
                    )
                    active.remove(spec.sessionId, holder)
                    clearRunState(spec.sessionId)
                    _events.tryEmit(event)
                    terminalHook?.let { hook ->
                        scope.launch {
                            runCatching { hook.onTerminal(event) }
                        }
                    }
                    event
                }
            }
        }

        try {
            ensureRecovered()
            semaphore.withPermit {
                if (holder.cancelRequested) throw CancellationException("Run cancelled before start")
                val session = repository.getSession(spec.sessionId) ?: throw RunSupersededException()
                val path = repository.getActivePath(spec.sessionId)
                val readiness = ModelReadiness(
                    ready = true,
                    displayName = spec.modelDisplayName,
                    modelId = spec.modelId,
                    capabilities = spec.capabilities,
                    contextWindow = spec.contextWindow,
                    maxOutputTokens = spec.maxOutputTokens,
                )
                val bundle = assembler.assemble(
                    session = session,
                    path = path,
                    readiness = readiness,
                    summary = repository.getRollingSummary(spec.sessionId),
                    excludedAssistantId = spec.assistantMessageId,
                )
                val request = ChatRequest(
                    messages = bundle.messages,
                    maxOutputTokens = spec.maxOutputTokens,
                )
                val connectAt = clock.now()
                if (!repository.markRunConnecting(spec.runId, connectAt)) throw RunSupersededException()
                publish(RunStatus.CONNECTING, connectAt)
                lastCheckpointAt = connectAt

                coroutineScope {
                    val channel = Channel<ModelStreamEvent>(Channel.UNLIMITED)
                    val producer = launch {
                        try {
                            gateway.streamChat(spec.modelOverride, request).collect { event ->
                                channel.send(event)
                            }
                            channel.close()
                        } catch (t: Throwable) {
                            if (t is CancellationException) {
                                channel.cancel(t)
                                throw t
                            } else {
                                channel.close(t)
                            }
                        }
                    }

                    try {
                        while (true) {
                            val outcome = select<ReceiveOutcome> {
                                channel.onReceiveCatching { result ->
                                    if (result.isClosed) {
                                        val cause = result.exceptionOrNull()
                                        if (cause != null) throw cause
                                        ReceiveOutcome.Closed
                                    } else {
                                        ReceiveOutcome.Event(result.getOrThrow())
                                    }
                                }
                                onTimeout(limits.flushIntervalMs) { ReceiveOutcome.Timeout }
                            }
                            when (outcome) {
                                ReceiveOutcome.Timeout -> if (dirty) flush(forceCheckpoint = false)
                                ReceiveOutcome.Closed -> break
                                is ReceiveOutcome.Event -> when (val event = outcome.event) {
                                    is ModelStreamEvent.Started -> Unit
                                    is ModelStreamEvent.ReasoningDelta -> acceptDelta(event.text, reasoning = true)
                                    is ModelStreamEvent.TextDelta -> acceptDelta(event.text, reasoning = false)
                                    is ModelStreamEvent.Usage -> usage = event.usage
                                    is ModelStreamEvent.Completed -> finishReason = event.finishReason
                                }
                            }
                        }
                    } finally {
                        if (producer.isActive) producer.cancel()
                    }
                }

                if (dirty) flush(forceCheckpoint = false)
                val reason = finishReason
                    ?: throw ModelCallException(GenerationErrorCode.STREAM_INTERRUPTED, retryable = true)
                if (reason == FinishReason.CONTENT_FILTER) {
                    finalizeNow(
                        RunStatus.FAILED,
                        GenerationError(
                            code = GenerationErrorCode.CONTENT_FILTERED,
                            retryable = false,
                        ),
                    )
                } else {
                    finalizeNow(RunStatus.COMPLETED, null)
                }
            }
        } catch (ce: CancellationException) {
            OperationLog.task("对话生成已停止", level = OperationLogLevel.WARN, detail = "runId=${spec.runId.value}")
            withContext(NonCancellable) {
                runCatching { finalizeNow(RunStatus.STOPPED, null) }
            }
            throw ce
        } catch (_: RunSupersededException) {
            // run 在数据库侧已不活跃（被删除或恢复流程接管），这里只做运行时清理。
        } catch (e: ModelCallException) {
            OperationLog.task(
                title = "对话生成失败 · ${e.code}",
                level = OperationLogLevel.ERROR,
                detail = listOfNotNull(
                    "httpStatus=${e.httpStatus}",
                    "providerCode=${e.providerCode}",
                    e.sanitizedMessage,
                ).joinToString(", "),
            )
            withContext(NonCancellable) {
                runCatching { finalizeNow(RunStatus.FAILED, e.toGenerationError()) }
            }
        } catch (_: ContextOverflowException) {
            OperationLog.task("对话上下文超限", level = OperationLogLevel.ERROR, detail = "runId=${spec.runId.value}")
            withContext(NonCancellable) {
                runCatching {
                    finalizeNow(
                        RunStatus.FAILED,
                        GenerationError(
                            code = GenerationErrorCode.CONTEXT_OVERFLOW,
                            retryable = false,
                            action = ErrorAction.SHORTEN_CONTEXT,
                        ),
                    )
                }
            }
        } catch (t: Throwable) {
            OperationLog.task(
                title = "对话生成异常",
                level = OperationLogLevel.ERROR,
                detail = "${t.javaClass.simpleName}: ${t.message}",
            )
            withContext(NonCancellable) {
                runCatching {
                    finalizeNow(
                        RunStatus.FAILED,
                        GenerationError(
                            code = GenerationErrorCode.UNKNOWN,
                            retryable = true,
                            detail = t.message?.take(160),
                        ),
                    )
                }
            }
        } finally {
            active.remove(spec.sessionId, holder)
            clearRunState(spec.sessionId)
        }
    }

    private fun clearRunState(sessionId: SessionId) {
        runStates.computeIfPresent(sessionId) { _, flow ->
            flow.value = null
            null
        }
    }
}

private const val CONFIRMATION_TIMEOUT_MS = 60_000L
