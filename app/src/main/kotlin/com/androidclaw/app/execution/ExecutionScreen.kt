package com.androidclaw.app.execution

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidclaw.app.AppContainer
import com.androidclaw.execution.api.ExecutionState
import com.androidclaw.execution.overlay.ExecutionForegroundService

/** M0 最小执行入口：目标包名 + 任务目标 + 权限引导 + 开始/停止/暂停。 */
@Composable
fun ExecutionScreen(
    container: AppContainer,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* 拒绝时仍可使用应用内按钮与悬浮球急停 */ }
    var goal by rememberSaveable { mutableStateOf("") }
    var targetPackage by rememberSaveable { mutableStateOf("com.tencent.mm") }
    val status by container.deviceExecutionEngine.state.collectAsStateWithLifecycle()

    LaunchedEffect(status.state, status.stepIndex, status.message) {
        if (status.state == ExecutionState.RUNNING) {
            ExecutionForegroundService.update(context, status.message, status.stepIndex)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            container.deviceExecutionEngine.cancel()
            ExecutionForegroundService.stop(context)
            container.floatingBall.hide()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Button(onClick = onBack) { Text("返回") }
        Text("设备执行（M0 · 仅无障碍树）", style = MaterialTheme.typography.headlineSmall)
        Text(
            "不启动目标 App，请先手动打开要操作的 App。屏幕内容仅用于当步决策，不会截图上云。",
            style = MaterialTheme.typography.bodySmall,
        )

        PermissionHints(context = context)

        OutlinedTextField(
            value = targetPackage,
            onValueChange = { targetPackage = it },
            label = { Text("目标应用包名") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
        )
        OutlinedTextField(
            value = goal,
            onValueChange = { goal = it },
            label = { Text("任务目标") },
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
        )

        Text("状态：${status.state} ${if (status.stepIndex > 0) "第 ${status.stepIndex}/${status.totalSteps} 步" else ""}")
        if (status.message.isNotBlank()) {
            Text(status.message, style = MaterialTheme.typography.bodySmall)
        }

        Button(
            onClick = {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                ExecutionForegroundService.start(context)
                container.floatingBall.show()
                if (container.deviceExecutionEngine.start(goal.trim(), targetPackage.trim()) == null) {
                    ExecutionForegroundService.stop(context)
                    container.floatingBall.hide()
                }
            },
            enabled = goal.isNotBlank() && targetPackage.isNotBlank() &&
                status.state != ExecutionState.RUNNING && status.state != ExecutionState.PAUSED,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("开始执行")
        }
        Button(
            onClick = { container.deviceExecutionEngine.pause() },
            enabled = status.state == ExecutionState.RUNNING,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("暂停")
        }
        Button(
            onClick = { container.deviceExecutionEngine.resume() },
            enabled = status.state == ExecutionState.PAUSED,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("继续")
        }
        Button(
            onClick = {
                container.deviceExecutionEngine.cancel()
                ExecutionForegroundService.stop(context)
                container.floatingBall.hide()
            },
            enabled = status.state == ExecutionState.RUNNING || status.state == ExecutionState.PAUSED,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("停止")
        }
    }
}

@Composable
private fun PermissionHints(context: Context) {
    val accessibilityEnabled = runCatching {
        Settings.Secure.getInt(context.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
    }.getOrDefault(false)
    val overlayEnabled = Settings.canDrawOverlays(context)

    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text("无障碍服务：${if (accessibilityEnabled) "已开启" else "未开启"}")
        if (!accessibilityEnabled) {
            Button(onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }) {
                Text("去开启无障碍服务")
            }
        }
        Text("悬浮窗：${if (overlayEnabled) "已开启" else "未开启（可用通知栏急停）"}")
        if (!overlayEnabled) {
            Button(onClick = {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                )
                context.startActivity(intent)
            }) {
                Text("去开启悬浮窗")
            }
        }
    }
}
