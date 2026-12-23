package com.androidclaw.execution.app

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
            return AppLaunchResult.NeedsSetup(
                reason = "尚未开启无障碍服务，AndroidClaw 需要它来读取界面并自动操作。点击下方按钮去开启，回来后回复「继续」即可。",
                setup = SetupAction.OPEN_ACCESSIBILITY_SETTINGS,
            )
        }
        val appName = resolver.installedApps()
            .firstOrNull { it.packageName == packageName }?.name ?: packageName
        if (bridge.currentPackage() == packageName) {
            return AppLaunchResult.Ready(appName, packageName)
        }
        if (!bridge.launchPackage(packageName)) {
            return AppLaunchResult.Failed("无法启动「$appName」，请确认应用已安装且允许启动")
        }
        val ready = bridge.awaitPackage(packageName, COLD_START_TIMEOUT_MS)
        return if (ready) {
            AppLaunchResult.Ready(appName, packageName)
        } else {
            AppLaunchResult.Failed("等待「$appName」进入前台超时，请重试或手动打开")
        }
    }

    private companion object {
        const val COLD_START_TIMEOUT_MS = 15_000L
    }
}
