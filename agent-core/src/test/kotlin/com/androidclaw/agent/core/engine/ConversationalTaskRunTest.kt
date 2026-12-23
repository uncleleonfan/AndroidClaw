@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.CommandOutcome
import com.androidclaw.agent.core.model.ContentBlock
import com.androidclaw.agent.core.model.HandoffReason
import com.androidclaw.agent.core.model.IdGenerator
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.SendMessageCommand
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.port.AppLaunchResult
import com.androidclaw.agent.core.port.AppLauncherPort
import com.androidclaw.agent.core.port.AppResolution
import com.androidclaw.agent.core.port.AppResolverPort
import com.androidclaw.agent.core.port.DeviceTaskRunner
import com.androidclaw.agent.core.port.MatchSource
import com.androidclaw.agent.core.port.ResolutionContext
import com.androidclaw.agent.core.port.StepEvent
import com.androidclaw.agent.core.port.TaskEventSink
import com.androidclaw.agent.core.port.TaskOutcome
import com.androidclaw.agent.core.port.TaskRunSpec
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConversationalTaskRunTest {
    @Test
    fun conversationalRequestResolvesLaunchesAndWritesOperationLogIntoConversation() = runTest {
        val repo = InMemorySessionRepository()
        val gateway = FakeChatGateway()
        val clock = Clock { 1_000L }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val launched = mutableListOf<String>()
        val resolver = object : AppResolverPort {
            override suspend fun resolve(utterance: String, context: ResolutionContext): AppResolution =
                AppResolution.Resolved("美团", "com.sankuai.meituan", 0.98f, MatchSource.ALIAS)
        }
        val launcher = object : AppLauncherPort {
            override suspend fun launch(packageName: String): AppLaunchResult {
                launched += packageName
                return AppLaunchResult.Ready("美团", packageName)
            }
        }
        val runner = object : DeviceTaskRunner {
            override suspend fun run(spec: TaskRunSpec, sink: TaskEventSink): TaskOutcome {
                sink.onStep(StepEvent("点击「搜索」", layer = com.androidclaw.agent.core.model.OperationLayer.TREE))
                sink.onStep(StepEvent("输入「咖啡」", detail = "目标：搜索商品"))
                return TaskOutcome.Partial(
                    summary = "已在美团停下，等待你继续",
                    reason = HandoffReason.L3_ACTION,
                    message = "提交订单与支付涉及资金，需要你亲自完成，完成后回复「继续」。",
                )
            }
        }
        val runtime = ConversationRuntime(
            gateway = gateway,
            repository = repo,
            assembler = ContextAssembler(),
            clock = clock,
            scope = scope,
            terminalHook = TitleService(repo, gateway, clock),
            appResolver = resolver,
            appLauncher = launcher,
            taskRunner = runner,
        )
        val engine = ConversationEngine(
            repository = repo,
            runtime = runtime,
            gateway = gateway,
            assembler = ContextAssembler(),
            idGenerator = IdGenerator { "id-${counter++}" },
            clock = clock,
            intentRouter = IntentRouter(knownAppNames = listOf("美团")),
        )
        val sid = SessionId("s-meituan")
        val accepted = engine.send(
            SendMessageCommand(sid, MessageId("u1"), "帮我在美团点一杯咖啡", requestedAt = 1_000L),
        )
        assertTrue(accepted is CommandOutcome.Accepted)
        advanceUntilIdle()

        assertEquals(listOf("com.sankuai.meituan"), launched)
        val assistant = repo.loadSnapshot(sid)!!.messages.last()
        val blocks = assistant.content.blocks
        assertTrue(blocks.any { it is ContentBlock.TaskCard && it.appName == "美团" })
        assertTrue(blocks.any { it is ContentBlock.OperationStep && it.title == "已识别应用「美团」" })
        assertTrue(blocks.any { it is ContentBlock.OperationStep && it.title == "已打开美团" })
        assertTrue(blocks.any { it is ContentBlock.OperationStep && it.title == "点击「搜索」" })
        assertTrue(blocks.any { it is ContentBlock.OperationStep && it.title == "输入「咖啡」" })
        assertTrue(blocks.any { it is ContentBlock.Handoff && it.reason == HandoffReason.L3_ACTION })
        // 操作块不进入 plainText，避免污染模型上下文
        assertEquals("已在美团停下，等待你继续", assistant.plainText)
        assertEquals(assistant.content.toPlainText(), assistant.plainText)
        assertEquals(0, gateway.streamRequests.size)

        // 挂起后说「停」应清除挂起任务，不发起新 run
        assertEquals(CommandOutcome.Done, engine.send(SendMessageCommand(sid, MessageId("u2"), "停", requestedAt = 2_000L)))
        assertEquals(null, runtime.activeRunView(sid))
        assertEquals(0, gateway.streamRequests.size)
    }

    @Test
    fun englishClockPromptResolvesAndLaunchesClockApp() = runTest {
        val repo = InMemorySessionRepository()
        val gateway = FakeChatGateway()
        val clock = Clock { 1_000L }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val launched = mutableListOf<String>()
        val resolver = object : AppResolverPort {
            override suspend fun resolve(utterance: String, context: ResolutionContext): AppResolution =
                AppResolution.Resolved("Clock", "com.android.deskclock", 0.99f, MatchSource.ALIAS)
        }
        val launcher = object : AppLauncherPort {
            override suspend fun launch(packageName: String): AppLaunchResult {
                launched += packageName
                return AppLaunchResult.Ready("Clock", packageName)
            }
        }
        val runner = object : DeviceTaskRunner {
            override suspend fun run(spec: TaskRunSpec, sink: TaskEventSink): TaskOutcome =
                TaskOutcome.Completed("已在 Clock 设置 6:00 AM 闹钟")
        }
        val runtime = ConversationRuntime(
            gateway = gateway,
            repository = repo,
            assembler = ContextAssembler(),
            clock = clock,
            scope = scope,
            terminalHook = TitleService(repo, gateway, clock),
            appResolver = resolver,
            appLauncher = launcher,
            taskRunner = runner,
        )
        val engine = ConversationEngine(
            repository = repo,
            runtime = runtime,
            gateway = gateway,
            assembler = ContextAssembler(),
            idGenerator = IdGenerator { "clock-${counter++}" },
            clock = clock,
            intentRouter = IntentRouter(knownAppNames = listOf("clock", "alarm")),
        )
        val sid = SessionId("s-clock")
        val accepted = engine.send(
            SendMessageCommand(sid, MessageId("u1"), "open clock app and set clock to 6am", requestedAt = 1_000L),
        )
        assertTrue(accepted is CommandOutcome.Accepted)
        advanceUntilIdle()

        assertEquals(listOf("com.android.deskclock"), launched)
        val blocks = repo.loadSnapshot(sid)!!.messages.last().content.blocks
        assertTrue(blocks.any { it is ContentBlock.OperationStep && it.title == "已打开Clock" })
        assertEquals(0, gateway.streamRequests.size)
    }

    @Test
    fun missingAccessibilityEmitsHandoffWithSettingsActionAndResumesOnContinue() = runTest {
        val repo = InMemorySessionRepository()
        val gateway = FakeChatGateway()
        val clock = Clock { 1_000L }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        var accessibilityEnabled = false
        val launchAttempts = mutableListOf<String>()
        val resolver = object : AppResolverPort {
            override suspend fun resolve(utterance: String, context: ResolutionContext): AppResolution =
                AppResolution.Resolved("Clock", "com.android.deskclock", 0.99f, MatchSource.ALIAS)
        }
        val launcher = object : AppLauncherPort {
            override suspend fun launch(packageName: String): AppLaunchResult {
                launchAttempts += packageName
                return if (!accessibilityEnabled) {
                    AppLaunchResult.NeedsSetup(
                        reason = "尚未开启无障碍服务，点击下方按钮去开启，回来后回复「继续」。",
                        setup = com.androidclaw.agent.core.port.SetupAction.OPEN_ACCESSIBILITY_SETTINGS,
                    )
                } else {
                    AppLaunchResult.Ready("Clock", packageName)
                }
            }
        }
        val runner = object : DeviceTaskRunner {
            override suspend fun run(spec: TaskRunSpec, sink: TaskEventSink): TaskOutcome =
                TaskOutcome.Completed("已在 Clock 设置 6:00 AM 闹钟")
        }
        val runtime = ConversationRuntime(
            gateway = gateway,
            repository = repo,
            assembler = ContextAssembler(),
            clock = clock,
            scope = scope,
            terminalHook = TitleService(repo, gateway, clock),
            appResolver = resolver,
            appLauncher = launcher,
            taskRunner = runner,
        )
        val engine = ConversationEngine(
            repository = repo,
            runtime = runtime,
            gateway = gateway,
            assembler = ContextAssembler(),
            idGenerator = IdGenerator { "a11y-${counter++}" },
            clock = clock,
            intentRouter = IntentRouter(knownAppNames = listOf("clock")),
        )
        val sid = SessionId("s-a11y")
        assertTrue(
            engine.send(SendMessageCommand(sid, MessageId("u1"), "open clock app and set clock to 6am", requestedAt = 1_000L))
                is CommandOutcome.Accepted,
        )
        advanceUntilIdle()

        val firstHandoff = repo.loadSnapshot(sid)!!.messages.last().content.blocks
            .filterIsInstance<ContentBlock.Handoff>().single()
        assertEquals(com.androidclaw.agent.core.model.HandoffAction.OPEN_ACCESSIBILITY_SETTINGS, firstHandoff.action)
        assertEquals("继续", firstHandoff.resumeHint)

        accessibilityEnabled = true
        assertTrue(
            engine.send(SendMessageCommand(sid, MessageId("u2"), "继续", requestedAt = 2_000L))
                is CommandOutcome.Accepted,
        )
        advanceUntilIdle()
        assertEquals(listOf("com.android.deskclock", "com.android.deskclock"), launchAttempts)
        assertTrue(
            repo.loadSnapshot(sid)!!.messages.last().content.blocks
                .any { it is ContentBlock.Text && it.text.contains("6:00 AM") },
        )
    }

    @Test
    fun missingAppNameOffersCandidatesAndResumesWithUserChoice() = runTest {
        val repo = InMemorySessionRepository()
        val gateway = FakeChatGateway()
        val clock = Clock { 1_000L }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val launched = mutableListOf<String>()
        val resolver = object : AppResolverPort {
            override suspend fun resolve(utterance: String, context: ResolutionContext): AppResolution =
                when {
                    utterance.contains("美团") ->
                        AppResolution.Resolved("美团", "com.sankuai.meituan", 0.98f, MatchSource.ALIAS)
                    else -> AppResolution.Ambiguous(
                        listOf(
                            com.androidclaw.agent.core.port.AppCandidate("美团", "com.sankuai.meituan", 0.5f),
                            com.androidclaw.agent.core.port.AppCandidate("瑞幸咖啡", "com.luckincoffee", 0.5f),
                        ),
                    )
                }
        }
        val launcher = object : AppLauncherPort {
            override suspend fun launch(packageName: String): AppLaunchResult {
                launched += packageName
                return AppLaunchResult.Ready("美团", packageName)
            }
        }
        val runner = object : DeviceTaskRunner {
            override suspend fun run(spec: TaskRunSpec, sink: TaskEventSink): TaskOutcome =
                TaskOutcome.Completed("已点好咖啡")
        }
        val runtime = ConversationRuntime(
            gateway = gateway,
            repository = repo,
            assembler = ContextAssembler(),
            clock = clock,
            scope = scope,
            terminalHook = TitleService(repo, gateway, clock),
            appResolver = resolver,
            appLauncher = launcher,
            taskRunner = runner,
        )
        val engine = ConversationEngine(
            repository = repo,
            runtime = runtime,
            gateway = gateway,
            assembler = ContextAssembler(),
            idGenerator = IdGenerator { "clarify-${counter++}" },
            clock = clock,
            intentRouter = IntentRouter(knownAppNames = listOf("美团", "瑞幸咖啡")),
        )
        val sid = SessionId("s-clarify")
        assertTrue(
            engine.send(SendMessageCommand(sid, MessageId("u1"), "order a cup of coffee", requestedAt = 1_000L))
                is CommandOutcome.Accepted,
        )
        advanceUntilIdle()

        val firstHandoff = repo.loadSnapshot(sid)!!.messages.last().content.blocks
            .filterIsInstance<ContentBlock.Handoff>().single()
        assertEquals(HandoffReason.CLARIFICATION, firstHandoff.reason)
        assertTrue(firstHandoff.message.contains("美团"))
        assertTrue(firstHandoff.message.contains("瑞幸咖啡"))
        assertTrue(launched.isEmpty())

        assertTrue(
            engine.send(SendMessageCommand(sid, MessageId("u2"), "美团", requestedAt = 2_000L))
                is CommandOutcome.Accepted,
        )
        advanceUntilIdle()

        assertEquals(listOf("com.sankuai.meituan"), launched)
        assertTrue(
            repo.loadSnapshot(sid)!!.messages.last().content.blocks
                .any { it is ContentBlock.OperationStep && it.title == "已打开美团" },
        )
        assertEquals(0, gateway.streamRequests.size)
    }

    private var counter = 0
}
