package com.androidclaw.feature.session.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidclaw.agent.core.model.ContentBlock
import com.androidclaw.agent.core.model.ErrorAction
import com.androidclaw.agent.core.model.GenerationError
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.MessageRole
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.feature.session.ComposerUi
import com.androidclaw.feature.session.GenerationUi
import com.androidclaw.feature.session.LoadPhase
import com.androidclaw.feature.session.MessageBlockUi
import com.androidclaw.feature.session.MessageUi
import com.androidclaw.feature.session.ModelNoticeUi
import com.androidclaw.feature.session.NoticeUi
import com.androidclaw.feature.session.SendDisabledReason
import com.androidclaw.feature.session.SessionDialogUi
import com.androidclaw.feature.session.SessionEffect
import com.androidclaw.feature.session.SessionHeaderUi
import com.androidclaw.feature.session.SessionIntent
import com.androidclaw.feature.session.SessionNoticeAction
import com.androidclaw.feature.session.SessionUiState
import com.androidclaw.feature.session.SessionViewModel
import com.androidclaw.feature.session.userMessage
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SessionRoute(
    viewModel: SessionViewModel,
    onOpenDrawer: () -> Unit,
    onOpenModelSettings: () -> Unit,
    onOpenLogs: () -> Unit,
    onSessionRemoved: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is SessionEffect.OpenModelSettings -> onOpenModelSettings()
                is SessionEffect.CopyText -> {
                    clipboard.setText(AnnotatedString(effect.text))
                    snackbarHostState.showSnackbar("已复制到剪贴板")
                }

                is SessionEffect.ShareText -> {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, effect.text)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(intent, "分享回答"))
                    }.onFailure {
                        snackbarHostState.showSnackbar("无法打开分享面板")
                    }
                }

                is SessionEffect.OpenLink -> {
                    if (effect.url.startsWith("http://") || effect.url.startsWith("https://")) {
                        runCatching {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(effect.url)))
                        }.onFailure {
                            snackbarHostState.showSnackbar("无法打开链接")
                        }
                    }
                }

                is SessionEffect.ShowSnackbar -> snackbarHostState.showSnackbar(effect.message)
                SessionEffect.OpenAccessibilitySettings -> {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }.onFailure {
                        snackbarHostState.showSnackbar("无法打开无障碍设置，请在系统设置中手动开启")
                    }
                }
                SessionEffect.NavigateBack -> onSessionRemoved()
            }
        }
    }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) viewModel.flushDraft()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    SessionScreen(
        state = state,
        snackbarHostState = snackbarHostState,
        onIntent = viewModel::onIntent,
        onOpenDrawer = onOpenDrawer,
        onOpenLogs = onOpenLogs,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionScreen(
    state: SessionUiState,
    snackbarHostState: SnackbarHostState,
    onIntent: (SessionIntent) -> Unit,
    onOpenDrawer: () -> Unit,
    onOpenLogs: () -> Unit = {},
) {
    var menuExpanded by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onOpenDrawer) {
                        Icon(Icons.Default.Menu, contentDescription = "打开会话列表")
                    }
                },
                title = {
                    SessionTopBarTitle(
                        header = state.header,
                        onClick = { onIntent(SessionIntent.OpenModelSettings()) },
                    )
                },
                actions = {
                    IconButton(onClick = onOpenLogs) {
                        Icon(Icons.AutoMirrored.Filled.ReceiptLong, contentDescription = "操作日志")
                    }
                    Box {
                        IconButton(onClick = { menuExpanded = true }) {
                            Icon(Icons.Default.MoreVert, contentDescription = "会话菜单")
                        }
                        DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                            DropdownMenuItem(
                                text = { Text("重命名") },
                                leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onIntent(SessionIntent.OpenRenameDialog)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(if (state.header.isPinned) "取消置顶" else "置顶") },
                                leadingIcon = { Icon(Icons.Default.PushPin, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onIntent(SessionIntent.TogglePin(state.sessionId))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text(if (state.header.isArchived) "取消归档" else "归档") },
                                leadingIcon = {
                                    Icon(
                                        if (state.header.isArchived) Icons.Default.Unarchive else Icons.Default.Archive,
                                        contentDescription = null,
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    onIntent(SessionIntent.ToggleArchive(state.sessionId))
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                leadingIcon = {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                },
                                onClick = {
                                    menuExpanded = false
                                    onIntent(SessionIntent.RequestDelete)
                                },
                            )
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .imePadding(),
        ) {
            state.modelNotice?.let { notice ->
                ModelNoticeBanner(
                    notice = notice,
                    onClick = { onIntent(SessionIntent.OpenModelSettings(notice.reason)) },
                )
            }
            state.notice?.let { notice ->
                SessionNoticeBanner(
                    notice = notice,
                    onAction = {
                        when (notice.action) {
                            SessionNoticeAction.OPEN_SETTINGS -> onIntent(
                                SessionIntent.OpenModelSettings(),
                            )

                            SessionNoticeAction.RETRY_LOAD -> onIntent(SessionIntent.RetryLoad)
                            null -> Unit
                        }
                    },
                    onDismiss = { onIntent(SessionIntent.DismissNotice) },
                )
            }
            when {
                state.phase == LoadPhase.LOADING && state.messages.isEmpty() -> {
                    SessionLoading(modifier = Modifier.weight(1f))
                }

                state.phase == LoadPhase.FAILED -> {
                    SessionLoadError(
                        message = state.loadError?.message ?: "会话加载失败",
                        onRetry = { onIntent(SessionIntent.RetryLoad) },
                        modifier = Modifier.weight(1f),
                    )
                }

                else -> {
                    if (state.messages.isEmpty() && state.isNewUnsent) {
                        WelcomeContent(
                            onSuggestion = { onIntent(SessionIntent.UpdateDraft(it)) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        )
                    } else {
                        SessionTimeline(
                            state = state,
                            onIntent = onIntent,
                            modifier = Modifier
                                .fillMaxWidth()
                                .weight(1f),
                        )
                    }
                    ComposerBar(
                        composer = state.composer,
                        generation = state.generation,
                        enabled = state.phase == LoadPhase.READY,
                        onIntent = onIntent,
                    )
                }
            }
        }
    }

    when (val dialog = state.dialog) {
        is SessionDialogUi.Rename -> RenameDialog(
            currentTitle = dialog.currentTitle,
            onConfirm = { onIntent(SessionIntent.Rename(it)) },
            onDismiss = { onIntent(SessionIntent.DismissDialog) },
        )

        is SessionDialogUi.DeleteConfirm -> AlertDialog(
            onDismissRequest = { onIntent(SessionIntent.DismissDialog) },
            title = { Text("删除会话") },
            text = {
                Text(
                    if (dialog.isRunning) {
                        "「${dialog.title}」正在生成回答，删除将先停止生成并移除全部消息，且无法恢复。"
                    } else {
                        "确定删除「${dialog.title}」吗？全部消息与生成记录将被移除，且无法恢复。"
                    },
                )
            },
            confirmButton = {
                TextButton(onClick = { onIntent(SessionIntent.ConfirmDelete) }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { onIntent(SessionIntent.DismissDialog) }) {
                    Text("取消")
                }
            },
        )

        null -> Unit
    }
}

@Composable
private fun SessionTopBarTitle(
    header: SessionHeaderUi,
    onClick: () -> Unit,
) {
    Column(
        modifier = Modifier
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
    ) {
        Text(
            text = header.title.ifBlank { "新对话" },
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (header.modelLabel.isNotBlank()) {
            Text(
                text = header.modelLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ModelNoticeBanner(
    notice: ModelNoticeUi,
    onClick: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = notice.message,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onClick) { Text(notice.actionLabel) }
        }
    }
}

@Composable
private fun SessionNoticeBanner(
    notice: NoticeUi,
    onAction: () -> Unit,
    onDismiss: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = notice.message,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.weight(1f),
            )
            notice.actionLabel?.let { label ->
                TextButton(onClick = onAction) { Text(label) }
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = "关闭提示")
            }
        }
    }
}

