package com.androidclaw.execution.core

import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogLevel
import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.HandoffReason
import com.androidclaw.agent.core.model.OperationLayer
import com.androidclaw.agent.core.model.OperationRiskLevel
import com.androidclaw.execution.api.ActionResult
import com.androidclaw.execution.api.DeviceBridge
import com.androidclaw.execution.api.ExecutionLayer
import com.androidclaw.execution.api.ExecutionState
import com.androidclaw.execution.api.ExecutionStatus
import com.androidclaw.execution.api.ScreenSummary
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiAction
import com.androidclaw.execution.policy.RiskPolicyEngine
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout

data class LoopResult(
    val success: Boolean,
    val message: String,
    val steps: Int,
    val handoffReason: HandoffReason? = null,
)

data class StepInfo(
    val title: String,
    val detail: String? = null,
    val layer: OperationLayer? = null,
    val durationMs: Long? = null,
)

sealed interface ActionGate {
    data object Allow : ActionGate
    data class Confirm(val title: String, val description: String, val riskLevel: OperationRiskLevel) : ActionGate
    data class Forbid(
        val reason: String,
        val handoffReason: HandoffReason? = null,
    ) : ActionGate

    fun interface Checker {
        suspend fun check(action: UiAction, summary: ScreenSummary, stepIndex: Int): ActionGate
    }
}

