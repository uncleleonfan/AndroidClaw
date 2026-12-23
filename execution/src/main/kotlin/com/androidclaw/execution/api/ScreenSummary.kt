package com.androidclaw.execution.api

data class ScreenElement(
    val ref: String,
    val role: String,
    val label: String,
    val bounds: Bounds,
)

data class ScreenSummary(
    val packageName: String,
    val activity: String?,
    val title: String?,
    val elements: List<ScreenElement>,
    val hasDialog: Boolean,
    val hasInput: Boolean,
    val layer: ExecutionLayer = ExecutionLayer.TREE,
    val truncated: Boolean = false,
) {
    companion object {
        fun from(snapshot: ScreenSnapshot): ScreenSummary {
            val nodes = snapshot.flatten().filter { it.ref != "root" }
            val elements = nodes.map { node ->
                ScreenElement(
                    ref = node.ref,
                    role = when {
                        node.editable -> "Input"
                        node.clickable -> "Button"
                        node.scrollable -> "Scroll"
                        else -> "Text"
                    },
                    label = node.label,
                    bounds = node.bounds,
                )
            }
            return ScreenSummary(
                packageName = snapshot.packageName,
                activity = snapshot.activity,
                title = nodes.firstOrNull { it.text?.isNotBlank() == true }?.text?.take(60),
                elements = elements,
                hasDialog = nodes.any { it.className.contains("Dialog", ignoreCase = true) },
                hasInput = nodes.any { it.editable },
                layer = ExecutionLayer.TREE,
                truncated = snapshot.truncated,
            )
        }
    }

    /** 注入模型的扁平文本；UI 内容由调用方作为不可信数据包装。 */
    fun toPromptText(): String = buildString {
        appendLine("[屏幕] $packageName / ${activity ?: "未知页面"}")
        if (!title.isNullOrBlank()) appendLine("[标题] $title")
        appendLine("[可交互元素]")
        if (elements.isEmpty()) {
            appendLine("  （无可交互元素）")
        } else {
            elements.forEach { element ->
                appendLine("  ${element.ref} [${element.role}] ${element.label} " +
                    "(${element.bounds.left},${element.bounds.top})-(${element.bounds.right},${element.bounds.bottom})")
            }
        }
        if (truncated) appendLine("[标记] 可交互元素已截断")
        appendLine("[弹窗] ${if (hasDialog) "有" else "无"}")
    }
}
