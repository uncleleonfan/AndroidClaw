package com.androidclaw.execution.core

import com.androidclaw.execution.api.Direction
import com.androidclaw.execution.api.SystemKey
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiAction
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

sealed interface ParseResult {
    data class Ok(val action: UiAction, val thought: String?) : ParseResult
    data class Error(val reason: String) : ParseResult
}

@Serializable
data class ActionWire(
    val thought: String? = null,
    val action: String = "",
    val target: String? = null,
    val ref: String? = null,
    val viewId: String? = null,
    val text: String? = null,
    val coords: List<Int>? = null,
    val direction: String? = null,
    val distance: Float? = null,
    val key: String? = null,
    val timeoutMs: Long? = null,
    val summary: String? = null,
    val reason: String? = null,
)

/** 模型 JSON → UiAction 的纯函数校验；thought 只用于审计，不参与执行。 */
class ActionParser(
    private val json: Json = Json { ignoreUnknownKeys = true },
    private val maxCoordinate: Int = 10_000,
) {
    fun parse(raw: String): ParseResult {
        val cleaned = stripFence(raw)
        if (cleaned.isBlank()) return ParseResult.Error("模型输出为空")

        val wire = runCatching { json.decodeFromString<ActionWire>(cleaned) }
            .getOrElse { return ParseResult.Error("JSON 解析失败：${it.message ?: "格式错误"}") }

        return when (wire.action.trim().lowercase()) {
            "click" -> withTarget(wire) { ParseResult.Ok(UiAction.Click(it), wire.thought) }
            "long_click", "longclick" -> withTarget(wire) { ParseResult.Ok(UiAction.LongClick(it), wire.thought) }
            "input", "input_text", "inputtext" -> {
                if (wire.text.isNullOrEmpty()) {
                    ParseResult.Error("input 动作缺少 text")
                } else {
                    withTarget(wire) { ParseResult.Ok(UiAction.InputText(it, wire.text), wire.thought) }
                }
            }
            "scroll" -> {
                val direction = parseDirection(wire.direction)
                    ?: return ParseResult.Error("scroll 动作缺少有效 direction")
                val target = when {
                    !wire.ref.isNullOrBlank() -> Target.ByRef(wire.ref)
                    !wire.viewId.isNullOrBlank() -> Target.ByViewId(wire.viewId)
                    !wire.target.isNullOrBlank() -> Target.ByText(wire.target)
                    else -> null
                }
                ParseResult.Ok(
                    UiAction.Scroll(direction, wire.distance ?: 1f, target),
                    wire.thought,
                )
            }
            "swipe" -> {
                val coords = wire.coords
                if (coords == null || coords.size != 4 || coords.any { it < 0 || it > maxCoordinate }) {
                    ParseResult.Error("swipe 动作需要 4 个有效坐标")
                } else {
                    ParseResult.Ok(
                        UiAction.Swipe(
                            Target.ByCoords(coords[0], coords[1]),
                            Target.ByCoords(coords[2], coords[3]),
                        ),
                        wire.thought,
                    )
                }
            }
            "back" -> ParseResult.Ok(UiAction.Key(SystemKey.BACK), wire.thought)
            "home" -> ParseResult.Ok(UiAction.Key(SystemKey.HOME), wire.thought)
            "wait" -> ParseResult.Ok(
                UiAction.Wait((wire.timeoutMs ?: 500L).coerceIn(0, 5_000)),
                wire.thought,
            )
            "done" -> ParseResult.Ok(UiAction.Done(wire.summary.orEmpty()), wire.thought)
            "fail" -> ParseResult.Ok(UiAction.Fail(wire.reason.orEmpty()), wire.thought)
            else -> ParseResult.Error("未知动作：${wire.action}")
        }
    }

    private inline fun withTarget(wire: ActionWire, block: (Target) -> ParseResult): ParseResult {
        val target = when {
            !wire.ref.isNullOrBlank() -> Target.ByRef(wire.ref)
            !wire.viewId.isNullOrBlank() -> Target.ByViewId(wire.viewId)
            wire.coords != null && wire.coords.size >= 2 -> {
                val (x, y) = wire.coords
                if (x < 0 || y < 0 || x > maxCoordinate || y > maxCoordinate) {
                    return ParseResult.Error("坐标越界：($x,$y)")
                }
                Target.ByCoords(x, y)
            }
            !wire.target.isNullOrBlank() -> Target.ByText(wire.target)
            else -> return ParseResult.Error("动作缺少目标（ref/viewId/coords/target）")
        }
        return block(target)
    }

    private fun parseDirection(value: String?): Direction? = when (value?.trim()?.lowercase()) {
        "up" -> Direction.UP
        "down" -> Direction.DOWN
        "left" -> Direction.LEFT
        "right" -> Direction.RIGHT
        else -> null
    }

    private fun stripFence(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("```")) return trimmed
        val withoutLanguage = trimmed.substringAfter('\n')
        return withoutLanguage.substringBefore("```").trim()
    }
}
