package com.androidclaw.execution.core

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
            return TaskOutcome.Failed("无障碍服务未就绪，请先在设置中开启无障碍服务后重试")
        }
        val appName = spec.appName?.takeIf { it.isNotBlank() }
            ?: spec.packageName?.substringAfterLast('.') ?: "目标应用"
        val loop = ExecutionLoop(
            bridge = bridge,
            actionProvider = actionProvider,
            loopDetector = loopDetector,
            clock = clock,
            onStatus = { _ -> Unit },
            actionGate = ActionGate.Checker { action, summary, _ ->
                val label = StepTitles.labelFor(StepTitles.targetOf(action), summary)
                val screenText = summary.elements.joinToString(" ") { it.label }
                val assessment = RiskPolicyEngine.assess(action, label, appName, screenText)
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
            result.success -> TaskOutcome.Completed(result.message.ifBlank { "已在 $appName 完成操作" })
            result.handoffReason != null -> TaskOutcome.Partial(
                summary = "已在 $appName 停下，等待你继续",
                reason = result.handoffReason,
                message = result.message,
            )
            else -> TaskOutcome.Failed(result.message)
        }
    }
}
