package com.androidclaw.execution.core

import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogCategory
import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelRole
import com.androidclaw.agent.core.port.ChatModelGateway
import com.androidclaw.agent.core.port.ChatRequest
import com.androidclaw.agent.core.port.ModelStreamEvent
import com.androidclaw.agent.core.port.TextCompletionRequest
import com.androidclaw.agent.core.port.TextCompletionResult
import com.androidclaw.execution.api.ActionResult
import com.androidclaw.execution.api.Bounds
import com.androidclaw.execution.api.DeviceBridge
import com.androidclaw.execution.api.ExecutionLayer
import com.androidclaw.execution.api.ScreenSnapshot
import com.androidclaw.execution.api.ScreenSummary
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiAction
import com.androidclaw.execution.api.UiNode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OperationLogInstrumentationTest {

    @Before
    fun setUp() {
        OperationLog.clear()
    }

    @After
    fun tearDown() {
        OperationLog.clear()
    }

    @Test
    fun modelActionProviderLogsModelReturnAndParsedAction() = runBlocking {
        val raw = """{"action":"click","ref":"n1","thought":"点击搜索"}"""
        val gateway = object : ChatModelGateway {
            override suspend fun resolveReadiness(override: ModelRef?): ModelReadiness =
                ModelReadiness(ready = true)

            override fun streamChat(modelRef: ModelRef?, request: ChatRequest): Flow<ModelStreamEvent> =
                emptyFlow()

            override suspend fun completeText(role: ModelRole, request: TextCompletionRequest) =
                TextCompletionResult(raw)
        }
        val provider = ModelActionProvider(gateway)
        val summary = ScreenSummary(
            packageName = "com.android.deskclock",
            activity = "AlarmClock",
            title = "闹钟",
            elements = listOf(
                com.androidclaw.execution.api.ScreenElement("n1", "Button", "搜索", Bounds(0, 0, 100, 100)),
            ),
            hasDialog = false,
            hasInput = false,
        )

        provider.nextAction("打开搜索", summary, emptyList(), emptyList())

        val modelEntries = OperationLog.snapshot().filter { it.category == OperationLogCategory.MODEL }
        assertTrue(modelEntries.any { it.title.contains("模型动作决策") && it.detail?.contains(raw) == true })
    }

    @Test
    fun executionLoopLogsAccessibilityOperationsAndResult() = runBlocking {
        val provider = object : ActionProvider {
            override suspend fun nextAction(
                goal: String,
                summary: ScreenSummary,
                recent: List<UiAction>,
                hints: List<String>,
            ): UiAction = UiAction.Done("已完成")
        }
        val bridge = object : DeviceBridge {
            override fun isReady(): Boolean = true
            override fun currentPackage(): String? = "com.android.deskclock"
            override suspend fun snapshot(): ScreenSnapshot = fakeSnapshot()
            override suspend fun execute(action: UiAction): ActionResult = ActionResult(
                success = true,
                layer = ExecutionLayer.TREE,
                evidence = "点击节点 n1",
                snapshot = null,
                durationMs = 12,
            )

            override suspend fun awaitChange(timeoutMs: Long): Boolean = false
        }
        val loop = ExecutionLoop(
            bridge = bridge,
            actionProvider = provider,
            loopDetector = LoopDetector(),
            clock = Clock { 1_000L },
            onStatus = {},
        )

        loop.run("打开搜索", "com.android.deskclock")

        val a11yEntries = OperationLog.snapshot().filter { it.category == OperationLogCategory.A11Y }
        assertTrue(a11yEntries.any { it.title.contains("读取界面") && it.detail?.contains("com.android.deskclock") == true })
        assertTrue(OperationLog.snapshot().any { it.category == OperationLogCategory.TASK && it.title.contains("模型判定任务完成") })
    }

    private fun fakeSnapshot(): ScreenSnapshot {
        val node = UiNode(
            ref = "n1",
            text = "搜索",
            className = "android.widget.Button",
            bounds = Bounds(0, 0, 100, 100),
            clickable = true,
        )
        return ScreenSnapshot(
            packageName = "com.android.deskclock",
            activity = "AlarmClock",
            root = UiNode(ref = "root", className = "root", bounds = Bounds(0, 0, 100, 100), children = listOf(node)),
            treeHash = "hash",
            timestamp = 1_000L,
        )
    }
}
