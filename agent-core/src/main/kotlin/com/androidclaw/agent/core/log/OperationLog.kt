package com.androidclaw.agent.core.log

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.logging.Level
import java.util.logging.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 操作日志分类：用于在日志页区分无障碍操作、大模型交互与任务生命周期。 */
enum class OperationLogCategory(val label: String) {
    A11Y("无障碍"),
    MODEL("大模型"),
    TASK("任务"),
    SYSTEM("系统"),
}

enum class OperationLogLevel(val label: String) {
    INFO("信息"),
    SUCCESS("成功"),
    WARN("警告"),
    ERROR("错误"),
}

data class OperationLogEntry(
    val id: Long,
    val timestamp: Long,
    val category: OperationLogCategory,
    val level: OperationLogLevel,
    val title: String,
    val detail: String? = null,
)

/**
 * 应用级操作日志：记录无障碍操作与大模型请求/返回，供应用内日志页与 Logcat 查看。
 * - 仅内存环形缓冲（默认最多保留 [DEFAULT_MAX_ENTRIES] 条），不落库、不参与模型上下文；
 * - 所有文本均做敏感串脱敏与长度截断，避免 API Key 或超长响应污染日志；
 * - 纯 Kotlin 实现，可被 agent-core / providers / execution 共同写入。
 */
object OperationLog {
    const val DEFAULT_MAX_ENTRIES = 600
    private const val MAX_DETAIL_CHARS = 4_000
    private const val MAX_TITLE_CHARS = 160
    private const val TAG = "ClawOperation"

    private val logger: Logger = Logger.getLogger(TAG).apply { level = Level.ALL }
    private val lock = Any()
    private val buffer = ArrayDeque<OperationLogEntry>()
    private var nextId = 0L
    private val _entries = MutableStateFlow<List<OperationLogEntry>>(emptyList())
    val entries: StateFlow<List<OperationLogEntry>> = _entries.asStateFlow()

    private val bearerRegex = Regex("(?i)bearer\\s+[A-Za-z0-9._\\-]+")
    private val keyLikeRegex = Regex("\\b(sk|ark|key)[-_][A-Za-z0-9_\\-]{8,}\\b", RegexOption.IGNORE_CASE)
    private val secretJsonRegex = Regex(
        "\"(api[_-]?key|authorization|token|access[_-]?token)\"\\s*:\\s*\"[^\"]*\"",
        RegexOption.IGNORE_CASE,
    )

    fun a11y(
        title: String,
        detail: String? = null,
        level: OperationLogLevel = OperationLogLevel.INFO,
    ) = log(OperationLogCategory.A11Y, level, title, detail)

    fun model(
        title: String,
        detail: String? = null,
        level: OperationLogLevel = OperationLogLevel.INFO,
    ) = log(OperationLogCategory.MODEL, level, title, detail)

    fun task(
        title: String,
        detail: String? = null,
        level: OperationLogLevel = OperationLogLevel.INFO,
    ) = log(OperationLogCategory.TASK, level, title, detail)

    fun system(
        title: String,
        detail: String? = null,
        level: OperationLogLevel = OperationLogLevel.INFO,
    ) = log(OperationLogCategory.SYSTEM, level, title, detail)

    fun log(
        category: OperationLogCategory,
        level: OperationLogLevel,
        title: String,
        detail: String? = null,
    ) {
        val cleanTitle = sanitizeSingleLine(title).take(MAX_TITLE_CHARS).ifBlank { "（无标题）" }
        val cleanDetail = detail?.let { sanitize(it) }?.takeIf { it.isNotBlank() }
        val entry: OperationLogEntry
        synchronized(lock) {
            nextId += 1
            entry = OperationLogEntry(
                id = nextId,
                timestamp = System.currentTimeMillis(),
                category = category,
                level = level,
                title = cleanTitle,
                detail = cleanDetail,
            )
            buffer.addLast(entry)
            while (buffer.size > DEFAULT_MAX_ENTRIES) buffer.removeFirst()
            _entries.value = buffer.toList()
        }
        emitToPlatformLogger(entry)
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _entries.value = emptyList()
        }
    }

    /** 以当前时间为准的只读快照（按记录先后顺序，旧 → 新）。 */
    fun snapshot(): List<OperationLogEntry> = synchronized(lock) { buffer.toList() }

    /** 导出为可复制文本，便于粘贴给其他工具分析。 */
    fun format(
        entries: List<OperationLogEntry> = snapshot(),
        withDetail: Boolean = true,
    ): String {
        val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())
        return buildString {
            entries.forEachIndexed { index, entry ->
                if (index > 0) appendLine()
                append('[')
                append(timeFormat.format(Date(entry.timestamp)))
                append("] [")
                append(entry.category.label)
                append("][")
                append(entry.level.label)
                append("] ")
                appendLine(entry.title)
                if (withDetail) {
                    entry.detail?.lineSequence()?.forEach { line ->
                        appendLine("  $line")
                    }
                }
            }
        }.trimEnd()
    }

    private fun sanitizeSingleLine(value: String): String =
        value.replace(Regex("\\s+"), " ").trim()
            .replace(bearerRegex, "Bearer ***")
            .replace(keyLikeRegex, "***")

    private fun sanitize(value: String): String {
        val masked = value
            .replace(secretJsonRegex) { match -> "\"${match.groupValues[1]}\":\"***\"" }
            .replace(bearerRegex, "Bearer ***")
            .replace(keyLikeRegex, "***")
            .trim()
        if (masked.length <= MAX_DETAIL_CHARS) return masked
        return masked.take(MAX_DETAIL_CHARS) + "…<截断 ${masked.length - MAX_DETAIL_CHARS} 字>"
    }

    private fun emitToPlatformLogger(entry: OperationLogEntry) {
        val level = when (entry.level) {
            OperationLogLevel.INFO, OperationLogLevel.SUCCESS -> Level.INFO
            OperationLogLevel.WARN -> Level.WARNING
            OperationLogLevel.ERROR -> Level.SEVERE
        }
        if (!logger.isLoggable(level)) return
        val detail = entry.detail?.take(600)?.let { " | $it" }.orEmpty()
        val message = "[$TAG][${entry.category.label}][${entry.level.label}] ${entry.title}$detail"
        when (level) {
            Level.WARNING -> logger.warning(message)
            Level.SEVERE -> logger.severe(message)
            else -> logger.info(message)
        }
    }
}
