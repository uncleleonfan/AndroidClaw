package com.androidclaw.execution.core

import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogLevel
import com.androidclaw.agent.core.model.Clock
import com.androidclaw.agent.core.model.HandoffReason
import com.androidclaw.agent.core.model.OperationRiskLevel
import com.androidclaw.agent.core.port.ConfirmationDecision
import com.androidclaw.agent.core.port.DeviceTaskRunner
import com.androidclaw.agent.core.port.StepEvent
import com.androidclaw.agent.core.port.TaskEventSink
import com.androidclaw.agent.core.port.TaskOutcome
import com.androidclaw.agent.core.port.TaskRunSpec
import com.androidclaw.execution.api.DeviceBridgeProvider
import com.androidclaw.execution.policy.RiskDecision
import com.androidclaw.execution.policy.RiskPolicyEngine

/** 由对话运行时驱动的设备任务执行器：复用无障碍树循环，输出可读步骤并落实策略门槛。 */
class ConversationalTaskRunner(
    private val bridgeProvider: DeviceBridgeProvider,
    private val actionProvider: ActionProvider,
    private val clock: Clock,
    private val loopDetector: LoopDetector = LoopDetector(),
) : DeviceTaskRunner {
    override suspend fun run(spec: TaskRunSpec, sink: TaskEventSink): TaskOutcome {
        val bridge = bridgeProvider.current()
        if (bridge == null || !bridge.isReady()) {
            OperationLog.a11y(
                title = "无障碍服务未就绪",
                level = OperationLogLevel.ERROR,
                detail = "bridge=${bridge != null}，无法启动设备任务",
            )
            return TaskOutcome.Failed("无障碍服务未就绪，请先在设置中开启无障碍服务后重试")
        }
        val appName = spec.appName?.takeIf { it.isNotBlank() }
            ?: spec.packageName?.substringAfterLast('.') ?: "目标应用"
        OperationLog.task(
            "任务执行器启动",
            detail = "目标：${spec.goal}\n应用：$appName, 包名：${spec.packageName ?: "未解析"}",
        )
        val loop = ExecutionLoop(
            bridge = bridge,
            actionProvider = actionProvider,
            loopDetector = loopDetector,
            clock = clock,
            onStatus = { _ -> Unit },
            actionGate = ActionGate.Checker { action, summary, _ ->
                val target = StepTitles.targetOf(action)
                val label = StepTitles.labelFor(target, summary)
                val role = StepTitles.roleFor(target, summary)
                val screenText = summary.elements.joinToString(" ") { it.label }
                val assessment = RiskPolicyEngine.assess(action, label, appName, screenText, role)
                OperationLog.task(
                    title = "风险策略：${assessment.decision}（${assessment.riskLevel}）",
                    level = when (assessment.decision) {
                        RiskDecision.AUTO -> OperationLogLevel.INFO
                        RiskDecision.CONFIRM, RiskDecision.FORBID -> OperationLogLevel.WARN
                    },
                    detail = buildString {
                        appendLine("动作：$action")
                        appendLine("目标控件：${label ?: "未标注"}")
                        appendLine("结论：${assessment.decision}, 风险：${assessment.riskLevel}")
                        appendLine("说明：${assessment.description}")
                        if (assessment.reason.isNotBlank()) append("原因：${assessment.reason}")
                    }.trim(),
                )
                when (assessment.decision) {
                    RiskDecision.AUTO -> ActionGate.Allow
                    RiskDecision.CONFIRM -> ActionGate.Confirm(
                        title = "确认操作",
                        description = assessment.description,
                        riskLevel = assessment.riskLevel,
                    )
                    RiskDecision.FORBID -> ActionGate.Forbid(
                        reason = assessment.reason,
                        handoffReason = if (assessment.riskLevel == OperationRiskLevel.L3) {
                            HandoffReason.L3_ACTION
                        } else {
                            HandoffReason.EXECUTION_FAILED
                        },
                    )
                }
            },
            onStep = { info ->
                sink.onStep(
                    StepEvent(
                        title = info.title,
                        detail = info.detail,
                        layer = info.layer,
                        durationMs = info.durationMs,
                    ),
                )
            },
            onConfirm = { title, description, riskLevel ->
                sink.requestConfirmation(title, description, riskLevel) == ConfirmationDecision.APPROVED
            },
        )
        val result = loop.run(spec.goal, spec.packageName.orEmpty())
        return when {
            result.success -> {
                OperationLog.task(
                    "任务执行完成",
                    level = OperationLogLevel.SUCCESS,
                    detail = result.message.ifBlank { "已在 $appName 完成操作" },
                )
                TaskOutcome.Completed(result.message.ifBlank { "已在 $appName 完成操作" })
            }

            result.handoffReason != null -> {
                OperationLog.task(
                    "任务需要用户接管",
                    level = OperationLogLevel.WARN,
                    detail = "原因=${result.handoffReason}, 说明=${result.message}",
                )
                TaskOutcome.Partial(
                    summary = "已在 $appName 停下，等待你继续",
                    reason = result.handoffReason,
                    message = result.message,
                )
            }

            else -> {
                OperationLog.task(
                    "任务执行失败",
                    level = OperationLogLevel.ERROR,
                    detail = result.message,
                )
                TaskOutcome.Failed(result.message)
            }
        }
    }
}