/** 观察-行动闭环：包名校验 → 感知 → 决策 → 策略 → 执行 → 回读 → 记录步骤 → 循环。 */
class ExecutionLoop(
    private val bridge: DeviceBridge,
    private val actionProvider: ActionProvider,
    private val loopDetector: LoopDetector,
    private val clock: Clock,
    private val onStatus: (ExecutionStatus) -> Unit,
    private val awaitResume: suspend () -> Unit = {},
    private val limits: LoopLimits = LoopLimits(),
    private val actionGate: ActionGate.Checker = ActionGate.Checker { _, _, _ -> ActionGate.Allow },
    private val onStep: suspend (StepInfo) -> Unit = {},
    private val onConfirm: suspend (String, String, OperationRiskLevel) -> Boolean = { _, _, _ -> false },
) {
    data class LoopLimits(
        val maxSteps: Int = 30,
        val stepTimeoutMs: Long = 20_000,
        val totalTimeoutMs: Long = 600_000,
        val changeTimeoutMs: Long = 800,
        val maxConsecutiveDecisionFailures: Int = 5,
        val maxConsecutiveActionFailures: Int = 8,
    )

    private sealed interface CompletionOutcome {
        data class Finished(val result: LoopResult) : CompletionOutcome
        data class NextAction(val action: UiAction) : CompletionOutcome
        data object NotCompleted : CompletionOutcome
    }

    /** targetPackage 为空时跳过包名一致性校验（由前置 AppResolver 已解析并启动目标应用）。 */
    suspend fun run(goal: String, targetPackage: String): LoopResult {
        val startedAt = clock.now()
        val samples = mutableListOf<LoopDetector.Sample>()
        val recent = mutableListOf<UiAction>()
        val hints = mutableListOf<String>()
        var consecutiveDecisionFailures = 0
        var consecutiveActionFailures = 0
        var pendingAction: UiAction? = null
        var step = 0
        var strategyHint = ""
        OperationLog.task(
            "开始执行循环",
            detail = "目标：$goal\n目标应用：${targetPackage.ifBlank { "未限定" }}\n上限：${limits.maxSteps} 步 / ${limits.totalTimeoutMs}ms",
        )

        suspend fun decide(summary: ScreenSummary, extraHints: List<String> = emptyList()): UiAction? =
            try {
                withTimeout(limits.stepTimeoutMs) {
                    actionProvider.nextAction(goal, summary, recent, hints + extraHints)
                }.also {
                    consecutiveDecisionFailures = 0
                }
            } catch (t: Throwable) {
                consecutiveDecisionFailures++
                val hint = "决策失败：${t.message ?: t.javaClass.simpleName}"
                hints.add(hint)
                OperationLog.model(
                    title = "模型决策失败",
                    level = OperationLogLevel.ERROR,
                    detail = "${t.javaClass.simpleName}: ${t.message ?: "无错误信息"}",
                )
                null
            }

        /** 熔断/步数上限前给用户一次「目标是否已完成」的复核机会，避免已达成却报错。 */
        suspend fun completionCheck(summary: ScreenSummary): CompletionOutcome {
            OperationLog.task("目标完成复核", detail = "触发原因：连续失败或步数/时长上限前复核")
            val action = decide(
                summary,
                listOf("若目标「$goal」已达成（当前屏幕显示完成状态），必须输出 done；否则输出 fail 说明还差什么。"),
            ) ?: return CompletionOutcome.NotCompleted
            return when (action) {
                is UiAction.Done -> CompletionOutcome.Finished(
                    LoopResult(true, action.summary.ifBlank { "目标已完成" }, step),
                )
                is UiAction.Fail -> CompletionOutcome.Finished(
                    LoopResult(
                        false,
                        action.reason,
                        step,
                        handoffReason = RiskPolicyEngine.handoffReasonForText(action.reason),
                    ),
                )
                else -> CompletionOutcome.NextAction(action)
            }
        }

        while (step < limits.maxSteps) {
            if (clock.now() - startedAt > limits.totalTimeoutMs) {
                OperationLog.task("任务总时长超限", level = OperationLogLevel.WARN, detail = "已执行 $step 步")
                return LoopResult(false, "任务总时长超限", step, HandoffReason.EXECUTION_FAILED)
            }
            awaitResume()

            val currentPackage = bridge.currentPackage()
            if (targetPackage.isNotBlank() && currentPackage != null && currentPackage != targetPackage) {
                OperationLog.a11y(
                    title = "前台应用已切换，暂停操作",
                    level = OperationLogLevel.WARN,
                    detail = "预期=$targetPackage, 当前=$currentPackage",
                )
                return LoopResult(false, "前台应用已切换至 $currentPackage，已暂停", step)
            }
            if (!bridge.isReady()) {
                OperationLog.a11y(
                    title = "无障碍服务不可用",
                    level = OperationLogLevel.ERROR,
                    detail = "currentPackage=$currentPackage，请检查无障碍服务是否开启",
                )
                return LoopResult(false, "无障碍服务失效，请重新开启", step, HandoffReason.PERMISSION)
            }

            val screen = try {
                withTimeout(limits.stepTimeoutMs) { bridge.snapshot() }
            } catch (e: TimeoutCancellationException) {
                consecutiveActionFailures++
                OperationLog.a11y("抓取界面超时", level = OperationLogLevel.WARN, detail = "第 ${step + 1} 步前读取屏幕超时")
                addHint(hints, "界面抓取超时，请稍候重试或判断目标是否已达成")
                if (consecutiveActionFailures >= limits.maxConsecutiveActionFailures) {
                    return LoopResult(false, "连续多次未能读取界面，已暂停等待你接管", step, HandoffReason.EXECUTION_FAILED)
                }
                continue
            }
            val summary = ScreenSummary.from(screen)
            step++
            OperationLog.a11y(
                title = "读取界面 · 第 $step 步",
                detail = buildString {
                    appendLine("包名=${summary.packageName}, 页面=${summary.activity ?: "未知"}, 元素=${summary.elements.size}, 弹窗=${summary.hasDialog}")
                    append(summary.toPromptText())
                },
            )
            onStatus(
                ExecutionStatus(
                    state = ExecutionState.RUNNING,
                    stepIndex = step,
                    totalSteps = limits.maxSteps,
                    message = if (strategyHint.isBlank()) "执行第 $step 步" else "执行第 $step 步（$strategyHint）",
                ),
            )

            val pending = pendingAction
            val action: UiAction
            if (pending != null) {
                pendingAction = null
                action = pending
            } else {
                val decided = decide(summary)
                if (decided != null) {
                    action = decided
                } else if (consecutiveDecisionFailures >= limits.maxConsecutiveDecisionFailures) {
                    when (val check = completionCheck(summary)) {
                        is CompletionOutcome.Finished -> return check.result
                        is CompletionOutcome.NextAction -> {
                            OperationLog.task(
                                "目标完成复核给出可执行动作，继续执行",
                                detail = "第 $step 步：${check.action}",
                            )
                            consecutiveDecisionFailures = 0
                            consecutiveActionFailures = 0
                            action = check.action
                        }
                        CompletionOutcome.NotCompleted -> {
                            OperationLog.task("连续决策失败，暂停等待接管", level = OperationLogLevel.WARN, detail = "第 $step 步")
                            return LoopResult(false, "连续多次决策失败，已暂停等待你接管", step, HandoffReason.EXECUTION_FAILED)
                        }
                    }
                } else {
                    continue
                }
            }

            when (action) {
                is UiAction.Done -> {
                    OperationLog.task(
                        "模型判定任务完成",
                        level = OperationLogLevel.SUCCESS,
                        detail = "第 $step 步：${action.summary}",
                    )
                    return LoopResult(true, action.summary, step)
                }

                is UiAction.Fail -> {
                    OperationLog.task(
                        "模型判定任务失败",
                        level = OperationLogLevel.WARN,
                        detail = "第 $step 步：${action.reason}",
                    )
                    return LoopResult(
                        false,
                        action.reason,
                        step,
                        handoffReason = RiskPolicyEngine.handoffReasonForText(action.reason),
                    )
                }

                else -> Unit
            }

            when (val gate = actionGate.check(action, summary, step)) {
                is ActionGate.Allow -> OperationLog.task(
                    "策略判定：允许自动执行",
                    detail = "第 $step 步 $action",
                )

                is ActionGate.Confirm -> {
                    OperationLog.task(
                        "策略判定：需要用户确认",
                        level = OperationLogLevel.WARN,
                        detail = "${gate.riskLevel} · ${gate.title}：${gate.description}\n动作：$action",
                    )
                    val approved = onConfirm(gate.title, gate.description, gate.riskLevel)
                    OperationLog.task(
                        if (approved) "用户已允许执行" else "用户已取消执行",
                        level = if (approved) OperationLogLevel.INFO else OperationLogLevel.WARN,
                        detail = "第 $step 步动作：$action",
                    )
                    if (!approved) return LoopResult(false, "你取消了「${gate.title}」", step)
                }

                is ActionGate.Forbid -> {
                    OperationLog.task(
                        "策略判定：禁止执行",
                        level = OperationLogLevel.WARN,
                        detail = "${gate.reason}\n动作：$action",
                    )
                    return LoopResult(false, gate.reason, step, handoffReason = gate.handoffReason)
                }
            }

            val result = try {
                withTimeout(limits.stepTimeoutMs) { bridge.execute(action) }
            } catch (e: TimeoutCancellationException) {
                timeoutResult()
            }
            val (title, detail) = StepTitles.describe(action, summary)
            val layer = when (result.layer) {
                ExecutionLayer.TREE -> OperationLayer.TREE
                ExecutionLayer.STRUCTURED -> OperationLayer.STRUCTURED
                ExecutionLayer.VISION -> OperationLayer.VISION
            }
            OperationLog.a11y(
                title = if (result.success) "无障碍动作成功：$title" else "无障碍动作失败：$title",
                level = if (result.success) OperationLogLevel.SUCCESS else OperationLogLevel.ERROR,
                detail = buildString {
                    appendLine("动作：$action")
                    appendLine("层级：$layer, 耗时：${result.durationMs}ms")
                    appendLine("结果：${result.evidence ?: "无"}")
                    if (!detail.isNullOrBlank()) append("目标：$detail")
                }.trim(),
            )
            onStep(
                StepInfo(
                    title = if (result.success) title else "$title（失败：${result.evidence ?: "未知原因"}）",
                    detail = detail ?: result.evidence,
                    layer = layer,
                    durationMs = result.durationMs,
                ),
            )
            if (!result.success) {
                consecutiveActionFailures++
                addHint(hints, "上一步「$title」执行失败：${result.evidence ?: "未知原因"}。请换用其他控件/坐标，或判断目标是否已达成并输出 done。")
                if (consecutiveActionFailures >= limits.maxConsecutiveActionFailures) {
                    when (val check = completionCheck(summary)) {
                        is CompletionOutcome.Finished -> return check.result
                        is CompletionOutcome.NextAction -> {
                            OperationLog.task(
                                "目标完成复核给出可执行动作，继续执行",
                                detail = "第 $step 步：${check.action}",
                            )
                            consecutiveDecisionFailures = 0
                            consecutiveActionFailures = 0
                            pendingAction = check.action
                            continue
                        }
                        CompletionOutcome.NotCompleted -> {
                            OperationLog.task(
                                "连续操作未生效，暂停等待接管",
                                level = OperationLogLevel.WARN,
                                detail = "已连续失败 $consecutiveActionFailures 次，第 $step 步",
                            )
                            return LoopResult(false, "连续多次操作未生效，已暂停等待你接管", step, HandoffReason.EXECUTION_FAILED)
                        }
                    }
                }
                continue
            }
            consecutiveActionFailures = 0

            bridge.awaitChange(limits.changeTimeoutMs)
            val after = try {
                withTimeout(limits.stepTimeoutMs) { bridge.snapshot() }
            } catch (e: TimeoutCancellationException) {
                screen
            }
            val afterSummary = ScreenSummary.from(after)
            val screenText = afterSummary.elements.joinToString(" ") { it.label }

            samples += LoopDetector.Sample(after.treeHash, signatureOf(action))
            val verdict = loopDetector.evaluate(samples)
            if (verdict.repeated) {
                strategyHint = "建议换一种定位方式"
                OperationLog.task(
                    title = "检测到重复操作",
                    level = OperationLogLevel.WARN,
                    detail = "${verdict.reason}，第 $step 步动作：$action",
                )
                addHint(hints, "${verdict.reason}，若目标已达成请直接输出 done，否则换一种定位方式")
                samples.clear()
            } else if (strategyHint.isNotBlank()) {
                strategyHint = ""
            }

            recent += action
            if (recent.size > 3) recent.removeAt(0)

            // 执行后回读页面标记：登录/验证码/风控一律停止并交还用户。
            val handoffMarker = RiskPolicyEngine.HANDOFF_MARKERS.firstOrNull { screenText.contains(it) }
            if (handoffMarker != null) {
                OperationLog.task(
                    title = "页面出现接管标记：$handoffMarker",
                    level = OperationLogLevel.WARN,
                    detail = "第 $step 步停止并交还用户\n页面文本：${afterSummary.elements.joinToString(" ") { it.label }.take(300)}",
                )
                return LoopResult(
                    false,
                    "页面出现「$handoffMarker」，需要你亲自处理",
                    step,
                    handoffReason = RiskPolicyEngine.handoffReasonFor(handoffMarker),
                )
            }
        }
        when (val check = completionCheck(ScreenSummary.from(bridge.snapshot()))) {
            is CompletionOutcome.Finished -> return check.result
            else -> Unit
        }
        OperationLog.task("达到步数上限，暂停等待接管", level = OperationLogLevel.WARN, detail = "上限 ${limits.maxSteps} 步")
        return LoopResult(false, "已达到步数上限，已暂停等待你接管", step, HandoffReason.EXECUTION_FAILED)
    }

    private fun addHint(hints: MutableList<String>, hint: String) {
        hints.add(hint)
        if (hints.size > LAST_HINTS) hints.removeAt(0)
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

    private companion object {
        const val LAST_HINTS = 4
    }
}
