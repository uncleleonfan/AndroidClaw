package com.androidclaw.execution.a11y

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogLevel
import com.androidclaw.execution.api.ActionResult
import com.androidclaw.execution.api.DeviceBridge
import com.androidclaw.execution.api.ScreenSnapshot
import com.androidclaw.execution.api.UiAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 无障碍服务壳：把系统能力适配为 DeviceBridge，业务判定全部下沉到纯逻辑类。 */
class ClawAccessibilityService : AccessibilityService(), DeviceBridge {
    private val nodeScanner = NodeScanner()
    private val gestureExecutor = GestureExecutor()
    private val windowChangeObserver = WindowChangeObserver()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        OperationLog.a11y("无障碍服务已连接", level = OperationLogLevel.SUCCESS)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) windowChangeObserver.onEvent(event)
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        OperationLog.a11y("无障碍服务已解绑", level = OperationLogLevel.WARN)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        OperationLog.a11y("无障碍服务已断开", level = OperationLogLevel.WARN)
        super.onDestroy()
    }

    override fun isReady(): Boolean =
        instance === this && (rootInActiveWindow != null || safeWindows().any { it.root != null })

    override fun currentPackage(): String? =
        rootInActiveWindow?.packageName?.toString()
            ?: safeWindows().firstNotNullOfOrNull { it.root?.packageName?.toString() }

    override suspend fun snapshot(): ScreenSnapshot = withContext(Dispatchers.IO) {
        val activeRoot = rootInActiveWindow
        val foregroundPackage = activeRoot?.packageName?.toString()
            ?: safeWindows().firstNotNullOfOrNull { it.root?.packageName?.toString() }
        val roots = collectRoots(activeRoot, foregroundPackage)
        if (roots.isEmpty()) {
            OperationLog.a11y(
                title = "无障碍树抓取为空",
                level = OperationLogLevel.WARN,
                detail = "rootInActiveWindow=null 且无可读窗口，当前无法读取界面",
            )
        }
        nodeScanner.scan(roots, foregroundPackage)
    }

    /** 合并当前前台包名下的所有可见应用窗口根节点，避免 WebView/嵌入弹层不在 active window 时漏读。 */
    private fun collectRoots(
        activeRoot: AccessibilityNodeInfo?,
        foregroundPackage: String?,
    ): List<AccessibilityNodeInfo> {
        val roots = mutableListOf<AccessibilityNodeInfo>()
        if (activeRoot != null) roots += activeRoot
        safeWindows().forEach { window ->
            val windowType = window.type
            if (windowType != AccessibilityWindowInfo.TYPE_APPLICATION &&
                windowType != AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            ) return@forEach
            val root = window.root ?: return@forEach
            if (activeRoot != null && root.windowId == activeRoot.windowId) return@forEach
            val windowPackage = root.packageName?.toString()
            if (foregroundPackage != null && windowPackage != null && windowPackage != foregroundPackage) {
                return@forEach
            }
            roots += root
        }
        return roots
    }

    private fun safeWindows(): List<AccessibilityWindowInfo> =
        runCatching { windows }.getOrNull().orEmpty()

    override suspend fun execute(action: UiAction): ActionResult = withContext(Dispatchers.IO) {
        val screen = snapshot()
        gestureExecutor.execute(this@ClawAccessibilityService, action, screen)
    }

    override suspend fun awaitChange(timeoutMs: Long): Boolean =
        windowChangeObserver.awaitChange(timeoutMs)

    override suspend fun launchPackage(packageName: String): Boolean = withContext(Dispatchers.Main) {
        val intent = packageManager.getLaunchIntentForPackage(packageName)
        if (intent == null) {
            OperationLog.a11y(
                title = "无法构造启动 Intent",
                level = OperationLogLevel.ERROR,
                detail = "package=$packageName, getLaunchIntentForPackage 返回 null",
            )
            return@withContext false
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        val result = runCatching { startActivity(intent) }
        val success = result.isSuccess
        OperationLog.a11y(
            title = if (success) "已发起启动应用：$packageName" else "启动应用失败：$packageName",
            level = if (success) OperationLogLevel.SUCCESS else OperationLogLevel.ERROR,
            detail = result.exceptionOrNull()?.let { "${it.javaClass.simpleName}: ${it.message}" }
                ?: "intent=${intent.component}",
        )
        success
    }

    override suspend fun awaitPackage(packageName: String, timeoutMs: Long): Boolean {
        val startedAt = System.currentTimeMillis()
        val ready = withTimeoutOrNull(timeoutMs) {
            while (currentPackage() != packageName) {
                awaitChange(300)
            }
            true
        } ?: false
        OperationLog.a11y(
            title = if (ready) "目标应用已进入前台：$packageName" else "等待目标应用超时：$packageName",
            level = if (ready) OperationLogLevel.SUCCESS else OperationLogLevel.ERROR,
            detail = "耗时 ${System.currentTimeMillis() - startedAt}ms, 超时阈值 ${timeoutMs}ms, 当前前台=${currentPackage()}",
        )
        return ready
    }

    companion object {
        @Volatile
        var instance: ClawAccessibilityService? = null
            private set
    }
}
