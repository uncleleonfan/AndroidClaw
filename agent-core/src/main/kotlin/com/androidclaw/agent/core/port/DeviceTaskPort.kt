package com.androidclaw.agent.core.port

import com.androidclaw.agent.core.model.HandoffReason
import com.androidclaw.agent.core.model.OperationLayer
import com.androidclaw.agent.core.model.OperationRiskLevel
import com.androidclaw.agent.core.model.SessionId

/** 一次设备操作的输入规格，由对话内容解析得出，不需要用户填写包名。 */
data class TaskRunSpec(
    val sessionId: SessionId,
    val goal: String,
    val appName: String? = null,
    val packageName: String? = null,
    val resumeNote: String? = null,
)

data class StepEvent(
    val title: String,
    val detail: String? = null,
    val layer: OperationLayer? = null,
    val durationMs: Long? = null,
)

enum class ConfirmationDecision { APPROVED, REJECTED, TIMEOUT }

/** 执行引擎向对话运行时回传步骤与风险确认的通道。 */
interface TaskEventSink {
    suspend fun onStep(event: StepEvent)
    suspend fun requestConfirmation(
        title: String,
        description: String,
        riskLevel: OperationRiskLevel,
    ): ConfirmationDecision
}

sealed interface TaskOutcome {
    data class Completed(val summary: String) : TaskOutcome
    data class Partial(
        val summary: String,
        val reason: HandoffReason,
        val message: String,
    ) : TaskOutcome
    data class Failed(val reason: String) : TaskOutcome
    data class Stopped(val summary: String = "已停止执行") : TaskOutcome
}

interface DeviceTaskRunner {
    suspend fun run(spec: TaskRunSpec, sink: TaskEventSink): TaskOutcome
}
