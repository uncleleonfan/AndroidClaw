package com.androidclaw.execution.a11y

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import com.androidclaw.execution.api.ActionResult
import com.androidclaw.execution.api.DeviceBridge
import com.androidclaw.execution.api.ScreenSnapshot
import com.androidclaw.execution.api.UiAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 无障碍服务壳：把系统能力适配为 DeviceBridge，业务判定全部下沉到纯逻辑类。 */
class ClawAccessibilityService : AccessibilityService(), DeviceBridge {
    private val nodeScanner = NodeScanner()
    private val gestureExecutor = GestureExecutor()
    private val windowChangeObserver = WindowChangeObserver()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event != null) windowChangeObserver.onEvent(event)
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    override fun isReady(): Boolean = instance === this && rootInActiveWindow != null

    override fun currentPackage(): String? =
        rootInActiveWindow?.packageName?.toString()
            ?: windows?.firstNotNullOfOrNull { it.root?.packageName?.toString() }

    override suspend fun snapshot(): ScreenSnapshot = withContext(Dispatchers.IO) {
        val root = rootInActiveWindow
        nodeScanner.scan(root, root?.packageName?.toString())
    }

    override suspend fun execute(action: UiAction): ActionResult = withContext(Dispatchers.IO) {
        val screen = snapshot()
        gestureExecutor.execute(this@ClawAccessibilityService, action, screen)
    }

    override suspend fun awaitChange(timeoutMs: Long): Boolean =
        windowChangeObserver.awaitChange(timeoutMs)

    companion object {
        @Volatile
        var instance: ClawAccessibilityService? = null
            private set
    }
}
