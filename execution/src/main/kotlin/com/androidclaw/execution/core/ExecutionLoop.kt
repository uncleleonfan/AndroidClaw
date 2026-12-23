package com.androidclaw.execution.core

import com.androidclaw.agent.core.model.Clock
import com.androidclaw.execution.api.ActionResult
import com.androidclaw.execution.api.DeviceBridge
import com.androidclaw.execution.api.ExecutionLayer
import com.androidclaw.execution.api.ExecutionState
import com.androidclaw.execution.api.ExecutionStatus
import com.androidclaw.execution.api.ScreenSummary
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiAction
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

data class LoopResult(val success: Boolean, val message: String, val steps: Int)

/** 观察-行动闭环：包名校验 → 感知 → 决策 → 执行 → 回读 → 循环。 */
class ExecutionLoop(
    private val bridge: DeviceBridge,
    private val actionProvider: ActionProvider,
    private val loopDetector: LoopDetector,
    private val clock: Clock,
    private val onStatus: (ExecutionStatus) -> Unit,
    private val awaitResume: suspend () -> Unit = {},
    private val limits: LoopLimits = LoopLimits(),
) {
    data class LoopLimits(
        val maxSteps: Int = 30,
        val stepTimeoutMs: Long = 20_000,
        val totalTimeoutMs: Long = 600_000,
        val changeTimeoutMs: Long = 800,
        val maxConsecutiveFailures: Int = 5,
    )

    suspend fun run(goal: String, targetPackage: String): LoopResult {
        val startedAt = clock.now()
        val samples = mutableListOf<LoopDetector.Sample>()
        val recent = mutableListOf<UiAction>()
        var consecutiveFailures = 0
        var step = 0
        var strategyHint = ""

        while (step < limits.maxSteps) {
            if (clock.now() - startedAt > limits.totalTimeoutMs) {
                return LoopResult(false, "任务总时长超限", step)
            }
            awaitResume()

            val currentPackage = bridge.currentPackage()
            if (currentPackage != null && currentPackage != targetPackage) {
                return LoopResult(false, "前台应用已切换至 $currentPackage，已暂停", step)
            }
            if (!bridge.isReady()) {
                return LoopResult(false, "无障碍服务失效，请重新开启", step)
            }

            val screen = try {
                withTimeout(limits.stepTimeoutMs) { bridge.snapshot() }
            } catch (e: TimeoutCancellationException) {
                consecutiveFailures++
                if (consecutiveFailures >= limits.maxConsecutiveFailures) {
                    return LoopResult(false, "界面抓取连续超时，已熔断", step)
                }
                continue
            }
            val summary = ScreenSummary.from(screen)
            step++
            onStatus(
                ExecutionStatus(
                    state = ExecutionState.RUNNING,
                    stepIndex = step,
                    totalSteps = limits.maxSteps,
                    message = if (strategyHint.isBlank()) "执行第 $step 步" else "执行第 $step 步（$strategyHint）",
                )
            )

            val action = try {
                withTimeout(limits.stepTimeoutMs) { actionProvider.nextAction(goal, summary, recent) }
            } catch (t: Throwable) {
                consecutiveFailures++
                if (consecutiveFailures >= limits.maxConsecutiveFailures) {
                    return LoopResult(false, "连续决策失败，已熔断", step)
                }
                continue
            }

            when (action) {
                is UiAction.Done -> return LoopResult(true, action.summary, step)
                is UiAction.Fail -> return LoopResult(false, action.reason, step)
                else -> Unit
            }

            val result = try {
                withTimeout(limits.stepTimeoutMs) { bridge.execute(action) }
            } catch (e: TimeoutCancellationException) {
                timeoutResult()
            }
            if (!result.success) {
                consecutiveFailures++
                if (consecutiveFailures >= limits.maxConsecutiveFailures) {
                    return LoopResult(false, "连续执行失败，已熔断：${result.evidence}", step)
                }
                continue
            }
            consecutiveFailures = 0

            bridge.awaitChange(limits.changeTimeoutMs)
            val after = try {
                withTimeout(limits.stepTimeoutMs) { bridge.snapshot() }
            } catch (e: TimeoutCancellationException) {
                screen
            }

            samples += LoopDetector.Sample(after.treeHash, signatureOf(action))
            val verdict = loopDetector.evaluate(samples)
            if (verdict.repeated) {
                strategyHint = "建议换一种定位方式"
                samples.clear()
            } else if (strategyHint.isNotBlank()) {
                strategyHint = ""
            }

            recent += action
            if (recent.size > 3) recent.removeAt(0)
        }
        return LoopResult(false, "达到步数上限（${limits.maxSteps}）", step)
    }

    private fun signatureOf(action: UiAction): String = when (action) {
        is UiAction.Click -> "click:${action.target.key()}"
        is UiAction.LongClick -> "long:${action.target.key()}"
        is UiAction.InputText -> "input:${action.target.key()}"
        is UiAction.Scroll -> "scroll:${action.direction}"
        is UiAction.Swipe -> "swipe"
        is UiAction.Key -> "key:${action.key}"
        is UiAction.Wait -> "wait"
        is UiAction.Done -> "done"
        is UiAction.Fail -> "fail"
    }

    private fun Target.key(): String = when (this) {
        is Target.ByRef -> "ref:$ref"
        is Target.ByCoords -> "coords:$x,$y"
        is Target.ByViewId -> "view:$id"
        is Target.ByText -> "text:$text"
    }

    private fun timeoutResult() = ActionResult(
        success = false,
        layer = ExecutionLayer.TREE,
        evidence = "动作执行超时",
        snapshot = null,
        durationMs = 0,
    )
}
