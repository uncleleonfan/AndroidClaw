package com.androidclaw.agent.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface ContentBlock {
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : ContentBlock

    @Serializable
    @SerialName("image")
    data class Image(
        val attachmentId: AttachmentId,
        val alt: String? = null,
        val ocrText: String? = null,
    ) : ContentBlock

    /** 模型返回的推理/思考内容：可展示，但不进入 plainText，因此不会回传给模型或进入搜索索引。 */
    @Serializable
    @SerialName("reasoning")
    data class Reasoning(val text: String) : ContentBlock

    /** 设备操作任务卡：展示目标、应用与任务状态，置顶于操作记录。 */
    @Serializable
    @SerialName("task_card")
    data class TaskCard(
        val id: String,
        val goal: String,
        val appName: String? = null,
        val packageName: String? = null,
        val status: TaskCardStatus = TaskCardStatus.RUNNING,
        val stepCount: Int = 0,
        val startedAt: Long,
        val finishedAt: Long? = null,
        val summary: String? = null,
    ) : ContentBlock

    /** 单步操作记录：实时写入对话，不进入 plainText / 模型上下文。 */
    @Serializable
    @SerialName("operation_step")
    data class OperationStep(
        val id: String,
        val phase: TaskPhase,
        val stepIndex: Int? = null,
        val title: String,
        val detail: String? = null,
        val layer: OperationLayer? = null,
        val status: StepStatus = StepStatus.DONE,
        val durationMs: Long? = null,
        val timestamp: Long,
    ) : ContentBlock

    /** 内联风险确认卡片：挂起任务等待用户允许或取消。 */
    @Serializable
    @SerialName("confirmation")
    data class Confirmation(
        val id: String,
        val title: String,
        val description: String,
        val riskLevel: OperationRiskLevel,
        val status: ConfirmStatus = ConfirmStatus.PENDING,
        val expiresAt: Long? = null,
    ) : ContentBlock

    /** 内联接管卡片：L3/登录/风控/澄清等需用户亲自处理，完成后可对话续接。 */
    @Serializable
    @SerialName("handoff")
    data class Handoff(
        val id: String,
        val reason: HandoffReason,
        val message: String,
        val resumeHint: String = "继续",
        val action: HandoffAction? = null,
    ) : ContentBlock
}

/** 接管卡片可附带的系统引导动作，由 UI 侧执行跳转。 */
@Serializable
enum class HandoffAction { OPEN_ACCESSIBILITY_SETTINGS }

@Serializable
enum class TaskCardStatus { RUNNING, WAITING_USER, COMPLETED, PARTIAL, STOPPED, FAILED }

@Serializable
enum class TaskPhase { RESOLVE, LAUNCH, EXECUTE, REPORT }

@Serializable
enum class OperationLayer { STRUCTURED, TREE, VISION }

@Serializable
enum class StepStatus { RUNNING, DONE, FAILED, SKIPPED }

@Serializable
enum class OperationRiskLevel { L1, L2, L3 }

@Serializable
enum class ConfirmStatus { PENDING, APPROVED, REJECTED, TIMEOUT }

@Serializable
enum class HandoffReason {
    L3_ACTION,
    LOGIN,
    CAPTCHA,
    OTP,
    RISK_CONTROL,
    PERMISSION,
    CLARIFICATION,
    NOT_INSTALLED,
    EXECUTION_FAILED,
}

@Serializable
data class MessageContent(
    val schemaVersion: Int = 1,
    val blocks: List<ContentBlock> = emptyList(),
) {
    fun toPlainText(): String = blocks
        .filterIsInstance<ContentBlock.Text>()
        .joinToString("\n") { it.text }

    fun reasoningText(): String = blocks
        .filterIsInstance<ContentBlock.Reasoning>()
        .joinToString("\n") { it.text }

    /** 供 UI 展示的操作步骤数。 */
    fun operationStepCount(): Int = blocks.count { it is ContentBlock.OperationStep }

    companion object {
        fun text(value: String): MessageContent = MessageContent(blocks = listOf(ContentBlock.Text(value)))
        val Empty: MessageContent = MessageContent()
    }
}
