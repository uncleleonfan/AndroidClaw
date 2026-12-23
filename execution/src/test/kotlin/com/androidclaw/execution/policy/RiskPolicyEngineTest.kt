package com.androidclaw.execution.policy

import com.androidclaw.agent.core.model.OperationRiskLevel
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiAction
import org.junit.Assert.assertEquals
import org.junit.Test

class RiskPolicyEngineTest {
    @Test
    fun paymentKeywordIsForbidden() {
        val assessment = RiskPolicyEngine.assess(
            action = UiAction.Click(Target.ByRef("n5")),
            targetLabel = "确认支付 ¥19.9",
            appName = "美团",
        )
        assertEquals(RiskDecision.FORBID, assessment.decision)
        assertEquals(OperationRiskLevel.L3, assessment.riskLevel)
    }

    @Test
    fun orderKeywordIsForbidden() {
        val assessment = RiskPolicyEngine.assess(
            action = UiAction.Click(Target.ByRef("n8")),
            targetLabel = "提交订单",
            appName = "美团",
        )
        assertEquals(RiskDecision.FORBID, assessment.decision)
    }

    @Test
    fun sendKeywordRequiresConfirmation() {
        val assessment = RiskPolicyEngine.assess(
            action = UiAction.Click(Target.ByRef("n3")),
            targetLabel = "发送",
            appName = "微信",
        )
        assertEquals(RiskDecision.CONFIRM, assessment.decision)
        assertEquals(OperationRiskLevel.L2, assessment.riskLevel)
    }

    @Test
    fun genericSearchIsAllowed() {
        val assessment = RiskPolicyEngine.assess(
            action = UiAction.InputText(Target.ByRef("n2"), "咖啡"),
            targetLabel = "搜索商品",
            appName = "美团",
        )
        assertEquals(RiskDecision.AUTO, assessment.decision)
    }

    @Test
    fun inputTextContentContainingOrderKeywordIsAllowed() {
        val assessment = RiskPolicyEngine.assess(
            action = UiAction.InputText(Target.ByRef("n2"), "帮我看看下单流程"),
            targetLabel = "搜索框",
            appName = "淘宝",
            targetRole = "Input",
        )
        assertEquals(RiskDecision.AUTO, assessment.decision)
    }

    @Test
    fun clickingInputWithOrderKeywordLabelIsAllowed() {
        val assessment = RiskPolicyEngine.assess(
            action = UiAction.Click(Target.ByRef("n2")),
            targetLabel = "搜索下单",
            appName = "淘宝",
            targetRole = "Input",
        )
        assertEquals(RiskDecision.AUTO, assessment.decision)
    }

    @Test
    fun passwordInputIsStillForbidden() {
        val assessment = RiskPolicyEngine.assess(
            action = UiAction.InputText(Target.ByRef("n3"), "123456"),
            targetLabel = "支付密码",
            appName = "支付宝",
            targetRole = "Input",
        )
        assertEquals(RiskDecision.FORBID, assessment.decision)
        assertEquals(OperationRiskLevel.L3, assessment.riskLevel)
    }

    @Test
    fun loginScreenForcesHandoff() {
        val assessment = RiskPolicyEngine.assess(
            action = UiAction.Click(Target.ByRef("n1")),
            targetLabel = "下一步",
            appName = "美团",
            screenText = "手机号登录 验证码登录",
        )
        assertEquals(RiskDecision.FORBID, assessment.decision)
        assertEquals(OperationRiskLevel.L3, assessment.riskLevel)
    }
}
