package com.androidclaw.execution.core

import com.androidclaw.execution.api.Direction
import com.androidclaw.execution.api.ScreenSummary
import com.androidclaw.execution.api.SystemKey
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiAction

/** 把结构化动作转成面向用户的可读操作记录标题，不暴露 thought 或原始 JSON。 */
object StepTitles {
    fun labelFor(target: Target?, summary: ScreenSummary): String? = when (target) {
        is Target.ByRef -> summary.elements.firstOrNull { it.ref == target.ref }?.label?.take(40)
        is Target.ByText -> target.text.take(40)
        is Target.ByViewId -> target.id.substringAfterLast('/').take(40)
        is Target.ByCoords -> "坐标 (${target.x},${target.y})"
        null -> null
    }

    fun roleFor(target: Target?, summary: ScreenSummary): String? = when (target) {
        is Target.ByRef -> summary.elements.firstOrNull { it.ref == target.ref }?.role
        is Target.ByText -> summary.elements.firstOrNull { it.label == target.text }?.role
        else -> null
    }

    fun describe(action: UiAction, summary: ScreenSummary): Pair<String, String?> {
        val label = labelFor(targetOf(action), summary)
        return when (action) {
            is UiAction.Click -> "点击「${label ?: "屏幕目标"}」" to null
            is UiAction.LongClick -> "长按「${label ?: "屏幕目标"}」" to null
            is UiAction.InputText -> "输入「${action.text.take(60)}」" to label?.let { "目标：$it" }
            is UiAction.Scroll -> "向${directionName(action.direction)}滑动" to label?.let { "区域：$it" }
            is UiAction.Swipe -> "滑动手势" to null
            is UiAction.Key -> when (action.key) {
                SystemKey.BACK -> "返回上一页" to null
                SystemKey.HOME -> "回到桌面" to null
            }
            is UiAction.Wait -> "等待页面加载" to null
            is UiAction.Done -> "任务完成" to action.summary
            is UiAction.Fail -> "任务无法继续" to action.reason
        }
    }

    fun targetOf(action: UiAction): Target? = when (action) {
        is UiAction.Click -> action.target
        is UiAction.LongClick -> action.target
        is UiAction.InputText -> action.target
        is UiAction.Scroll -> action.target
        else -> null
    }

    private fun directionName(direction: Direction): String = when (direction) {
        Direction.UP -> "上"
        Direction.DOWN -> "下"
        Direction.LEFT -> "左"
        Direction.RIGHT -> "右"
    }
}