@Composable
private fun SessionLoading(modifier: Modifier = Modifier) {
    Box(modifier = modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator()
            Spacer(modifier = Modifier.size(12.dp))
            Text(
                text = "正在加载会话…",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun SessionLoadError(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(
            imageVector = Icons.Default.ErrorOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(42.dp),
        )
        Spacer(modifier = Modifier.size(12.dp))
        Text(text = "加载失败", style = MaterialTheme.typography.titleMedium)
        Spacer(modifier = Modifier.size(4.dp))
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.size(16.dp))
        Button(onClick = onRetry) { Text("重试") }
    }
}

@Composable
private fun WelcomeContent(
    onSuggestion: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val suggestions = remember {
        listOf(
            "帮我在美团点一杯咖啡",
            "帮我制定一个本周学习计划",
            "用简单的语言解释一下 Kotlin 协程",
            "把这段话润色得更简洁专业",
        )
    }
    Column(
        modifier = modifier
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = Icons.Default.ChatBubbleOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(52.dp),
        )
        Text(
            text = "开始新的对话",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.SemiBold,
        )
        Text(
            text = "在下方输入问题，或点击示例填入输入框",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(modifier = Modifier.size(4.dp))
        suggestions.forEach { suggestion ->
            ElevatedCard(
                onClick = { onSuggestion(suggestion) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
            ) {
                Text(
                    text = suggestion,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                )
            }
        }
    }
}

@Composable
private fun SessionTimeline(
    state: SessionUiState,
    onIntent: (SessionIntent) -> Unit,
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()
    val atBottom by remember {
        derivedStateOf {
            val layout = listState.layoutInfo
            val lastVisible = layout.visibleItemsInfo.lastOrNull()
            lastVisible == null || lastVisible.index >= layout.totalItemsCount - 2
        }
    }
    val lastMessage = state.messages.lastOrNull()
    val contentLength = lastMessage?.let {
        it.plainText.length + it.reasoningText.length + it.blocks.size * 64
    } ?: 0
    var pendingScrollMessageId by remember { mutableStateOf<String?>(null) }

    // 发送命令后出现新消息：延时等待布局稳定，再平滑滚动到最底部。
    LaunchedEffect(lastMessage?.id?.value) {
        val messageId = lastMessage?.id?.value ?: return@LaunchedEffect
        pendingScrollMessageId = messageId
        delay(AUTO_SCROLL_DELAY_MS)
        listState.animateScrollToBottom(state.messages.lastIndex)
        pendingScrollMessageId = null
    }

    // 流式输出期间用户仍在底部时保持跟随；不显示「有新内容」提示。
    LaunchedEffect(contentLength) {
        if (lastMessage != null && atBottom && pendingScrollMessageId == null) {
            listState.animateScrollToBottom(state.messages.lastIndex)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp),
    ) {
        items(state.messages, key = { it.id.value }) { message ->
            MessageItem(
                message = message,
                isBusy = state.isBusy,
                onIntent = onIntent,
            )
        }
    }
}

private const val AUTO_SCROLL_DELAY_MS = 200L

/** 先定位到目标项，再补足最后一屏剩余高度，确保停在列表最底部而不是目标项顶部。 */
private suspend fun LazyListState.animateScrollToBottom(itemIndex: Int) {
    if (itemIndex < 0) return
    animateScrollToItem(itemIndex)
    val layout = layoutInfo
    val lastVisible = layout.visibleItemsInfo.lastOrNull { it.index == itemIndex } ?: return
    val overflow = lastVisible.offset + lastVisible.size - layout.viewportEndOffset
    if (overflow > 0) {
        animateScrollBy(overflow.toFloat())
    }
}

@Composable
private fun MessageItem(
    message: MessageUi,
    isBusy: Boolean,
    onIntent: (SessionIntent) -> Unit,
) {
    when (message.role) {
        MessageRole.USER -> UserMessage(message = message, isBusy = isBusy, onIntent = onIntent)
        MessageRole.ASSISTANT, MessageRole.TOOL -> AssistantMessage(
            message = message,
            isBusy = isBusy,
            onIntent = onIntent,
        )
    }
}

@Composable
private fun UserMessage(
    message: MessageUi,
    isBusy: Boolean,
    onIntent: (SessionIntent) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.End,
    ) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = 18.dp,
                bottomEnd = 4.dp,
            ),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            modifier = Modifier.widthIn(max = 340.dp),
        ) {
            SelectionContainer {
                MarkdownText(
                    text = message.plainText,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            MessageActionButton(
                icon = Icons.Default.ContentCopy,
                description = "复制",
                onClick = { onIntent(SessionIntent.CopyMessage(message.id)) },
            )
            if (message.actions.canEdit && !isBusy) {
                MessageActionButton(
                    icon = Icons.Default.Edit,
                    description = "编辑消息",
                    onClick = { onIntent(SessionIntent.BeginEdit(message.id)) },
                )
            }
        }
    }
}

