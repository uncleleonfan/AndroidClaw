package com.androidclaw.execution.a11y

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.androidclaw.execution.api.Bounds
import com.androidclaw.execution.api.ScreenSnapshot
import com.androidclaw.execution.api.UiNode
import java.security.MessageDigest

/** 抓取无障碍树并精简：脱敏、视口过滤、Top-N 截断、稳定短 ref。 */
class NodeScanner(
    private val maxTextLength: Int = 200,
    private val maxNodes: Int = 80,
) {
    fun scan(rootInfo: AccessibilityNodeInfo?, packageName: String?): ScreenSnapshot {
        val packageNameValue = packageName.orEmpty()
        if (rootInfo == null) {
            return ScreenSnapshot(packageNameValue, null, null, "", System.currentTimeMillis())
        }

        val displayMetrics = android.content.res.Resources.getSystem().displayMetrics
        val screenWidth = displayMetrics.widthPixels
        val screenHeight = displayMetrics.heightPixels

        val candidates = mutableListOf<UiNode>()
        walk(rootInfo, candidates, screenWidth, screenHeight, depth = 0)

        val selected = candidates
            .asSequence()
            .sortedByDescending { score(it) }
            .take(maxNodes)
            .mapIndexed { index, node -> node.copy(ref = "n${index + 1}") }
            .toList()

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
        )
    }

    private fun walk(
        info: AccessibilityNodeInfo,
        out: MutableList<UiNode>,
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
        val important = info.isImportantForAccessibility

        if (inViewport && (important || clickable || editable || scrollable ||
                text != null || contentDesc != null || hint != null)
        ) {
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
                important = important,
            )
        }

        val childCount = info.childCount
        for (index in 0 until childCount) {
            val child = info.getChild(index) ?: continue
            try {
                walk(child, out, screenWidth, screenHeight, depth + 1)
            } finally {
                child.recycle()
            }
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

    private fun score(node: UiNode): Long {
        var value = node.bounds.area.coerceAtLeast(1)
        if (node.isInteractive) value *= 3
        if (node.editable) value *= 4
        if (node.label.isNotBlank()) value *= 2
        return value
    }

    private fun hash(nodes: List<UiNode>): String {
        val source = nodes.joinToString("\n") { node ->
            listOf(node.ref, node.className, node.viewId.orEmpty(), node.label,
                node.bounds.left.toString(), node.bounds.top.toString()).joinToString("|")
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(source.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    private companion object {
        const val MAX_DEPTH = 32
    }
}
