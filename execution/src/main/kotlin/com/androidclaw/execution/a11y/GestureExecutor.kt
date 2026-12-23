package com.androidclaw.execution.a11y

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.androidclaw.execution.api.ActionResult
import com.androidclaw.execution.api.Direction
import com.androidclaw.execution.api.ExecutionLayer
import com.androidclaw.execution.api.ScreenSnapshot
import com.androidclaw.execution.api.Target
import com.androidclaw.execution.api.UiAction
import com.androidclaw.execution.api.UiNode
import kotlinx.coroutines.delay
import kotlin.math.abs

/** 节点 ACTION_CLICK/setText 优先，坐标手势兜底。剪贴板回退默认关闭。 */
class GestureExecutor(
    private val allowClipboardFallback: Boolean = false,
) {
    private val locator = NodeLocator()

    suspend fun execute(
        service: AccessibilityService,
        action: UiAction,
        screen: ScreenSnapshot,
    ): ActionResult {
        val startedAt = System.currentTimeMillis()
        return try {
            val evidence = when (action) {
                is UiAction.Click -> click(service, screen, action.target, longPress = false)
                is UiAction.LongClick -> click(service, screen, action.target, longPress = true)
                is UiAction.InputText -> inputText(service, screen, action.target, action.text)
                is UiAction.Scroll -> scroll(service, screen, action)
                is UiAction.Swipe -> swipe(service, screen, action)
                is UiAction.Key -> key(service, action)
                is UiAction.Wait -> {
                    delay(action.timeoutMs.coerceIn(0, 5_000))
                    "等待 ${action.timeoutMs}ms"
                }
                is UiAction.Done -> "任务完成：${action.summary}"
                is UiAction.Fail -> "任务失败：${action.reason}"
            }
            ActionResult(
                success = true,
                layer = ExecutionLayer.TREE,
                evidence = evidence,
                snapshot = screen,
                durationMs = System.currentTimeMillis() - startedAt,
            )
        } catch (t: Throwable) {
            ActionResult.failure(t.message ?: t.javaClass.simpleName, System.currentTimeMillis() - startedAt)
        }
    }

    private fun click(
        service: AccessibilityService,
        screen: ScreenSnapshot,
        target: Target,
        longPress: Boolean,
    ): String {
        val node = resolve(target, screen)
        val live = node?.let { findLiveNode(service, it) }
        if (live != null) {
            val action = if (longPress) AccessibilityNodeInfo.ACTION_LONG_CLICK
            else AccessibilityNodeInfo.ACTION_CLICK
            if (live.performAction(action)) {
                return if (longPress) "长按节点 ${node?.ref}" else "点击节点 ${node?.ref}"
            }
        }
        val point = node?.bounds?.centerX?.let { x ->
            node.bounds.centerY.let { y -> x to y }
        } ?: when (target) {
            is Target.ByCoords -> target.x to target.y
            else -> throw IllegalStateException("未找到目标节点：${target}")
        }
        val duration = if (longPress) 600L else 120L
        val dispatched = dispatchStroke(service, point.first, point.second, point.first + 1, point.second + 1, duration)
        if (!dispatched) throw IllegalStateException("手势注入失败")
        return if (longPress) "长按坐标 (${point.first},${point.second})"
        else "点击坐标 (${point.first},${point.second})"
    }

    private fun inputText(
        service: AccessibilityService,
        screen: ScreenSnapshot,
        target: Target,
        text: String,
    ): String {
        val node = resolve(target, screen) ?: throw IllegalStateException("未找到输入框：${target}")
        val live = findLiveNode(service, node) ?: throw IllegalStateException("输入框已失效")
        live.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        if (live.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
            return "输入文本到节点 ${node.ref}"
        }
        if (!allowClipboardFallback) {
            throw IllegalStateException("setText 失败，剪贴板回退未开启")
        }
        val clipboard = service.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("AndroidClaw", text))
        if (!live.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
            throw IllegalStateException("剪贴板粘贴失败")
        }
        return "粘贴文本到节点 ${node.ref}"
    }

    private fun scroll(
        service: AccessibilityService,
        screen: ScreenSnapshot,
        action: UiAction.Scroll,
    ): String {
        val node = action.target?.let { resolve(it, screen) }
        val live = node?.let { findLiveNode(service, it) }
        if (live != null && live.isScrollable) {
            val nodeAction = when (action.direction) {
                Direction.DOWN, Direction.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                Direction.UP, Direction.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (live.performAction(nodeAction)) return "滚动节点 ${node?.ref} ${action.direction}"
        }
        val (cx, cy) = centerOf(node?.bounds ?: liveBounds(live), screen)
        val distance = action.distance.coerceIn(0.2f, 2f)
        val (dx, dy) = when (action.direction) {
            Direction.UP -> 0f to -400f * distance
            Direction.DOWN -> 0f to 400f * distance
            Direction.LEFT -> -400f * distance to 0f
            Direction.RIGHT -> 400f * distance to 0f
        }
        val dispatched = dispatchStroke(
            service,
            cx.toInt(), cy.toInt(),
            (cx + dx).toInt(), (cy + dy).toInt(),
            (300 + 150 * distance).toLong(),
        )
        if (!dispatched) throw IllegalStateException("滚动手势注入失败")
        return "滚动 ${action.direction}"
    }

    private fun swipe(
        service: AccessibilityService,
        screen: ScreenSnapshot,
        action: UiAction.Swipe,
    ): String {
        val from = resolve(action.from, screen) ?: throw IllegalStateException("未找到起点")
        val to = resolve(action.to, screen) ?: throw IllegalStateException("未找到终点")
        val dispatched = dispatchStroke(
            service,
            from.bounds.centerX, from.bounds.centerY,
            to.bounds.centerX, to.bounds.centerY,
            400L,
        )
        if (!dispatched) throw IllegalStateException("滑动手势注入失败")
        return "滑动 ${from.ref} → ${to.ref}"
    }

    private fun key(service: AccessibilityService, action: UiAction.Key): String = when (action.key) {
        com.androidclaw.execution.api.SystemKey.BACK -> {
            if (!service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)) {
                throw IllegalStateException("返回键注入失败")
            }
            "返回"
        }
        com.androidclaw.execution.api.SystemKey.HOME -> {
            if (!service.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME)) {
                throw IllegalStateException("Home 键注入失败")
            }
            "回到桌面"
        }
    }

    private fun resolve(target: Target, screen: ScreenSnapshot): UiNode? =
        when (val result = locator.locate(target, screen.flatten().filter { it.ref != "root" })) {
            is LocateResult.Found -> result.node
            LocateResult.NotFound -> null
        }

    private fun findLiveNode(service: AccessibilityService, node: UiNode): AccessibilityNodeInfo? {
        val root = service.rootInActiveWindow ?: return null
        node.viewId?.let { viewId ->
            runCatching { root.findAccessibilityNodeInfosByViewId(viewId).firstOrNull() }
                .getOrNull()
                ?.let { return it }
        }
        if (node.label.isNotBlank()) {
            runCatching { root.findAccessibilityNodeInfosByText(node.label).firstOrNull() }
                .getOrNull()
                ?.let { return it }
        }
        return findByBounds(root, node.bounds)
    }

    private fun findByBounds(root: AccessibilityNodeInfo, bounds: com.androidclaw.execution.api.Bounds): AccessibilityNodeInfo? {
        val rect = Rect()
        root.getBoundsInScreen(rect)
        if (abs(rect.left - bounds.left) <= 2 && abs(rect.top - bounds.top) <= 2 &&
            abs(rect.right - bounds.right) <= 2 && abs(rect.bottom - bounds.bottom) <= 2
        ) return root
        for (index in 0 until root.childCount) {
            val child = root.getChild(index) ?: continue
            val found = findByBounds(child, bounds)
            if (found != null) return found
        }
        return null
    }

    private fun liveBounds(live: AccessibilityNodeInfo?): com.androidclaw.execution.api.Bounds? {
        if (live == null) return null
        val rect = Rect()
        live.getBoundsInScreen(rect)
        return com.androidclaw.execution.api.Bounds(rect.left, rect.top, rect.right, rect.bottom)
    }

    private fun screenCenter(screen: ScreenSnapshot): Pair<Float, Float> {
        val bounds = screen.flatten().filter { it.ref != "root" }
            .map { it.bounds }
        if (bounds.isEmpty()) return 0.5f to 0.5f
        val left = bounds.minOf { it.left }.toFloat()
        val right = bounds.maxOf { it.right }.toFloat()
        val top = bounds.minOf { it.top }.toFloat()
        val bottom = bounds.maxOf { it.bottom }.toFloat()
        return (left + right) / 2 to (top + bottom) / 2
    }

    private fun centerOf(
        bounds: com.androidclaw.execution.api.Bounds?,
        screen: ScreenSnapshot,
    ): Pair<Float, Float> {
        if (bounds != null && bounds.width > 0 && bounds.height > 0) {
            return bounds.centerX.toFloat() to bounds.centerY.toFloat()
        }
        return screenCenter(screen)
    }

    private fun dispatchStroke(
        service: AccessibilityService,
        fromX: Int,
        fromY: Int,
        toX: Int,
        toY: Int,
        durationMs: Long,
    ): Boolean {
        val path = Path().apply {
            moveTo(fromX.toFloat(), fromY.toFloat())
            lineTo(toX.toFloat(), toY.toFloat())
        }
        val stroke = android.accessibilityservice.GestureDescription.StrokeDescription(path, 0L, durationMs)
        val gesture = android.accessibilityservice.GestureDescription.Builder().addStroke(stroke).build()
        return service.dispatchGesture(gesture, null, null)
    }
}
