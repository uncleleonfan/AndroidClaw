package com.androidclaw.feature.session.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Unarchive
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationDrawerItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.SessionMode
import com.androidclaw.agent.core.model.SessionStatus
import com.androidclaw.agent.core.port.SessionFilter
import com.androidclaw.feature.session.list.SessionListDialogUi
import com.androidclaw.feature.session.list.SessionListEffect
import com.androidclaw.feature.session.list.SessionListEmpty
import com.androidclaw.feature.session.list.SessionListIntent
import com.androidclaw.feature.session.list.SessionListItemUi
import com.androidclaw.feature.session.list.SessionListUiState
import com.androidclaw.feature.session.SessionListViewModel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SessionDrawerRoute(
    viewModel: SessionListViewModel,
    currentSessionId: SessionId,
    onSessionSelected: (SessionId) -> Unit,
    onNewSession: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLogs: () -> Unit,
    onSessionRemoved: (SessionId) -> Unit,
    onCloseDrawer: () -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is SessionListEffect.ShowSnackbar -> snackbarHostState.showSnackbar(effect.message)
                is SessionListEffect.SessionRemoved -> onSessionRemoved(effect.sessionId)
            }
        }
    }
    SessionDrawerContent(
        state = state,
        snackbarHostState = snackbarHostState,
        onIntent = viewModel::onIntent,
        currentSessionId = currentSessionId,
        onSessionSelected = onSessionSelected,
        onNewSession = onNewSession,
        onOpenSettings = onOpenSettings,
        onOpenLogs = onOpenLogs,
        onCloseDrawer = onCloseDrawer,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionDrawerContent(
    state: SessionListUiState,
    snackbarHostState: SnackbarHostState,
    onIntent: (SessionListIntent) -> Unit,
    currentSessionId: SessionId,
    onSessionSelected: (SessionId) -> Unit,
    onNewSession: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenLogs: () -> Unit,
    onCloseDrawer: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "会话",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onCloseDrawer) {
                    Icon(Icons.Default.Close, contentDescription = "关闭会话列表")
                }
            }
            FilledTonalButton(
                onClick = onNewSession,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
            ) {
                Icon(Icons.Default.Add, contentDescription = null)
                Spacer(modifier = Modifier.width(8.dp))
                Text("新建会话")
            }
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedTextField(
                value = state.query,
                onValueChange = { onIntent(SessionListIntent.QueryChanged(it)) },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                placeholder = { Text("搜索标题或消息") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (state.query.isNotEmpty()) {
                        IconButton(onClick = { onIntent(SessionListIntent.QueryChanged("")) }) {
                            Icon(Icons.Default.Close, contentDescription = "清空搜索")
                        }
                    }
                },
                singleLine = true,
                shape = RoundedCornerShape(16.dp),
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = state.filter == SessionFilter.ALL,
                    onClick = { onIntent(SessionListIntent.FilterChanged(SessionFilter.ALL)) },
                    label = { Text("全部") },
                )
                FilterChip(
                    selected = state.filter == SessionFilter.CHAT,
                    onClick = { onIntent(SessionListIntent.FilterChanged(SessionFilter.CHAT)) },
                    label = { Text("对话") },
                )
                FilterChip(
                    selected = state.filter == SessionFilter.TASK,
                    onClick = { onIntent(SessionListIntent.FilterChanged(SessionFilter.TASK)) },
                    label = { Text("任务") },
                )
                FilterChip(
                    selected = state.filter == SessionFilter.ARCHIVED,
                    onClick = { onIntent(SessionListIntent.FilterChanged(SessionFilter.ARCHIVED)) },
                    label = { Text("已归档") },
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
            ) {
                val error = state.loadError
                when {
                    state.isLoading && state.sessions.isEmpty() -> {
                        CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                    }

                    error != null && state.sessions.isEmpty() -> {
                        SessionListError(
                            message = error.message,
                            onRetry = { onIntent(SessionListIntent.RetryLoad) },
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    state.emptyState != null -> {
                        SessionListEmptyState(
                            empty = state.emptyState,
                            onNewSession = onNewSession,
                            onClearQuery = { onIntent(SessionListIntent.QueryChanged("")) },
                            onShowAll = { onIntent(SessionListIntent.FilterChanged(SessionFilter.ALL)) },
                            modifier = Modifier.align(Alignment.Center),
                        )
                    }

                    else -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(state.sessions, key = { it.id.value }) { item ->
                                SessionListCard(
                                    item = item,
                                    selected = item.id == currentSessionId,
                                    onOpen = { onSessionSelected(item.id) },
                                    onIntent = onIntent,
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
            NavigationDrawerItem(
                label = { Text("操作日志") },
                icon = { Icon(Icons.AutoMirrored.Filled.ReceiptLong, contentDescription = null) },
                selected = false,
                onClick = onOpenLogs,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            NavigationDrawerItem(
                label = { Text("模型设置") },
                icon = { Icon(Icons.Default.Settings, contentDescription = null) },
                selected = false,
                onClick = onOpenSettings,
                modifier = Modifier.padding(horizontal = 8.dp),
            )
            Spacer(modifier = Modifier.height(8.dp))
        }
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }

    when (val dialog = state.dialog) {
        is SessionListDialogUi.Rename -> RenameSessionDialog(
            currentTitle = dialog.currentTitle,
            onConfirm = { onIntent(SessionListIntent.ConfirmRename(dialog.sessionId, it)) },
            onDismiss = { onIntent(SessionListIntent.DismissDialog) },
        )

        is SessionListDialogUi.DeleteConfirm -> AlertDialog(
            onDismissRequest = { onIntent(SessionListIntent.DismissDialog) },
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
                TextButton(onClick = { onIntent(SessionListIntent.ConfirmDelete(dialog.sessionId)) }) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { onIntent(SessionListIntent.DismissDialog) }) {
                    Text("取消")
                }
            },
        )

        is SessionListDialogUi.ArchiveConfirm -> AlertDialog(
            onDismissRequest = { onIntent(SessionListIntent.DismissDialog) },
            title = { Text("归档会话") },
            text = { Text("「${dialog.title}」正在生成回答，归档将先停止生成。归档后可在「已归档」中找到。") },
            confirmButton = {
                TextButton(onClick = { onIntent(SessionListIntent.ConfirmArchive(dialog.sessionId)) }) {
                    Text("归档")
                }
            },
            dismissButton = {
                TextButton(onClick = { onIntent(SessionListIntent.DismissDialog) }) {
                    Text("取消")
                }
            },
        )

        null -> Unit
    }
}

@Composable
private fun SessionListCard(
    item: SessionListItemUi,
    selected: Boolean,
    onOpen: () -> Unit,
    onIntent: (SessionListIntent) -> Unit,
) {
    var menuExpanded by remember { mutableStateOf(false) }
    ElevatedCard(
        onClick = onOpen,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.elevatedCardColors(
            containerColor = if (selected) {
                MaterialTheme.colorScheme.secondaryContainer
            } else {
                MaterialTheme.colorScheme.surface
            },
        ),
    ) {
        Column(modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (item.isPinned) {
                    Icon(
                        imageVector = Icons.Default.PushPin,
                        contentDescription = "已置顶",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }
                Text(
                    text = item.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                SessionStatusBadge(item)
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(40.dp),
                    ) {
                        Icon(Icons.Default.MoreVert, contentDescription = "会话操作")
                    }
                    DropdownMenu(expanded = menuExpanded, onDismissRequest = { menuExpanded = false }) {
                        DropdownMenuItem(
                            text = { Text("重命名") },
                            leadingIcon = { Icon(Icons.Default.Edit, contentDescription = null) },
                            onClick = {
                                menuExpanded = false
                                onIntent(SessionListIntent.RequestRename(item.id))
                            },
                        )
                        if (!item.isArchived) {
                            DropdownMenuItem(
                                text = { Text(if (item.isPinned) "取消置顶" else "置顶") },
                                leadingIcon = { Icon(Icons.Default.PushPin, contentDescription = null) },
                                onClick = {
                                    menuExpanded = false
                                    onIntent(SessionListIntent.TogglePin(item.id))
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (item.isArchived) "取消归档" else "归档") },
                            leadingIcon = {
                                Icon(
                                    if (item.isArchived) Icons.Default.Unarchive else Icons.Default.Archive,
                                    contentDescription = null,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onIntent(SessionListIntent.ToggleArchive(item.id))
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                            leadingIcon = {
                                Icon(Icons.Default.Delete, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                            },
                            onClick = {
                                menuExpanded = false
                                onIntent(SessionListIntent.RequestDelete(item.id))
                            },
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = item.preview,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(end = 8.dp),
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.padding(end = 8.dp),
            ) {
                Text(
                    text = formatRelativeTime(item.lastActivityAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (item.mode == SessionMode.TASK) {
                    Text(
                        text = "任务",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (item.isArchived) {
                    Text(
                        text = "已归档",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SessionStatusBadge(item: SessionListItemUi) {
    val (label, container, content) = when {
        item.status == SessionStatus.RUNNING -> Triple(
            "生成中",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )

        item.status == SessionStatus.FAILED -> Triple(
            "已失败",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )

        else -> return
    }
    Surface(shape = RoundedCornerShape(50), color = container, contentColor = content) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun SessionListEmptyState(
    empty: SessionListEmpty,
    onNewSession: () -> Unit,
    onClearQuery: () -> Unit,
    onShowAll: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = when (empty) {
                SessionListEmpty.NO_MATCH -> Icons.Default.Search
                SessionListEmpty.NO_ARCHIVED -> Icons.Default.Archive
                SessionListEmpty.NO_SESSIONS -> Icons.Default.ChatBubbleOutline
            },
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(48.dp),
        )
        Text(
            text = when (empty) {
                SessionListEmpty.NO_MATCH -> "没有匹配的会话"
                SessionListEmpty.NO_ARCHIVED -> "暂无已归档会话"
                SessionListEmpty.NO_SESSIONS -> "还没有会话"
            },
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = when (empty) {
                SessionListEmpty.NO_MATCH -> "换个关键词或清空搜索条件试试"
                SessionListEmpty.NO_ARCHIVED -> "归档后的会话会出现在这里"
                SessionListEmpty.NO_SESSIONS -> "点击上方「新建会话」，开始与云端模型交流"
            },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        when (empty) {
            SessionListEmpty.NO_MATCH -> Button(onClick = onClearQuery) { Text("清空搜索") }
            SessionListEmpty.NO_ARCHIVED -> Button(onClick = onShowAll) { Text("查看全部会话") }
            SessionListEmpty.NO_SESSIONS -> Button(onClick = onNewSession) { Text("新建对话") }
        }
    }
}

@Composable
private fun SessionListError(
    message: String,
    onRetry: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(
            imageVector = Icons.Default.ErrorOutline,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.error,
            modifier = Modifier.size(40.dp),
        )
        Text(text = "加载失败", style = MaterialTheme.typography.titleMedium)
        Text(
            text = message,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Button(onClick = onRetry) { Text("重试") }
    }
}

@Composable
private fun RenameSessionDialog(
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

fun formatRelativeTime(timestamp: Long, now: Long = System.currentTimeMillis()): String {
    val diff = (now - timestamp).coerceAtLeast(0L)
    val minute = 60_000L
    val hour = 60 * minute
    val day = 24 * hour
    return when {
        diff < minute -> "刚刚"
        diff < hour -> "${diff / minute} 分钟前"
        diff < day -> "${diff / hour} 小时前"
        diff < 2 * day -> "昨天"
        diff < 7 * day -> "${diff / day} 天前"
        else -> SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(timestamp))
    }
}

@Composable
internal fun ListFilterChipLabel(filter: SessionFilter): String = when (filter) {
    SessionFilter.ALL -> "全部"
    SessionFilter.CHAT -> "对话"
    SessionFilter.TASK -> "任务"
    SessionFilter.ARCHIVED -> "已归档"
}
