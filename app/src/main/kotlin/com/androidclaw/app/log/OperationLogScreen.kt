package com.androidclaw.app.log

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ReceiptLong
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.androidclaw.agent.core.log.OperationLog
import com.androidclaw.agent.core.log.OperationLogCategory
import com.androidclaw.agent.core.log.OperationLogEntry
import com.androidclaw.agent.core.log.OperationLogLevel
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OperationLogScreen(onBack: () -> Unit) {
    val entries by OperationLog.entries.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var selectedCategoryName by rememberSaveable { mutableStateOf(ALL_CATEGORIES) }

    val filtered = remember(entries, selectedCategoryName) {
        val newestFirst = entries.asReversed()
        if (selectedCategoryName == ALL_CATEGORIES) {
            newestFirst
        } else {
            newestFirst.filter { it.category.name == selectedCategoryName }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                title = { Text("操作日志") },
                actions = {
                    IconButton(
                        onClick = {
                            if (filtered.isEmpty()) {
                                scope.launch { snackbarHostState.showSnackbar("暂无可复制的日志") }
                            } else {
                                clipboard.setText(AnnotatedString(OperationLog.format(filtered.asReversed())))
                                scope.launch { snackbarHostState.showSnackbar("已复制 ${filtered.size} 条日志") }
                            }
                        },
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "复制全部日志")
                    }
                    IconButton(
                        onClick = {
                            OperationLog.clear()
                            scope.launch { snackbarHostState.showSnackbar("已清空操作日志") }
                        },
                    ) {
                        Icon(Icons.Default.DeleteSweep, contentDescription = "清空日志")
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                FilterChip(
                    selected = selectedCategoryName == ALL_CATEGORIES,
                    onClick = { selectedCategoryName = ALL_CATEGORIES },
                    label = { Text("全部 ${entries.size}") },
                )
                OperationLogCategory.entries.forEach { category ->
                    FilterChip(
                        selected = selectedCategoryName == category.name,
                        onClick = { selectedCategoryName = category.name },
                        label = { Text("${category.label} ${entries.count { it.category == category }}") },
                    )
                }
            }

            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .padding(32.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ReceiptLong,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(44.dp),
                        )
                        Text("暂无操作日志", style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "执行设备操作或发送消息后，这里会显示无障碍操作与大模型返回。",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(filtered, key = { it.id }) { entry ->
                        OperationLogEntryCard(entry = entry)
                    }
                }
            }
        }
    }
}

@Composable
private fun OperationLogEntryCard(entry: OperationLogEntry) {
    val timeFormat = remember { SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault()) }
    var expanded by rememberSaveable(entry.id) { mutableStateOf(false) }
    val (badgeContainer, badgeContent) = categoryColors(entry.category)
    val levelColor = levelColor(entry.level)
    val detail = entry.detail
    val canExpand = detail != null && (detail.length > 180 || detail.count { it == '\n' } > 4)

    ElevatedCard(
        onClick = { if (canExpand) expanded = !expanded },
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(50), color = badgeContainer, contentColor = badgeContent) {
                    Text(
                        text = entry.category.label,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp),
                    )
                }
                Spacer(modifier = Modifier.size(8.dp))
                Text(
                    text = entry.level.label,
                    style = MaterialTheme.typography.labelSmall,
                    color = levelColor,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = timeFormat.format(Date(entry.timestamp)),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = entry.title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
            )
            if (detail != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    SelectionContainer {
                        Text(
                            text = detail,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                fontSize = 12.sp,
                                lineHeight = 17.sp,
                            ),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = if (expanded) Int.MAX_VALUE else 6,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                        )
                    }
                }
                if (canExpand) {
                    TextButton(
                        onClick = { expanded = !expanded },
                        modifier = Modifier.align(Alignment.End),
                    ) {
                        Text(if (expanded) "收起详情" else "展开详情")
                    }
                }
            }
        }
    }
}

@Composable
private fun categoryColors(category: OperationLogCategory): Pair<androidx.compose.ui.graphics.Color, androidx.compose.ui.graphics.Color> =
    when (category) {
        OperationLogCategory.A11Y -> MaterialTheme.colorScheme.secondaryContainer to
            MaterialTheme.colorScheme.onSecondaryContainer

        OperationLogCategory.MODEL -> MaterialTheme.colorScheme.tertiaryContainer to
            MaterialTheme.colorScheme.onTertiaryContainer

        OperationLogCategory.TASK -> MaterialTheme.colorScheme.primaryContainer to
            MaterialTheme.colorScheme.onPrimaryContainer

        OperationLogCategory.SYSTEM -> MaterialTheme.colorScheme.surfaceVariant to
            MaterialTheme.colorScheme.onSurfaceVariant
    }

@Composable
private fun levelColor(level: OperationLogLevel): androidx.compose.ui.graphics.Color = when (level) {
    OperationLogLevel.INFO -> MaterialTheme.colorScheme.onSurfaceVariant
    OperationLogLevel.SUCCESS -> MaterialTheme.colorScheme.primary
    OperationLogLevel.WARN -> MaterialTheme.colorScheme.tertiary
    OperationLogLevel.ERROR -> MaterialTheme.colorScheme.error
}

private const val ALL_CATEGORIES = "ALL"