@Composable
private fun AssistantMessage(
    message: MessageUi,
    isBusy: Boolean,
    onIntent: (SessionIntent) -> Unit,
) {
    val isStreaming = message.status == MessageStatus.PENDING || message.status == MessageStatus.STREAMING
    val hasContent = message.plainText.isNotBlank()
    val hasReasoning = message.reasoningText.isNotBlank()
    val hasOperations = message.blocks.isNotEmpty()
    var reasoningExpanded by remember { mutableStateOf(true) }

    Column(modifier = Modifier.fillMaxWidth()) {
        if (hasOperations) {
            OperationBlocks(
                blocks = message.blocks,
                onIntent = onIntent,
            )
            Spacer(modifier = Modifier.height(8.dp))
        }

        if (hasReasoning) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    Row(
                        modifier = Modifier.clickable { reasoningExpanded = !reasoningExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (reasoningExpanded) {
                                Icons.Default.KeyboardArrowUp
                            } else {
                                Icons.Default.KeyboardArrowDown
                            },
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (isStreaming && !hasContent) "正在深度思考…" else "已深度思考",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        if (isStreaming && !hasContent) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.5.dp,
                            )
                        }
                    }
                    if (reasoningExpanded) {
                        Spacer(modifier = Modifier.height(8.dp))
                        SelectionContainer {
                            Text(
                                text = message.reasoningText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                lineHeight = 20.sp,
                            )
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.size(10.dp))
        }

        when {
            isStreaming && !hasContent && !hasReasoning && !hasOperations -> {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(vertical = 6.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                    Text(
                        text = if (message.status == MessageStatus.PENDING) "正在连接模型…" else "正在思考…",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            message.status == MessageStatus.STOPPED && !hasContent && !hasReasoning && !hasOperations -> {
                Text(
                    text = "已停止生成",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp),
                )
            }

            hasContent -> {
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        MarkdownText(
                            text = message.plainText,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                        )
                    }
                }
            }
        }

        if (isStreaming && hasContent) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(12.dp), strokeWidth = 1.5.dp)
                Text(
                    text = "正在生成…",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        if (message.status == MessageStatus.STOPPED && (hasContent || hasReasoning)) {
            Text(
                text = "已停止生成",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 6.dp),
            )
        }

        message.error?.let { error ->
            Spacer(modifier = Modifier.size(8.dp))
            MessageErrorCard(
                error = error,
                retryEnabled = !isBusy,
                onRetry = { onIntent(SessionIntent.RetryGeneration(message.id)) },
                onOpenSettings = { onIntent(SessionIntent.OpenModelSettings()) },
            )
        }

        if (message.status == MessageStatus.COMPLETE || message.status == MessageStatus.STOPPED) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (hasContent) {
                    MessageActionButton(
                        icon = Icons.Default.ContentCopy,
                        description = "复制",
                        onClick = { onIntent(SessionIntent.CopyMessage(message.id)) },
                    )
                    MessageActionButton(
                        icon = Icons.Default.Share,
                        description = "分享",
                        onClick = { onIntent(SessionIntent.ShareMessage(message.id)) },
                    )
                }
                if (message.actions.canRegenerate && !isBusy) {
                    MessageActionButton(
                        icon = Icons.Default.Refresh,
                        description = "重新生成",
                        onClick = { onIntent(SessionIntent.Regenerate(message.id)) },
                    )
                }
            }
        }

        val meta = listOfNotNull(message.modelLabel, message.usageLabel).joinToString(" · ")
        if (meta.isNotBlank()) {
            Text(
                text = meta,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp, bottom = 4.dp),
            )
        }
    }
}

