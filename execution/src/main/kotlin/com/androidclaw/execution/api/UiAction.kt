package com.androidclaw.execution.api

enum class Direction { UP, DOWN, LEFT, RIGHT }

enum class SystemKey { BACK, HOME }

/** 模型输出经 ActionParser 校验后的动作；不携带模型原始文本。 */
sealed interface UiAction {
    data class Click(val target: Target) : UiAction
    data class LongClick(val target: Target) : UiAction
    data class InputText(val target: Target, val text: String) : UiAction
    data class Scroll(val direction: Direction, val distance: Float = 1f, val target: Target? = null) : UiAction
    data class Swipe(val from: Target, val to: Target) : UiAction
    data class Key(val key: SystemKey) : UiAction
    data class Wait(val timeoutMs: Long) : UiAction

    /** 模型判定任务已完成或无法继续，用于终止循环。 */
    data class Done(val summary: String) : UiAction
    data class Fail(val reason: String) : UiAction
}
