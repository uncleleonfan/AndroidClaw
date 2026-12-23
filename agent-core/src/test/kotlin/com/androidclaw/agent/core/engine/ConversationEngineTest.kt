@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.AttachmentId
import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.CommandOutcome
import com.androidclaw.agent.core.model.CommandRejection
import com.androidclaw.agent.core.model.EditAndResendCommand
import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.IdGenerator
import com.androidclaw.agent.core.model.MessageContent
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.agent.core.model.ModelCallException
import com.androidclaw.agent.core.model.ModelSnapshot
import com.androidclaw.agent.core.model.RegenerateCommand
import com.androidclaw.agent.core.model.RetryCommand
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.SendMessageCommand
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.SessionStatus
import com.androidclaw.agent.core.port.ChatRequest
import com.androidclaw.agent.core.port.FinalizeRunCommand
import com.androidclaw.agent.core.port.ModelStreamEvent
import com.androidclaw.agent.core.port.PromptRole
import com.androidclaw.agent.core.port.SendCommit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationEngineTest {

    private class Harness(
        val scope: TestScope,
        instanceId: String = "instance-1",
    ) {
        val repo = InMemorySessionRepository()
        val gateway = FakeChatGateway()
        var now = 1_000L
        val clock = Clock { now }
        val ids = IdGenerator { "gen-${idCounter++}" }
        val titleService = TitleService(repo, gateway, clock)
        val runtimeScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scope.testScheduler))
        val runtime = ConversationRuntime(
            gateway = gateway,
            repository = repo,
            assembler = ContextAssembler(),
            clock = clock,
            scope = runtimeScope,
            limits = RuntimeLimits(maxConcurrentRuns = 3, flushIntervalMs = 20, checkpointIntervalMs = 100, checkpointChars = 4096),
            terminalHook = titleService,
            processInstanceId = instanceId,
        )
        val engine = ConversationEngine(
            repository = repo,
            runtime = runtime,
            gateway = gateway,
            assembler = ContextAssembler(),
            idGenerator = ids,
            clock = clock,
        )

        private companion object {
            var idCounter = 0
        }
    }

    private fun TestScope.harness(instanceId: String = "instance-1"): Harness = Harness(this, instanceId)

    private fun okText(text: String, reasoning: String? = null): List<ModelStreamEvent> = buildList {
        add(ModelStreamEvent.Started("req-1", "test-model"))
        if (reasoning != null) add(ModelStreamEvent.ReasoningDelta(reasoning))
        add(ModelStreamEvent.TextDelta(text))
        add(ModelStreamEvent.Usage(com.androidclaw.agent.core.model.TokenUsage(12, 8)))
        add(ModelStreamEvent.Completed(FinishReason.STOP))
    }

    @Test
    fun sendStreamsAndPersistsThenSecondTurnIncludesHistory() = runTest {
        val h = harness()
        h.gateway.streamHandler = { flowOf(*okText("你好，世界").toTypedArray()) }
        h.gateway.completionHandler = { _, _ -> com.androidclaw.agent.core.port.TextCompletionResult("问候测试") }

        val first = h.engine.send(
            SendMessageCommand(
                sessionId = SessionId("s1"),
                clientMessageId = MessageId("u1"),
                text = "你好，请介绍一下自己",
                requestedAt = 100,
            ),
        )
        assertTrue(first is CommandOutcome.Accepted)
        advanceUntilIdle()

        val snapshot = h.repo.loadSnapshot(SessionId("s1"))
        assertNotNull(snapshot)
        val session = snapshot!!.session
        assertEquals(SessionStatus.IDLE, session.status)
        assertEquals(2, snapshot.messages.size)
        val assistant = snapshot.messages.last()
        assertEquals(MessageRole.ASSISTANT, assistant.role)
        assertEquals(MessageStatus.COMPLETE, assistant.status)
        assertEquals("你好，世界", assistant.plainText)
        assertEquals(MessageContent.text("你好，世界"), assistant.content)
        assertEquals("问候测试", session.title)
        assertTrue(session.titleBaseMessageId == MessageId("u1"))
        assertEquals(listOf(PromptRole.SYSTEM, PromptRole.USER), h.gateway.streamRequests[0].messages.map { it.role })
        // 首轮完成后触发了标题补全，且使用 SUMMARY 角色
        assertEquals(1, h.gateway.completionRoles.size)
        assertEquals(com.androidclaw.agent.core.model.ModelRole.SUMMARY, h.gateway.completionRoles.first())

        val second = h.engine.send(
            SendMessageCommand(
                sessionId = SessionId("s1"),
                clientMessageId = MessageId("u2"),
                text = "继续",
                requestedAt = 200,
            ),
        )
        assertTrue(second is CommandOutcome.Accepted)
        advanceUntilIdle()

        val request2 = h.gateway.streamRequests[1]
        assertEquals(listOf(PromptRole.SYSTEM, PromptRole.USER, PromptRole.ASSISTANT, PromptRole.USER), request2.messages.map { it.role })
        assertEquals("你好，请介绍一下自己", request2.messages[1].content)
        assertEquals("你好，世界", request2.messages[2].content)
        assertEquals("继续", request2.messages[3].content)
        val final = h.repo.loadSnapshot(SessionId("s1"))!!
        assertEquals(4, final.messages.size)
        assertEquals("你好，世界", final.messages[1].plainText)
        assertEquals("继续", final.messages[2].plainText)
        assertEquals("你好，世界", final.messages[3].plainText)
    }

    @Test
    fun stopKeepsPartialContentAndAllowsImmediateNextSend() = runTest {
        val h = harness()
        h.gateway.streamHandler = {
            flow {
                emit(ModelStreamEvent.Started("req", "test-model"))
                emit(ModelStreamEvent.TextDelta("部分内容"))
                awaitCancellation()
            }
        }
        val sid = SessionId("s-stop")
        val outcome = h.engine.send(SendMessageCommand(sid, MessageId("u1"), "长回答", requestedAt = 100))
        assertTrue(outcome is CommandOutcome.Accepted)
        val accepted = outcome as CommandOutcome.Accepted

        runCurrent()
        advanceTimeBy(25)
        runCurrent()
        assertEquals("部分内容", h.runtime.runState(sid).value?.content)

        h.engine.stop(sid)
        val snapshot = h.repo.loadSnapshot(sid)!!
        val assistant = snapshot.messages.last()
        assertEquals(MessageStatus.STOPPED, assistant.status)
        assertEquals("部分内容", assistant.plainText)
        assertEquals(RunStatus.STOPPED, h.repo.getRun(accepted.runId)?.status)
        assertEquals(SessionStatus.IDLE, snapshot.session.status)
        assertNull(h.runtime.runState(sid).value)

        // 停止后可立即再次发送，上一轮部分内容保留在上下文中
        h.gateway.streamHandler = { flowOf(*okText("第二轮").toTypedArray()) }
        assertTrue(h.engine.send(SendMessageCommand(sid, MessageId("u2"), "继续", requestedAt = 500)) is CommandOutcome.Accepted)
        advanceUntilIdle()
        val request2 = h.gateway.streamRequests[1]
        assertTrue(request2.messages.any { it.role == PromptRole.ASSISTANT && it.content == "部分内容" })
        assertEquals("第二轮", h.repo.loadSnapshot(sid)!!.messages.last().plainText)
    }

    @Test
    fun failurePreservesPartialAndRetryUsesNewAttemptOnSameMessage() = runTest {
        val h = harness()
        h.gateway.streamHandler = {
            flow {
                emit(ModelStreamEvent.Started("req", "test-model"))
                emit(ModelStreamEvent.TextDelta("坏了一半"))
                throw ModelCallException(GenerationErrorCode.PROVIDER_ERROR, retryable = true, httpStatus = 503)
            }
        }
        val sid = SessionId("s-retry")
        val accepted = h.engine.send(SendMessageCommand(sid, MessageId("u1"), "问题", requestedAt = 100))
            as CommandOutcome.Accepted
        advanceUntilIdle()

        val failed = h.repo.loadSnapshot(sid)!!
        val message = failed.messages.last()
        assertEquals(MessageStatus.FAILED, message.status)
        assertEquals("坏了一半", message.plainText)
        assertEquals(GenerationErrorCode.PROVIDER_ERROR, message.error?.code)
        assertTrue(message.error?.retryable == true)
        assertEquals(SessionStatus.FAILED, failed.session.status)
        assertEquals(RunStatus.FAILED, h.repo.getRun(accepted.runId)?.status)

        h.gateway.streamHandler = { flowOf(*okText("完整回答").toTypedArray()) }
        val retry = h.engine.retry(RetryCommand(sid, message.id, requestedAt = 300))
        assertTrue(retry is CommandOutcome.Accepted)
        advanceUntilIdle()

        val retried = h.repo.loadSnapshot(sid)!!
        val finalMessage = retried.messages.last()
        assertEquals(message.id, finalMessage.id)
        assertEquals(MessageStatus.COMPLETE, finalMessage.status)
        assertEquals("完整回答", finalMessage.plainText)
        assertEquals(SessionStatus.IDLE, retried.session.status)
        assertEquals(1, retried.messages.count { it.role == MessageRole.USER })
        assertEquals(2, h.repo.getAttemptCount(message.id))
        val oldRun = h.repo.getRun(accepted.runId)!!
        assertEquals(RunStatus.FAILED, oldRun.status)
        assertEquals("坏了一半", oldRun.contentText)
        val newRun = h.repo.getRun((retry as CommandOutcome.Accepted).runId)!!
        assertEquals(2, newRun.attemptNo)
        assertEquals(RunStatus.COMPLETED, newRun.status)
    }

    @Test
    fun regenerateCreatesSiblingAndKeepsOldBranchOutOfContext() = runTest {
        val h = harness()
        h.gateway.streamHandler = { flowOf(*okText("第一版").toTypedArray()) }
        val sid = SessionId("s-regen")
        val first = h.engine.send(SendMessageCommand(sid, MessageId("u1"), "写一句诗", requestedAt = 100)) as CommandOutcome.Accepted
        advanceUntilIdle()
        val oldAssistant = h.repo.getMessage(first.assistantMessageId)!!

        h.gateway.streamHandler = { flowOf(*okText("第二版").toTypedArray()) }
        val regen = h.engine.regenerate(RegenerateCommand(sid, oldAssistant.id, requestedAt = 300))
        assertTrue(regen is CommandOutcome.Accepted)
        advanceUntilIdle()
        val newAssistantId = (regen as CommandOutcome.Accepted).assistantMessageId

        val snapshot = h.repo.loadSnapshot(sid)!!
        assertEquals(listOf(MessageId("u1"), newAssistantId), snapshot.messages.map { it.id })
        assertEquals("第二版", snapshot.messages.last().plainText)
        assertEquals(newAssistantId, snapshot.session.activeLeafId)
        // 旧消息保留，但不在活跃路径上
        assertEquals("第一版", h.repo.getMessage(oldAssistant.id)?.plainText)
        assertEquals(MessageStatus.COMPLETE, h.repo.getMessage(oldAssistant.id)?.status)
        // 第二次请求上下文只包含 SYSTEM + 当前用户问题，不包含旧回答
        assertEquals(listOf(PromptRole.SYSTEM, PromptRole.USER), h.gateway.streamRequests[1].messages.map { it.role })
        assertEquals(false, h.gateway.streamRequests[1].messages.any { it.content == "第一版" })
        // 两条助手消息共享同一父节点
        assertEquals(oldAssistant.parentId, h.repo.getMessage(newAssistantId)?.parentId)
    }

    @Test
    fun editAndResendBranchesFromParentAndKeepsOldMessages() = runTest {
        val h = harness()
        h.gateway.streamHandler = { flowOf(*okText("旧回答").toTypedArray()) }
        val sid = SessionId("s-edit")
        val first = h.engine.send(SendMessageCommand(sid, MessageId("u1"), "原始问题", requestedAt = 100)) as CommandOutcome.Accepted
        advanceUntilIdle()
        val oldAssistantId = first.assistantMessageId

        h.gateway.streamHandler = { flowOf(*okText("新回答").toTypedArray()) }
        val edit = h.engine.editAndResend(
            EditAndResendCommand(sessionId = sid, messageId = MessageId("u1"), text = "修改后的问题", requestedAt = 300),
        )
        assertTrue(edit is CommandOutcome.Accepted)
        advanceUntilIdle()
        val accepted = edit as CommandOutcome.Accepted
        val newUserId = accepted.userMessageId!!

        val snapshot = h.repo.loadSnapshot(sid)!!
        assertEquals(listOf(newUserId, accepted.assistantMessageId), snapshot.messages.map { it.id })
        assertEquals("修改后的问题", snapshot.messages.first().plainText)
        assertEquals("新回答", snapshot.messages.last().plainText)
        assertEquals(accepted.assistantMessageId, snapshot.session.activeLeafId)
        // 旧分支仍存在
        assertEquals("原始问题", h.repo.getMessage(MessageId("u1"))?.plainText)
        assertEquals("旧回答", h.repo.getMessage(oldAssistantId)?.plainText)
        // 新请求上下文不包含旧问题与旧回答
        val secondRequest = h.gateway.streamRequests[1]
        assertEquals(listOf(PromptRole.SYSTEM, PromptRole.USER), secondRequest.messages.map { it.role })
        assertEquals("修改后的问题", secondRequest.messages.last().content)
        assertTrue(secondRequest.messages.none { it.content == "原始问题" || it.content == "旧回答" })
        // 新用户消息是原用户消息的兄弟节点（parent 均为 null）
        assertNull(h.repo.getMessage(newUserId)?.parentId)
        assertNull(h.repo.getMessage(MessageId("u1"))?.parentId)
    }

    @Test
    fun incompleteStreamWithoutFinishReasonBecomesStreamInterrupted() = runTest {
        val h = harness()
        h.gateway.streamHandler = {
            flow {
                emit(ModelStreamEvent.TextDelta("被截断的内容"))
                // 既没有 Completed 也没有抛错，流直接结束
            }
        }
        val sid = SessionId("s-interrupted")
        h.engine.send(SendMessageCommand(sid, MessageId("u1"), "问题", requestedAt = 100))
        advanceUntilIdle()

        val snapshot = h.repo.loadSnapshot(sid)!!
        val message = snapshot.messages.last()
        assertEquals(MessageStatus.FAILED, message.status)
        assertEquals("被截断的内容", message.plainText)
        assertEquals(GenerationErrorCode.STREAM_INTERRUPTED, message.error?.code)
        assertTrue(message.error?.retryable == true)
        assertEquals(SessionStatus.FAILED, snapshot.session.status)
    }

    @Test
    fun contentFilterFinishesAsFailedWithoutRetry() = runTest {
        val h = harness()
        h.gateway.streamHandler = {
            flowOf(
                ModelStreamEvent.TextDelta("部分"),
                ModelStreamEvent.Completed(FinishReason.CONTENT_FILTER),
            )
        }
        val sid = SessionId("s-filter")
        val accepted = h.engine.send(SendMessageCommand(sid, MessageId("u1"), "问题", requestedAt = 100)) as CommandOutcome.Accepted
        advanceUntilIdle()
        val message = h.repo.loadSnapshot(sid)!!.messages.last()
        assertEquals(MessageStatus.FAILED, message.status)
        assertEquals(GenerationErrorCode.CONTENT_FILTERED, message.error?.code)
        assertEquals(false, message.error?.retryable)
        assertEquals(FinishReason.CONTENT_FILTER, h.repo.getRun(accepted.runId)?.finishReason)
    }

    @Test
    fun doubleSendWhileRunningAndDuplicateClientMessageIdAreRejected() = runTest {
        val h = harness()
        val release = CompletableDeferred<Unit>()
        h.gateway.streamHandler = {
            flow {
                emit(ModelStreamEvent.TextDelta("开始"))
                release.await()
                emit(ModelStreamEvent.TextDelta("结束"))
                emit(ModelStreamEvent.Completed(FinishReason.STOP))
            }
        }
        val sid = SessionId("s-dup")
        val first = h.engine.send(SendMessageCommand(sid, MessageId("u1"), "问题", requestedAt = 100))
        assertTrue(first is CommandOutcome.Accepted)
        runCurrent()

        val second = h.engine.send(SendMessageCommand(sid, MessageId("u2"), "第二个问题", requestedAt = 150))
        assertTrue(second is CommandOutcome.AlreadyRunning)
        assertEquals(1, h.repo.getActivePath(sid).count { it.role == MessageRole.USER })

        release.complete(Unit)
        advanceUntilIdle()
        val duplicate = h.engine.send(SendMessageCommand(sid, MessageId("u1"), "问题", requestedAt = 300))
        assertEquals(CommandOutcome.Rejected(CommandRejection.STALE_STATE), duplicate)
        assertEquals(1, h.repo.getActivePath(sid).count { it.role == MessageRole.USER })
    }

    @Test
    fun unsupportedAttachmentAndMissingConfigAreRejectedBeforePersisting() = runTest {
        val h = harness()
        val sid = SessionId("s-invalid")
        val withAttachment = h.engine.send(
            SendMessageCommand(sid, MessageId("u1"), "看图", attachmentIds = listOf(AttachmentId("a1")), requestedAt = 100),
        )
        assertEquals(CommandOutcome.Rejected(CommandRejection.UNSUPPORTED_ATTACHMENT), withAttachment)
        assertNull(h.repo.getSession(sid))

        h.gateway.readiness = h.gateway.readiness.copy(ready = false, reason = com.androidclaw.agent.core.model.ModelUnavailableReason.NOT_CONFIGURED)
        val noConfig = h.engine.send(SendMessageCommand(sid, MessageId("u2"), "你好", requestedAt = 120))
        assertEquals(CommandOutcome.Rejected(CommandRejection.CONFIG_MISSING), noConfig)
        assertNull(h.repo.getSession(sid))
    }

    @Test
    fun processRestartRecoveryMarksStaleRunInterruptedAndAllowsRetry() = runTest {
        val h = harness()
        // 模拟上一个进程已落库但未完成、进程被杀的场景
        h.repo.commitSend(
            SendCommit(
                sessionId = SessionId("s-crash"),
                userMessageId = MessageId("u1"),
                assistantMessageId = MessageId("a1"),
                runId = RunId("r1"),
                text = "崩溃前的问题",
                titleDraft = "崩溃前的问题",
                modelRef = null,
                model = ModelSnapshot("test-model", "Test Provider"),
                ownerInstanceId = "old-instance",
                now = 100,
            ),
        )
        h.repo.checkpoint(
            RunId("r1"),
            MessageId("a1"),
            MessageContent.text("已生成的半句"),
            "已生成的半句",
            1,
            150,
        )

        val recovered = h.runtime.ensureRecovered()
        assertEquals(1, recovered)
        val run = h.repo.getRun(RunId("r1"))!!
        assertEquals(RunStatus.INTERRUPTED, run.status)
        val snapshot = h.repo.loadSnapshot(SessionId("s-crash"))!!
        val assistant = snapshot.messages.last()
        assertEquals(MessageStatus.FAILED, assistant.status)
        assertEquals("已生成的半句", assistant.plainText)
        assertEquals(GenerationErrorCode.PROCESS_INTERRUPTED, assistant.error?.code)
        assertEquals(SessionStatus.FAILED, snapshot.session.status)

        h.gateway.streamHandler = { flowOf(*okText("恢复后的回答").toTypedArray()) }
        val retry = h.engine.retry(RetryCommand(SessionId("s-crash"), MessageId("a1"), requestedAt = 400))
        assertTrue(retry is CommandOutcome.Accepted)
        advanceUntilIdle()
        assertEquals("恢复后的回答", h.repo.loadSnapshot(SessionId("s-crash"))!!.messages.last().plainText)
    }

    @Test
    fun stopRequestedBeforeProcessDeathRecoversAsStopped() = runTest {
        val h = harness()
        h.repo.commitSend(
            SendCommit(
                sessionId = SessionId("s-stop-recover"),
                userMessageId = MessageId("u1"),
                assistantMessageId = MessageId("a1"),
                runId = RunId("r1"),
                text = "问题",
                titleDraft = "问题",
                modelRef = null,
                model = ModelSnapshot("test-model"),
                ownerInstanceId = "old-instance",
                now = 100,
            ),
        )
        h.repo.checkpoint(RunId("r1"), MessageId("a1"), MessageContent.text("半句"), "半句", 1, 120)
        h.repo.markCancelRequested(RunId("r1"), 130)

        h.runtime.ensureRecovered()
        val run = h.repo.getRun(RunId("r1"))!!
        val snap = h.repo.loadSnapshot(SessionId("s-stop-recover"))!!
        assertEquals(RunStatus.STOPPED, run.status)
        assertEquals(MessageStatus.STOPPED, snap.messages.last().status)
        assertEquals("半句", snap.messages.last().plainText)
        assertEquals(SessionStatus.IDLE, snap.session.status)
    }

    @Test
    fun reasoningIsPersistedSeparatelyFromAnswer() = runTest {
        val h = harness()
        h.gateway.streamHandler = { flowOf(*okText("最终回答", reasoning = "先分析问题").toTypedArray()) }
        val sid = SessionId("s-reasoning")
        h.engine.send(SendMessageCommand(sid, MessageId("u1"), "问题", requestedAt = 100))
        advanceUntilIdle()

        val assistant = h.repo.loadSnapshot(sid)!!.messages.last()
        assertEquals("最终回答", assistant.plainText)
        assertEquals("最终回答", assistant.content.toPlainText())
        assertEquals("先分析问题", assistant.content.reasoningText())
    }

    @Test
    fun terminalIsOnlyFinalizedOnce() = runTest {
        val h = harness()
        h.gateway.streamHandler = { flowOf(*okText("完成").toTypedArray()) }
        val sid = SessionId("s-cas")
        val accepted = h.engine.send(SendMessageCommand(sid, MessageId("u1"), "问题", requestedAt = 100)) as CommandOutcome.Accepted
        advanceUntilIdle()
        val run = h.repo.getRun(accepted.runId)!!
        val second = h.repo.finalizeRun(
            FinalizeRunCommand(
                runId = run.id,
                sessionId = sid,
                assistantMessageId = accepted.assistantMessageId,
                status = RunStatus.FAILED,
                content = MessageContent.text("篡改"),
                plainText = "篡改",
                finishReason = null,
                usage = null,
                error = com.androidclaw.agent.core.model.GenerationError(GenerationErrorCode.UNKNOWN, true),
                now = 999,
            ),
        )
        assertEquals(false, second)
        assertEquals("完成", h.repo.loadSnapshot(sid)!!.messages.last().plainText)
        assertEquals(RunStatus.COMPLETED, h.repo.getRun(accepted.runId)?.status)
    }
}
