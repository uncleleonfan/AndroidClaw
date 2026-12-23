package com.androidclaw.execution.a11y

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogLevel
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
            val result = ActionResult(
                success = true,
                layer = ExecutionLayer.TREE,
                evidence = evidence,
                snapshot = screen,
                durationMs = System.currentTimeMillis() - startedAt,
            )
            OperationLog.a11y(
                title = "无障碍手势成功：${action.javaClass.simpleName}",
                level = OperationLogLevel.SUCCESS,
                detail = "动作：$action\n执行详情：$evidence\n耗时：${result.durationMs}ms\n前台包名：${screen.packageName}",
            )
            result
        } catch (t: Throwable) {
            val result = ActionResult.failure(t.message ?: t.javaClass.simpleName, System.currentTimeMillis() - startedAt)
            OperationLog.a11y(
                title = "无障碍手势失败：${action.javaClass.simpleName}",
                level = OperationLogLevel.ERROR,
                detail = "动作：$action\n原因：${t.message ?: t.javaClass.simpleName}\n耗时：${result.durationMs}ms\n前台包名：${screen.packageName}",
            )
            result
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
        val requested = action.target?.let { resolve(it, screen) }
        val container = requested ?: screen.flatten()
            .filter { it.ref != "root" && it.scrollable && it.bounds.width > 0 && it.bounds.height > 0 }
            .maxByOrNull { it.bounds.area }
        val live = container?.let { findLiveNode(service, it) }
        if (live != null && live.isScrollable) {
            val nodeAction = when (action.direction) {
                Direction.DOWN, Direction.RIGHT -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                Direction.UP, Direction.LEFT -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            }
            if (live.performAction(nodeAction)) return "滚动节点 ${container?.ref} ${action.direction}"
        }
        val metrics = android.content.res.Resources.getSystem().displayMetrics
        val screenWidth = metrics.widthPixels
        val screenHeight = metrics.heightPixels
        val bounds = container?.bounds
        val centerX = bounds?.centerX ?: (screenWidth / 2)
        val centerY = bounds?.centerY ?: (screenHeight / 2)
        val distance = action.distance.coerceIn(0.2f, 2f)
        val horizontal = action.direction == Direction.LEFT || action.direction == Direction.RIGHT
        val span = ((if (horizontal) bounds?.width else bounds?.height)
            ?.takeIf { it > 0 } ?: (if (horizontal) screenWidth else screenHeight)).toFloat()
        val travel = (span * 0.5f * distance).coerceIn(1f, span * 0.7f)
        val half = (travel / 2).toInt().coerceAtLeast(1)
        var fromX = centerX
        var fromY = centerY
        var toX = centerX
        var toY = centerY
        // direction 表示页面内容滚动方向：「向下」看下方内容 → 手指向上滑。
        when (action.direction) {
            Direction.DOWN -> {
                fromY = centerY + half
                toY = centerY - half
            }
            Direction.UP -> {
                fromY = centerY - half
                toY = centerY + half
            }
            Direction.RIGHT -> {
                fromX = centerX + half
                toX = centerX - half
            }
            Direction.LEFT -> {
                fromX = centerX - half
                toX = centerX + half
            }
        }
        val dispatched = dispatchStroke(
            service,
            fromX.coerceIn(0, screenWidth - 1), fromY.coerceIn(0, screenHeight - 1),
            toX.coerceIn(0, screenWidth - 1), toY.coerceIn(0, screenHeight - 1),
            (300 + 150 * distance).toLong(),
        )
        if (!dispatched) throw IllegalStateException("滚动手势注入失败")
        return if (container != null) {
            "滚动 ${container.ref} ${action.direction}"
        } else {
            "滚动 ${action.direction}"
        }
    }

    private fun swipe(
        service: AccessibilityService,
        screen: ScreenSnapshot,
        action: UiAction.Swipe,
    ): String {
        val (fromX, fromY) = resolvePoint("起点", action.from, screen)
        val (toX, toY) = resolvePoint("终点", action.to, screen)
        val dispatched = dispatchStroke(service, fromX, fromY, toX, toY, 400L)
        if (!dispatched) throw IllegalStateException("滑动手势注入失败")
        return "滑动 ($fromX,$fromY) → ($toX,$toY)"
    }

    private fun resolvePoint(name: String, target: Target, screen: ScreenSnapshot): Pair<Int, Int> =
        when (target) {
            is Target.ByCoords -> target.x to target.y
            else -> resolve(target, screen)?.bounds?.let { it.centerX to it.centerY }
                ?: throw IllegalStateException("未找到${name}：$target")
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
        val roots = serviceRoots(service)
        if (roots.isEmpty()) return null
        node.viewId?.let { viewId ->
            roots.forEach { root ->
                runCatching { root.findAccessibilityNodeInfosByViewId(viewId).firstOrNull() }
                    .getOrNull()
                    ?.let { return it }
            }
        }
        if (node.label.isNotBlank()) {
            roots.forEach { root ->
                runCatching { root.findAccessibilityNodeInfosByText(node.label).firstOrNull() }
                    .getOrNull()
                    ?.let { return it }
            }
        }
        roots.forEach { root ->
            findByBounds(root, node.bounds)?.let { return it }
        }
        return null
    }

    private fun serviceRoots(service: AccessibilityService): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        val active = service.rootInActiveWindow
        if (active != null) roots += active
        val activePackage = active?.packageName?.toString()
        runCatching { service.windows }.getOrNull().orEmpty().forEach { window ->
            val root = window.root ?: return@forEach
            if (active != null && root.windowId == active.windowId) return@forEach
            val pkg = root.packageName?.toString()
            if (activePackage != null && pkg != null && pkg != activePackage) return@forEach
            roots += root
        }
        return roots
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
