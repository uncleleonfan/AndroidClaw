package com.androidclaw.execution.a11y

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.androidclaw.execution.api.Bounds
import com.androidclaw.execution.api.ScreenSnapshot
import com.androidclaw.execution.api.UiNode
import java.security.MessageDigest

/**
 * 抓取无障碍树并精简：脱敏、视口过滤、去重、稳定短 ref。
 * 只保留有文案或可交互/可滚动的节点，避免无文本布局容器挤占节点上限；保持文档顺序便于模型理解列表。
 */
class NodeScanner(
    private val maxTextLength: Int = 200,
    private val maxNodes: Int = DEFAULT_MAX_NODES,
) {
    fun scan(rootInfo: AccessibilityNodeInfo?, packageName: String?): ScreenSnapshot =
        scan(listOfNotNull(rootInfo), packageName)

    /** 合并多个窗口的根节点（WebView/嵌入弹层等可能位于非 active window）。 */
    fun scan(roots: List<AccessibilityNodeInfo>, packageName: String?): ScreenSnapshot {
        val packageNameValue = packageName.orEmpty()
        if (roots.isEmpty()) {
            return ScreenSnapshot(packageNameValue, null, null, "", System.currentTimeMillis())
        }

        val displayMetrics = android.content.res.Resources.getSystem().displayMetrics
        val screenWidth = displayMetrics.widthPixels
        val screenHeight = displayMetrics.heightPixels

        val candidates = mutableListOf<UiNode>()
        val seen = HashSet<String>()
        roots.forEach { root ->
            walk(root, candidates, seen, screenWidth, screenHeight, depth = 0)
        }

        val selected = candidates
            .take(maxNodes)
            .mapIndexed { index, node -> node.copy(ref = "n${index + 1}") }

        val syntheticRoot = UiNode(
            ref = "root",
            className = packageNameValue,
            children = selected,
        )
        return ScreenSnapshot(
            packageName = packageNameValue,
            activity = null,
            root = syntheticRoot,
            treeHash = hash(selected),
            timestamp = System.currentTimeMillis(),
            truncated = candidates.size > maxNodes,
        )
    }

    private fun walk(
        info: AccessibilityNodeInfo,
        out: MutableList<UiNode>,
        seen: MutableSet<String>,
        screenWidth: Int,
        screenHeight: Int,
        depth: Int,
    ) {
        if (depth > MAX_DEPTH) return

        val rect = Rect()
        info.getBoundsInScreen(rect)
        val inViewport = rect.right > 0 && rect.left < screenWidth &&
            rect.bottom > 0 && rect.top < screenHeight
        val className = info.className?.toString().orEmpty()
        val text = sanitize(info.text?.toString(), className, info.inputType)
        val contentDesc = sanitize(info.contentDescription?.toString(), className, info.inputType)
        val hint = sanitize(info.hintText?.toString(), className, info.inputType)
        val viewId = info.viewIdResourceName
        val clickable = info.isClickable
        val editable = info.isEditable
        val scrollable = info.isScrollable
        val hasLabel = text != null || contentDesc != null || hint != null
        val hasBounds = rect.width() > 0 && rect.height() > 0

        if (inViewport && hasBounds && (hasLabel || clickable || editable || scrollable)) {
            val key = listOf(
                className, viewId.orEmpty(), text.orEmpty(), contentDesc.orEmpty(),
                rect.left.toString(), rect.top.toString(), rect.right.toString(), rect.bottom.toString(),
            ).joinToString("|")
            if (seen.add(key)) {
                out += UiNode(
                    ref = "",
                    text = text,
                    contentDesc = contentDesc,
                    hint = hint,
                    viewId = viewId,
                    className = className,
                    bounds = Bounds(rect.left, rect.top, rect.right, rect.bottom),
                    clickable = clickable,
                    editable = editable,
                    scrollable = scrollable,
                    important = info.isImportantForAccessibility,
                )
            }
        }

        val childCount = info.childCount
        for (index in 0 until childCount) {
            val child = info.getChild(index) ?: continue
            walk(child, out, seen, screenWidth, screenHeight, depth + 1)
        }
    }

    private fun sanitize(value: String?, className: String, inputType: Int): String? {
        if (value.isNullOrBlank()) return null
        if (isSensitive(className, inputType)) return "[已隐藏]"
        return if (value.length > maxTextLength) value.take(maxTextLength) + "…" else value
    }

    private fun isSensitive(className: String, inputType: Int): Boolean {
        if (className.contains("Password", ignoreCase = true) ||
            className.contains("Passcode", ignoreCase = true)
        ) return true
        val passwordFlag = android.text.InputType.TYPE_MASK_VARIATION and
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        val visiblePasswordFlag = android.text.InputType.TYPE_MASK_VARIATION and
            android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        val variation = inputType and android.text.InputType.TYPE_MASK_VARIATION
        return variation == passwordFlag || variation == visiblePasswordFlag ||
            (inputType and android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD) != 0
    }

    private fun hash(nodes: List<UiNode>): String {
        val source = nodes.joinToString("\n") { node ->
            listOf(node.ref, node.className, node.viewId.orEmpty(), node.label,
                node.bounds.left.toString(), node.bounds.top.toString()).joinToString("|")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    companion object {
        const val DEFAULT_MAX_NODES = 160
        private const val MAX_DEPTH = 64
    }
}