@Composable
private fun MessageErrorCard(
    error: GenerationError,
    retryEnabled: Boolean,
    onRetry: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(
                    imageVector = Icons.Default.ErrorOutline,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = error.userMessage(),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    error.detail?.let { detail ->
                        if (detail.isNotBlank()) {
                            Text(
                                text = detail,
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(top = 2.dp),
                            )
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (error.action == ErrorAction.OPEN_MODEL_SETTINGS || error.action == ErrorAction.SWITCH_MODEL) {
                    TextButton(onClick = onOpenSettings) { Text("打开模型设置") }
                }
                if (error.retryable) {
                    TextButton(onClick = onRetry, enabled = retryEnabled) { Text("重试") }
                }
            }
        }
    }
}

@Composable
private fun MessageActionButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    description: String,
    onClick: () -> Unit,
) {
    IconButton(onClick = onClick, modifier = Modifier.size(38.dp)) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ComposerBar(
    composer: ComposerUi,
    generation: GenerationUi,
    enabled: Boolean,
    onIntent: (SessionIntent) -> Unit,
) {
    val busy = generation as? GenerationUi.Busy
    val keyboardController = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    Surface(
        tonalElevation = 3.dp,
        shadowElevation = 6.dp,
        color = MaterialTheme.colorScheme.surface,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 10.dp),
        ) {
            if (composer.isEditing) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
                ) {
                    Icon(
                        imageVector = Icons.Default.Edit,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = "正在编辑消息，提交后将生成新的分支",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onIntent(SessionIntent.CancelEdit) }) {
                        Text("取消")
                    }
                }
            }
            Row(verticalAlignment = Alignment.Bottom) {
                OutlinedTextField(
                    value = composer.text,
                    onValueChange = { onIntent(SessionIntent.UpdateDraft(it)) },
                    modifier = Modifier.weight(1f),
                    enabled = enabled,
                    placeholder = {
                        Text(if (composer.isEditing) "修改消息内容…" else "输入消息…")
                    },
                    maxLines = 6,
                    shape = RoundedCornerShape(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                if (busy != null) {
                    FilledIconButton(
                        onClick = { onIntent(SessionIntent.Stop(busy.runId)) },
                        enabled = !busy.stopping,
                        modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        if (busy.stopping) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onError,
                            )
                        } else {
                            Icon(Icons.Default.Stop, contentDescription = "停止生成")
                        }
                    }
                } else {
                    FilledIconButton(
                        onClick = {
                            focusManager.clearFocus()
                            keyboardController?.hide()
                            if (composer.isEditing) {
                                onIntent(SessionIntent.SubmitEdit(composer.text))
                            } else {
                                onIntent(SessionIntent.Send(composer.text))
                            }
                        },
                        enabled = composer.canSend,
                        modifier = Modifier.size(48.dp),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "发送")
                    }
                }
            }
            val hint = when {
                busy != null -> if (busy.stopping) "正在停止生成…" else "正在生成回答，可继续编辑草稿"
                !enabled -> "会话加载中…"
                composer.disabledReason == SendDisabledReason.MODEL_NOT_CONFIGURED -> "尚未配置模型，配置后即可发送"
                composer.disabledReason == SendDisabledReason.EMPTY && composer.isEditing -> "修改内容后发送"
                else -> null
            }
            if (hint != null) {
                Text(
                    text = hint,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp, top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun RenameDialog(
    currentTitle: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember(currentTitle) { mutableStateOf(currentTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名会话") },
        text = {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                singleLine = true,
                label = { Text("会话标题") },
                supportingText = { Text("1–80 个字符") },
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(title) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun OperationBlocks(
    blocks: List<MessageBlockUi>,
    onIntent: (SessionIntent) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        blocks.forEach { block ->
            when (block) {
                is MessageBlockUi.TaskCard -> TaskCardView(block.data)
                is MessageBlockUi.OperationStep -> OperationStepView(block.data)
                is MessageBlockUi.Confirmation -> ConfirmationView(block.data, onIntent)
                is MessageBlockUi.Handoff -> HandoffView(block.data, onIntent)
                is MessageBlockUi.Text -> Unit
            }
        }
    }
}

@Composable
private fun TaskCardView(card: ContentBlock.TaskCard) {
    val statusText = when (card.status) {
        com.androidclaw.agent.core.model.TaskCardStatus.RUNNING -> "执行中"
        com.androidclaw.agent.core.model.TaskCardStatus.WAITING_USER -> "等待你"
        com.androidclaw.agent.core.model.TaskCardStatus.COMPLETED -> "已完成"
        com.androidclaw.agent.core.model.TaskCardStatus.PARTIAL -> "部分完成"
        com.androidclaw.agent.core.model.TaskCardStatus.STOPPED -> "已停止"
        com.androidclaw.agent.core.model.TaskCardStatus.FAILED -> "失败"
    }
    ElevatedCard(
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "任务 · $statusText",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.weight(1f),
                )
                if (card.stepCount > 0) {
                    Text(
                        text = "${card.stepCount} 步",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = card.goal, style = MaterialTheme.typography.bodyMedium)
            card.appName?.let { app ->
                Text(
                    text = "应用：$app",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
    }
}

@Composable
private fun OperationStepView(step: ContentBlock.OperationStep) {
    val icon = when (step.status) {
        com.androidclaw.agent.core.model.StepStatus.DONE -> Icons.Default.KeyboardArrowUp
        com.androidclaw.agent.core.model.StepStatus.FAILED -> Icons.Default.ErrorOutline
        else -> Icons.Default.KeyboardArrowDown
    }
    val tint = if (step.status == com.androidclaw.agent.core.model.StepStatus.FAILED) {
        MaterialTheme.colorScheme.error
    } else {
        MaterialTheme.colorScheme.primary
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 4.dp, end = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = step.title, style = MaterialTheme.typography.bodySmall)
            val detail = buildList {
                step.detail?.takeIf { it.isNotBlank() }?.let { add(it) }
                step.layer?.let { add("层级：$it") }
                step.durationMs?.let { add("${it}ms") }
            }.joinToString(" · ")
            if (detail.isNotBlank()) {
                Text(
                    text = detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun ConfirmationView(
    confirmation: ContentBlock.Confirmation,
    onIntent: (SessionIntent) -> Unit,
) {
    val pending = confirmation.status == com.androidclaw.agent.core.model.ConfirmStatus.PENDING
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Text(
                text = "${confirmation.title} · ${confirmation.riskLevel}",
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = confirmation.description, style = MaterialTheme.typography.bodyMedium)
            if (pending) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = {
                        onIntent(SessionIntent.ResolveConfirmation(confirmation.id, false))
                    }) { Text("取消") }
                    TextButton(onClick = {
                        onIntent(SessionIntent.ResolveConfirmation(confirmation.id, true))
                    }) { Text("允许一次") }
                }
            } else {
                Text(
                    text = when (confirmation.status) {
                        com.androidclaw.agent.core.model.ConfirmStatus.APPROVED -> "已允许"
                        com.androidclaw.agent.core.model.ConfirmStatus.TIMEOUT -> "已超时，视为拒绝"
                        else -> "已取消"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
        }
    }
}

@Composable
private fun HandoffView(
    handoff: ContentBlock.Handoff,
    onIntent: (SessionIntent) -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = RoundedCornerShape(14.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.Top) {
                Icon(Icons.Default.KeyboardArrowDown, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(text = handoff.message, style = MaterialTheme.typography.bodySmall)
            }
            if (handoff.action == com.androidclaw.agent.core.model.HandoffAction.OPEN_ACCESSIBILITY_SETTINGS) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = { onIntent(SessionIntent.OpenAccessibilitySettings) }) {
                        Text("去开启无障碍服务")
                    }
                }
            }
        }
    }
}
