package com.androidclaw.execution.policy

import com.androidclaw.agent.core.model.OperationRiskLevel
import com.androidclaw.execution.api.UiAction

enum class RiskDecision { AUTO, CONFIRM, FORBID }

data class RiskAssessment(
    val decision: RiskDecision,
    val riskLevel: OperationRiskLevel,
    val reason: String,
    val description: String,
)

/**
 * 确定性策略引擎（纯 Kotlin，模型输出无法覆盖）。
 * 基于目标控件文案、输入文本与页面标记做语义升级，L3 直接拦截交还用户。
 */
object RiskPolicyEngine {
    private val L3_KEYWORDS = listOf(
        "确认支付", "立即支付", "去支付", "支付", "付款", "转账", "购买", "提交订单",
        "确认下单", "下单", "支付密码", "密码", "验证码", "删除账号", "注销账号",
        "安装", "允许访问", "授权", "恢复出厂",
    )
    private val L2_KEYWORDS = listOf(
        "发送", "发布", "评论", "分享", "提交", "删除", "清空", "移除",
        "退出登录", "解绑", "关注", "点赞", "收藏",
    )
    // 输入框内文案/输入内容不是按钮动作，只保留敏感凭证词的拦截
    private val INPUT_SENSITIVE_KEYWORDS = listOf("支付密码", "密码", "验证码")
    val HANDOFF_MARKERS = listOf(
        "登录", "验证码", "人机验证", "滑动验证", "操作频繁",
        "账号异常", "青少年模式", "安全验证", "实名认证",
    )

    fun assess(
        action: UiAction,
        targetLabel: String?,
        appName: String,
        screenText: String = "",
        targetRole: String? = null,
    ): RiskAssessment {
        val screenHit = HANDOFF_MARKERS.firstOrNull { screenText.contains(it) }
        if (screenHit != null) {
            return RiskAssessment(
                decision = RiskDecision.FORBID,
                riskLevel = OperationRiskLevel.L3,
                reason = "页面出现「$screenHit」，需要你亲自处理",
                description = "检测到需要用户接管的页面标记：$screenHit",
            )
        }
        val isInputTarget = action is UiAction.InputText || targetRole.equals("Input", ignoreCase = true)
        val text = buildString {
            targetLabel?.let { append(it).append(' ') }
            if (action is UiAction.InputText) append(action.text)
        }
        val l3Keywords = if (isInputTarget) INPUT_SENSITIVE_KEYWORDS else L3_KEYWORDS
        val l3 = l3Keywords.firstOrNull { text.contains(it) }
        if (l3 != null) {
            return RiskAssessment(
                decision = RiskDecision.FORBID,
                riskLevel = OperationRiskLevel.L3,
                reason = "「$l3」属于资金或高风险操作，我不会自动完成",
                description = "在 $appName 执行「$l3」相关操作",
            )
        }
        val l2 = if (isInputTarget) null else L2_KEYWORDS.firstOrNull { text.contains(it) }
        if (l2 != null) {
            return RiskAssessment(
                decision = RiskDecision.CONFIRM,
                riskLevel = OperationRiskLevel.L2,
                reason = "需要你确认后才会执行「$l2」",
                description = "在 $appName 执行「${text.trim().ifBlank { l2 }}」",
            )
        }
        return RiskAssessment(
            decision = RiskDecision.AUTO,
            riskLevel = OperationRiskLevel.L1,
            reason = "",
            description = "在 $appName 执行「${text.trim().ifBlank { action.javaClass.simpleName }}」",
        )
    }

    fun handoffReasonForText(text: String): com.androidclaw.agent.core.model.HandoffReason {
        val marker = (HANDOFF_MARKERS + L3_KEYWORDS).firstOrNull { text.contains(it) } ?: return com.androidclaw.agent.core.model.HandoffReason.EXECUTION_FAILED
        return handoffReasonFor(marker)
    }

    fun handoffReasonFor(marker: String): com.androidclaw.agent.core.model.HandoffReason = when {
        marker.contains("支付") || marker.contains("付款") || marker.contains("转账") ||
            marker.contains("购买") || marker.contains("下单") || marker.contains("密码") ->
            com.androidclaw.agent.core.model.HandoffReason.L3_ACTION
        marker.contains("登录") || marker.contains("实名") ->
            com.androidclaw.agent.core.model.HandoffReason.LOGIN
        marker.contains("验证码") || marker.contains("安全验证") ->
            com.androidclaw.agent.core.model.HandoffReason.OTP
        marker.contains("验证") -> com.androidclaw.agent.core.model.HandoffReason.CAPTCHA
        marker.contains("频繁") || marker.contains("异常") || marker.contains("青少年") ->
            com.androidclaw.agent.core.model.HandoffReason.RISK_CONTROL
        else -> com.androidclaw.agent.core.model.HandoffReason.EXECUTION_FAILED
    }
}
