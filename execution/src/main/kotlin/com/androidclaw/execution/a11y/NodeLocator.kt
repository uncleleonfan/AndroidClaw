package com.androidclaw.execution.a11y

import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiNode

sealed interface LocateResult {
    data class Found(val node: UiNode) : LocateResult
    data object NotFound : LocateResult
}

/**
 * 多策略定位，命中即停。纯 JVM 逻辑，不依赖 Android。
 * 顺序：ref → viewId → 文本精确 → 正则/包含 → 语义模糊 → 坐标。
 */
class NodeLocator {
    fun locate(target: Target, nodes: List<UiNode>): LocateResult {
        val candidates = when (target) {
            is Target.ByRef -> nodes.filter { it.ref == target.ref }

            is Target.ByViewId -> nodes.filter { node ->
                node.viewId == target.id || node.viewId?.endsWith("/${target.id}") == true
            }

            is Target.ByText -> locateByText(target, nodes)

            is Target.ByCoords -> nodes
                .filter { it.bounds.contains(target.x, target.y) }
                .sortedBy { it.bounds.area }
        }
        return candidates.firstOrNull()?.let { LocateResult.Found(it) } ?: LocateResult.NotFound
    }

    private fun locateByText(target: Target.ByText, nodes: List<UiNode>): List<UiNode> {
        val exact = nodes.filter { node ->
            node.text == target.text || node.contentDesc == target.text || node.hint == target.text
        }
        if (exact.isNotEmpty()) return exact

        if (target.regex) {
            val regex = runCatching { Regex(target.text) }.getOrNull() ?: return emptyList()
            return nodes.filter { node -> regex.containsMatchIn(node.label) }
        }

        val contains = nodes.filter { it.label.contains(target.text, ignoreCase = true) }
        if (contains.isNotEmpty()) return contains

        // 语义模糊：模型给的目标描述可能比标签更短或更长，允许双向包含。
        return nodes.filter { node ->
            node.label.isNotBlank() && target.text.contains(node.label, ignoreCase = true)
        }
    }
}
