package com.androidclaw.execution.api

data class Bounds(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    val width: Int get() = (right - left).coerceAtLeast(0)
    val height: Int get() = (bottom - top).coerceAtLeast(0)
    val centerX: Int get() = (left + right) / 2
    val centerY: Int get() = (top + bottom) / 2
    val area: Long get() = width.toLong() * height.toLong()

    fun contains(x: Int, y: Int): Boolean = x in left..right && y in top..bottom
}

data class UiNode(
    val ref: String,
    val text: String? = null,
    val contentDesc: String? = null,
    val hint: String? = null,
    val viewId: String? = null,
    val className: String = "",
    val bounds: Bounds = Bounds(0, 0, 0, 0),
    val clickable: Boolean = false,
    val editable: Boolean = false,
    val scrollable: Boolean = false,
    val important: Boolean = true,
    val children: List<UiNode> = emptyList(),
) {
    val isInteractive: Boolean get() = clickable || editable || scrollable

    val label: String get() = text ?: contentDesc ?: hint ?: ""
}

data class ScreenSnapshot(
    val packageName: String,
    val activity: String?,
    val root: UiNode?,
    val treeHash: String,
    val timestamp: Long,
    val truncated: Boolean = false,
) {
    fun flatten(): List<UiNode> {
        if (root == null) return emptyList()
        val result = mutableListOf<UiNode>()
        fun walk(node: UiNode) {
            result += node
            node.children.forEach(::walk)
        }
        walk(root)
        return result
    }
}
