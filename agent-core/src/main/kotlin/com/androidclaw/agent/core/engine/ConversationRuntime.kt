@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.ContentBlock
import com.androidclaw.agent.core.model.ContextOverflowException
import com.androidclaw.agent.core.model.ErrorAction
import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.GenerationError
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.MessageContent
import com.androidclaw.agent.core.model.ModelCallException
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunSnapshot
import com.androidclaw.agent.core.model.RunSpec
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.RunTerminalHook
import com.androidclaw.agent.core.model.RuntimeEvent
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.TokenUsage
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.ChatRequest
import com.androidclaw.agent.core.port.FinalizeRunCommand
import com.androidclaw.agent.core.port.ModelStreamEvent
import com.androidclaw.agent.core.port.SessionRepository
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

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
            withContext(NonCancellable) {
                runCatching { finalizeNow(RunStatus.STOPPED, null) }
            }
            throw ce
        } catch (_: RunSupersededException) {
            // run 在数据库侧已不活跃（被删除或恢复流程接管），这里只做运行时清理。
        } catch (e: ModelCallException) {
            withContext(NonCancellable) {
                runCatching { finalizeNow(RunStatus.FAILED, e.toGenerationError()) }
            }
        } catch (_: ContextOverflowException) {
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
