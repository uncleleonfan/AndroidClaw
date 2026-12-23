package com.androidclaw.app.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidclaw.agent.core.model.ModelConfigForm
import com.androidclaw.agent.core.model.ModelProviderKind
import com.androidclaw.agent.core.model.ModelReadiness
import com.androidclaw.agent.core.port.ModelConfigStore
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelSettingsScreen(
    store: ModelConfigStore,
    onBack: () -> Unit,
) {
    val viewState = store.observeConfigView().collectAsStateWithLifecycle(initialValue = null)
    val view = viewState.value
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var initialized by rememberSaveable { mutableStateOf(false) }
    var providerName by rememberSaveable { mutableStateOf(ModelProviderKind.DEEPSEEK.name) }
    var displayName by rememberSaveable { mutableStateOf("") }
    var baseUrl by rememberSaveable { mutableStateOf(DEEPSEEK_BASE_URL) }
    var chatModelId by rememberSaveable { mutableStateOf("deepseek-chat") }
    var summaryModelId by rememberSaveable { mutableStateOf("deepseek-chat") }
    var apiKey by rememberSaveable { mutableStateOf("") }
    var apiKeyVisible by rememberSaveable { mutableStateOf(false) }
    var supportsVision by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var providerMenuExpanded by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    val provider = remember(providerName) {
        runCatching { ModelProviderKind.valueOf(providerName) }.getOrDefault(ModelProviderKind.DEEPSEEK)
    }

    LaunchedEffect(view) {
        val current = view ?: return@LaunchedEffect
        if (!initialized) {
            providerName = current.provider.name
            displayName = current.displayName
            baseUrl = current.baseUrl.ifBlank { presetFor(current.provider).baseUrl }
            chatModelId = current.chatModelId
            summaryModelId = current.summaryModelId.orEmpty()
            supportsVision = current.supportsVision
            initialized = true
        }
    }

    val hasStoredKey = view?.hasApiKey == true
    val hasAnyConfig = view?.configured == true || hasStoredKey
    val canSave = baseUrl.isNotBlank() && chatModelId.isNotBlank() &&
        (apiKey.isNotBlank() || hasStoredKey) && !saving

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = { Text("模型设置") },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            ElevatedCard(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.elevatedCardColors(
                    containerColor = if (view?.configured == true) {
                        MaterialTheme.colorScheme.secondaryContainer
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerLow
                    },
                ),
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        text = if (view?.configured == true) "模型已就绪" else "尚未配置可用模型",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = if (view?.configured == true) {
                            "${providerDisplayName(view.provider, view.displayName)} · ${view.chatModelId}"
                        } else {
                            "填写兼容 OpenAI Chat Completions 的服务地址、模型 ID 与 API Key 后即可开始对话。"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            ExposedDropdownMenuBox(
                expanded = providerMenuExpanded,
                onExpandedChange = { providerMenuExpanded = !providerMenuExpanded },
            ) {
                OutlinedTextField(
                    value = providerOptionLabel(provider),
                    onValueChange = {},
                    readOnly = true,
                    label = { Text("服务商预设") },
                    trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = providerMenuExpanded) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable),
                )
                ExposedDropdownMenu(
                    expanded = providerMenuExpanded,
                    onDismissRequest = { providerMenuExpanded = false },
                ) {
                    ModelProviderKind.entries.forEach { option ->
                        DropdownMenuItem(
                            text = { Text(providerOptionLabel(option)) },
                            onClick = {
                                providerMenuExpanded = false
                                providerName = option.name
                                val preset = presetFor(option)
                                baseUrl = preset.baseUrl
                                chatModelId = preset.chatModelId
                                summaryModelId = preset.summaryModelId
                            },
                        )
                    }
                }
            }

            OutlinedTextField(
                value = baseUrl,
                onValueChange = { baseUrl = it },
                label = { Text("Base URL") },
                placeholder = { Text("https://api.example.com/v1") },
                supportingText = { Text("将在末尾拼接 /chat/completions 发起请求") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = {
                    Text(if (hasStoredKey) "API Key（已保存，留空沿用）" else "API Key")
                },
                supportingText = { Text("密钥经系统 Keystore 加密后仅保存在本机，不写入日志或数据库") },
                visualTransformation = if (apiKeyVisible) VisualTransformation.None else PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                trailingIcon = {
                    IconButton(onClick = { apiKeyVisible = !apiKeyVisible }) {
                        Icon(
                            imageVector = if (apiKeyVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                            contentDescription = if (apiKeyVisible) "隐藏密钥" else "显示密钥",
                        )
                    }
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = chatModelId,
                onValueChange = { chatModelId = it },
                label = { Text("对话模型 ID") },
                placeholder = { Text("如 deepseek-chat 或方舟推理接入点 ID") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = summaryModelId,
                onValueChange = { summaryModelId = it },
                label = { Text("标题 / 摘要模型 ID（可选）") },
                supportingText = { Text("留空时沿用对话模型") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = displayName,
                onValueChange = { displayName = it },
                label = { Text("显示名称（可选）") },
                placeholder = { Text(providerOptionLabel(provider)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "支持图像输入", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "开启后会在会话中标记 VISION 能力，图片附件将在后续版本开放",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Switch(
                    checked = supportsVision,
                    onCheckedChange = { supportsVision = it },
                )
            }

            Spacer(modifier = Modifier.height(4.dp))
            Button(
                onClick = {
                    saving = true
                    scope.launch {
                        val ok = store.saveConfig(
                            ModelConfigForm(
                                provider = provider,
                                displayName = displayName.trim(),
                                baseUrl = baseUrl.trim(),
                                apiKey = apiKey.trim().takeIf { it.isNotEmpty() },
                                chatModelId = chatModelId.trim(),
                                summaryModelId = summaryModelId.trim().takeIf { it.isNotEmpty() },
                                supportsVision = supportsVision,
                            ),
                        )
                        saving = false
                        if (ok) {
                            apiKey = ""
                            snackbarHostState.showSnackbar("模型配置已保存")
                        } else {
                            snackbarHostState.showSnackbar("保存失败：请填写 API Key")
                        }
                    }
                },
                enabled = canSave,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(50.dp),
                shape = RoundedCornerShape(14.dp),
            ) {
                Text(if (saving) "正在保存…" else "保存配置")
            }

            if (hasAnyConfig) {
                OutlinedButton(
                    onClick = { confirmClear = true },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text("清除模型配置", color = MaterialTheme.colorScheme.error)
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清除模型配置") },
            text = { Text("将删除已保存的服务地址、模型与加密密钥，之后需要重新配置才能继续对话。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmClear = false
                        scope.launch {
                            store.clearConfig()
                            providerName = ModelProviderKind.DEEPSEEK.name
                            displayName = ""
                            baseUrl = DEEPSEEK_BASE_URL
                            chatModelId = "deepseek-chat"
                            summaryModelId = "deepseek-chat"
                            apiKey = ""
                            supportsVision = false
                            snackbarHostState.showSnackbar("模型配置已清除")
                        }
                    },
                ) {
                    Text("清除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmClear = false }) { Text("取消") }
            },
        )
    }
}

private const val DEEPSEEK_BASE_URL = "https://api.deepseek.com/v1"
private const val DOUBAO_BASE_URL = "https://ark.cn-beijing.volces.com/api/v3"

private data class ProviderPreset(
    val baseUrl: String,
    val chatModelId: String,
    val summaryModelId: String,
)

private fun presetFor(provider: ModelProviderKind): ProviderPreset = when (provider) {
    ModelProviderKind.DEEPSEEK -> ProviderPreset(
        baseUrl = DEEPSEEK_BASE_URL,
        chatModelId = "deepseek-chat",
        summaryModelId = "deepseek-chat",
    )

    ModelProviderKind.DOUBAO -> ProviderPreset(
        baseUrl = DOUBAO_BASE_URL,
        chatModelId = "",
        summaryModelId = "",
    )

    ModelProviderKind.OPENAI_COMPATIBLE -> ProviderPreset(
        baseUrl = "",
        chatModelId = "",
        summaryModelId = "",
    )
}

private fun providerOptionLabel(provider: ModelProviderKind): String = when (provider) {
    ModelProviderKind.DEEPSEEK -> "DeepSeek"
    ModelProviderKind.DOUBAO -> "豆包 / 火山方舟"
    ModelProviderKind.OPENAI_COMPATIBLE -> "OpenAI 兼容服务"
}

private fun providerDisplayName(provider: ModelProviderKind, custom: String): String =
    custom.ifBlank { providerOptionLabel(provider) }
