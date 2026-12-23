package com.androidclaw.execution.core

import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.HandoffReason
import com.androidclaw.execution.api.ActionResult
import com.androidclaw.execution.api.Bounds
import com.androidclaw.execution.api.DeviceBridge
import com.androidclaw.execution.api.ExecutionLayer
import com.androidclaw.execution.api.ScreenSnapshot
import com.androidclaw.execution.api.ScreenSummary
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiAction
import com.androidclaw.execution.api.UiNode
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ExecutionLoopTest {
    private val clock = Clock { 1_000L }

    @Test
    fun failureEvidenceIsFedBackAndCompletionCheckAvoidsFuse() = runBlocking {
        val hintsSeen = mutableListOf<List<String>>()
        var calls = 0
        val provider = object : ActionProvider {
            override suspend fun nextAction(
                goal: String,
                summary: ScreenSummary,
                recent: List<UiAction>,
                hints: List<String>,
            ): UiAction {
                hintsSeen += hints
                calls++
                // 第 6 次是熔断前的完成复核：目标已达成则输出 done
                return if (calls >= 6) {
                    UiAction.Done("6:00 AM 闹钟已设置")
                } else {
                    UiAction.Click(Target.ByRef("n1"))
                }
            }
        }
        val bridge = failingBridge()
        val loop = ExecutionLoop(
            bridge = bridge,
            actionProvider = provider,
            loopDetector = LoopDetector(),
            clock = clock,
            onStatus = {},
            limits = ExecutionLoop.LoopLimits(maxConsecutiveActionFailures = 5),
        )
        val result = loop.run("set clock to 6am", "com.android.deskclock")

        assertTrue(result.success)
        assertEquals("6:00 AM 闹钟已设置", result.message)
        assertTrue(hintsSeen.any { it.any { hint -> hint.contains("执行失败") } })
        assertTrue(hintsSeen.last().any { it.contains("若目标") })
    }

    @Test
    fun fuseIsReplacedByGracefulHandoffInsteadOfHardFailure() = runBlocking {
        val provider = object : ActionProvider {
            override suspend fun nextAction(
                goal: String,
                summary: ScreenSummary,
                recent: List<UiAction>,
                hints: List<String>,
            ): UiAction = if (hints.any { it.contains("若目标") }) {
                UiAction.Fail("仍无法设置闹钟，需要你手动确认")
            } else {
                UiAction.Click(Target.ByRef("n1"))
            }
        }
        val loop = ExecutionLoop(
            bridge = failingBridge(),
            actionProvider = provider,
            loopDetector = LoopDetector(),
            clock = clock,
            onStatus = {},
            limits = ExecutionLoop.LoopLimits(maxConsecutiveActionFailures = 5),
        )
        val result = loop.run("set clock to 6am", "com.android.deskclock")

        assertFalse(result.success)
        assertEquals(HandoffReason.EXECUTION_FAILED, result.handoffReason)
        assertFalse(result.message.contains("熔断"))
        assertEquals("仍无法设置闹钟，需要你手动确认", result.message)
    }

    @Test
    fun loopDetectionHintIsPassedToProvider() = runBlocking {
        val hintsSeen = mutableListOf<List<String>>()
        var calls = 0
        val provider = object : ActionProvider {
            override suspend fun nextAction(
                goal: String,
                summary: ScreenSummary,
                recent: List<UiAction>,
                hints: List<String>,
            ): UiAction {
                hintsSeen += hints
                calls++
                return if (calls >= 5) UiAction.Done("闹钟已设置") else UiAction.Click(Target.ByRef("n1"))
            }
        }
        val bridge = staticBridge()
        val loop = ExecutionLoop(
            bridge = bridge,
            actionProvider = provider,
            loopDetector = LoopDetector(window = 3),
            clock = clock,
            onStatus = {},
        )
        val result = loop.run("set clock to 6am", "com.android.deskclock")

        assertTrue(result.success)
        assertTrue(hintsSeen.any { it.any { hint -> hint.contains("界面无变化") || hint.contains("动作重复") } })
    }

    @Test
    fun completionCheckActionIsExecutedInsteadOfAborting() = runBlocking {
        val executed = mutableListOf<UiAction>()
        var calls = 0
        val provider = object : ActionProvider {
            override suspend fun nextAction(
                goal: String,
                summary: ScreenSummary,
                recent: List<UiAction>,
                hints: List<String>,
            ): UiAction {
                calls++
                if (hints.any { it.contains("若目标") }) return UiAction.Click(Target.ByRef("n1"))
                if (calls <= 5) throw ActionDecisionException("模型动作解析失败")
                return UiAction.Done("咖啡已下单")
            }
        }
        val loop = ExecutionLoop(
            bridge = trackingBridge(executed),
            actionProvider = provider,
            loopDetector = LoopDetector(),
            clock = clock,
            onStatus = {},
            limits = ExecutionLoop.LoopLimits(maxConsecutiveDecisionFailures = 5),
        )
        val result = loop.run("选好咖啡规格并点击选好了", "com.android.deskclock")

        assertTrue(result.success)
        assertEquals("咖啡已下单", result.message)
        assertTrue(executed.any { it is UiAction.Click && it.target == Target.ByRef("n1") })
    }

    @Test
    fun completionCheckActionAfterActionFailuresIsExecuted() = runBlocking {
        val executed = mutableListOf<UiAction>()
        var calls = 0
        val provider = object : ActionProvider {
            override suspend fun nextAction(
                goal: String,
                summary: ScreenSummary,
                recent: List<UiAction>,
                hints: List<String>,
            ): UiAction {
                calls++
                if (hints.any { it.contains("若目标") }) return UiAction.Click(Target.ByRef("n2"))
                return if (calls <= 5) UiAction.Click(Target.ByRef("n1")) else UiAction.Done("完成")
            }
        }
        val bridge = trackingBridge(executed) { it is UiAction.Click && it.target == Target.ByRef("n1") }
        val loop = ExecutionLoop(
            bridge = bridge,
            actionProvider = provider,
            loopDetector = LoopDetector(),
            clock = clock,
            onStatus = {},
            limits = ExecutionLoop.LoopLimits(maxConsecutiveActionFailures = 5),
        )
        val result = loop.run("goal", "com.android.deskclock")

        assertTrue(result.success)
        assertEquals("完成", result.message)
        assertTrue(executed.any { it is UiAction.Click && it.target == Target.ByRef("n2") })
    }

    @Test
    fun actionFailuresUseSeparateDefaultThreshold() = runBlocking {
        var reviewCall: Int? = null
        var calls = 0
        val provider = object : ActionProvider {
            override suspend fun nextAction(
                goal: String,
                summary: ScreenSummary,
                recent: List<UiAction>,
                hints: List<String>,
            ): UiAction {
                calls++
                if (hints.any { it.contains("若目标") }) {
                    if (reviewCall == null) reviewCall = calls
                    return UiAction.Done("完成")
                }
                return UiAction.Click(Target.ByRef("n1"))
            }
        }
        val loop = ExecutionLoop(
            bridge = failingBridge(),
            actionProvider = provider,
            loopDetector = LoopDetector(),
            clock = clock,
            onStatus = {},
        )
        val result = loop.run("goal", "com.android.deskclock")

        assertTrue(result.success)
        assertEquals(9, reviewCall)
    }

    private fun failingBridge(): DeviceBridge = object : DeviceBridge {
        override fun isReady(): Boolean = true
        override fun currentPackage(): String? = "com.android.deskclock"
        override suspend fun snapshot(): ScreenSnapshot = snapshotWith("6:00 AM")
        override suspend fun execute(action: UiAction): ActionResult =
            ActionResult.failure("未找到目标节点", 10)
        override suspend fun awaitChange(timeoutMs: Long): Boolean = false
    }

    private fun staticBridge(): DeviceBridge = object : DeviceBridge {
        override fun isReady(): Boolean = true
        override fun currentPackage(): String? = "com.android.deskclock"
        override suspend fun snapshot(): ScreenSnapshot = snapshotWith("6:00 AM")
        override suspend fun execute(action: UiAction): ActionResult = ActionResult(
            success = true,
            layer = ExecutionLayer.TREE,
            evidence = "点击节点 n1",
            snapshot = null,
            durationMs = 10,
        )
        override suspend fun awaitChange(timeoutMs: Long): Boolean = false
    }

    private fun trackingBridge(
        executed: MutableList<UiAction>,
        failWhen: (UiAction) -> Boolean = { false },
    ): DeviceBridge = object : DeviceBridge {
        override fun isReady(): Boolean = true
        override fun currentPackage(): String? = "com.android.deskclock"
        override suspend fun snapshot(): ScreenSnapshot = snapshotWith("6:00 AM")
        override suspend fun execute(action: UiAction): ActionResult =
            if (failWhen(action)) {
                ActionResult.failure("未找到目标节点", 10)
            } else {
                executed += action
                ActionResult(
                    success = true,
                    layer = ExecutionLayer.TREE,
                    evidence = "执行成功",
                    snapshot = null,
                    durationMs = 10,
                )
            }
        override suspend fun awaitChange(timeoutMs: Long): Boolean = false
    }

    private fun snapshotWith(label: String): ScreenSnapshot {
        val node = UiNode(
            ref = "n1",
            text = label,
            className = "android.widget.TextView",
            bounds = Bounds(0, 0, 100, 100),
            clickable = true,
            important = true,
        )
        return ScreenSnapshot(
            packageName = "com.android.deskclock",
            activity = "AlarmClock",
            root = UiNode(ref = "root", className = "root", bounds = Bounds(0, 0, 100, 100), children = listOf(node)),
            treeHash = "same-hash",
            timestamp = 1_000L,
        )
    }
}
