package com.androidclaw.execution.app

import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogLevel
import com.androidclaw.agent.core.port.AppLaunchResult
import com.androidclaw.agent.core.port.AppLauncherPort
import com.androidclaw.agent.core.port.SetupAction
import com.androidclaw.execution.api.DeviceBridgeProvider

/** 通过无障碍服务上下文显式启动目标 App，并等待前台窗口就绪。 */
class AndroidAppLauncher(
    private val bridgeProvider: DeviceBridgeProvider,
    private val resolver: AndroidAppResolver,
) : AppLauncherPort {
    override suspend fun launch(packageName: String): AppLaunchResult {
        val bridge = bridgeProvider.current()
        if (bridge == null || !bridge.isReady()) {
            val reason = "尚未开启无障碍服务，AndroidClaw 需要它来读取界面并自动操作。点击下方按钮去开启，回来后回复「继续」即可。"
            OperationLog.a11y(
                title = "启动应用前检测到无障碍服务未就绪",
                level = OperationLogLevel.WARN,
                detail = "package=$packageName",
            )
            return AppLaunchResult.NeedsSetup(
                reason = reason,
                setup = SetupAction.OPEN_ACCESSIBILITY_SETTINGS,
            )
        }
        val appName = resolver.installedApps()
            .firstOrNull { it.packageName == packageName }?.name ?: packageName
        if (bridge.currentPackage() == packageName) {
            OperationLog.a11y(
                title = "目标应用已在前台：$appName",
                level = OperationLogLevel.SUCCESS,
                detail = "package=$packageName",
            )
            return AppLaunchResult.Ready(appName, packageName)
        }
        OperationLog.a11y("开始启动应用：$appName", detail = "package=$packageName")
        if (!bridge.launchPackage(packageName)) {
            val reason = "无法启动「$appName」，请确认应用已安装且允许启动"
            OperationLog.a11y(
                title = "启动应用失败：$appName",
                level = OperationLogLevel.ERROR,
                detail = "package=$packageName, reason=$reason",
            )
            return AppLaunchResult.Failed(reason)
        }
        val ready = bridge.awaitPackage(packageName, COLD_START_TIMEOUT_MS)
        return if (ready) {
            OperationLog.a11y(
                title = "应用已就绪：$appName",
                level = OperationLogLevel.SUCCESS,
                detail = "package=$packageName",
            )
            AppLaunchResult.Ready(appName, packageName)
        } else {
            val reason = "等待「$appName」进入前台超时，请重试或手动打开"
            OperationLog.a11y(
                title = "等待应用进入前台超时：$appName",
                level = OperationLogLevel.ERROR,
                detail = "package=$packageName, timeoutMs=$COLD_START_TIMEOUT_MS",
            )
            AppLaunchResult.Failed(reason)
        }
    }

    private companion object {
        const val COLD_START_TIMEOUT_MS = 15_000L
    }
}
