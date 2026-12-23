package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.SessionId

enum class ControlCommand { STOP, PAUSE, RESUME, TAKE_OVER }

enum class IntentKind { CHAT, APP_TASK, CONTROL, RESUME_SUSPENDED }

sealed interface RoutedIntent {
    data class Chat(val text: String) : RoutedIntent
    data class AppTask(val goal: String, val utterance: String, val appHint: String? = null) : RoutedIntent
    data class Control(val command: ControlCommand) : RoutedIntent
    data class ResumeSuspended(val text: String) : RoutedIntent
}

data class ActiveRunView(
    val sessionId: SessionId,
    val awaitingUser: Boolean = false,
    val isDeviceTask: Boolean = false,
)

/**
 * 对话意图路由（纯本地规则，零额外模型往返；支持中英文）。
 * 分流顺序：控制命令 → 挂起任务续接 → 设备操作任务 → 普通聊天。
 */
class IntentRouter(
    private val knownAppNames: List<String> = emptyList(),
) {
    fun parseControl(utterance: String): ControlCommand? {
        val normalized = utterance.trim().trimEnd('。', '！', '!', '，', ',', '.', ' ')
            .lowercase()
        return when (normalized) {
            "停", "停止", "别动", "不要了", "停止执行", "停一下", "取消", "取消任务", "算了",
            "stop", "cancel", "abort", "halt", "nevermind" -> ControlCommand.STOP
            "暂停", "先暂停", "pause", "hold" -> ControlCommand.PAUSE
            "继续", "接着来", "继续执行", "continue", "resume", "go on", "keep going" -> ControlCommand.RESUME
            "我来操作", "我自己来", "接管", "我来", "take over", "let me do it", "i'll do it" -> ControlCommand.TAKE_OVER
            else -> null
        }
    }

    suspend fun route(
        utterance: String,
        activeRun: ActiveRunView?,
        recentContext: List<String> = emptyList(),
    ): RoutedIntent {
        val text = utterance.trim()
        if (activeRun != null && (activeRun.isDeviceTask || activeRun.awaitingUser)) {
            // 仅设备任务活跃/挂起时，短控制命令才作为控制指令；普通聊天里的「继续」仍是聊天。
            // 挂起态下「继续」表示续接被挂起的任务，而不是 RESUME 控制信号。
            val control = parseControl(text)
            if (control != null && !(activeRun.awaitingUser && control == ControlCommand.RESUME)) {
                return RoutedIntent.Control(control)
            }
            if (activeRun.awaitingUser) {
                return RoutedIntent.ResumeSuspended(text)
            }
            return RoutedIntent.Control(ControlCommand.STOP)
        }
        val matchedApp = findAppHint(text)
        if (isActionIntent(text, matchedApp)) {
            return RoutedIntent.AppTask(goal = text, utterance = text, appHint = matchedApp)
        }
        return RoutedIntent.Chat(text)
    }

    private fun findAppHint(text: String): String? =
        knownAppNames.firstOrNull { name ->
            if (name.isBlank()) return@firstOrNull false
            if (isAscii(name)) {
                val regex = Regex("(?<![a-z0-9])${Regex.escape(name.lowercase())}(?![a-z0-9])", RegexOption.IGNORE_CASE)
                regex.containsMatchIn(text)
            } else {
                text.contains(name, ignoreCase = true)
            }
        }

    private fun isActionIntent(text: String, appHint: String?): Boolean {
        if (isQuestion(text)) return false
        if (appHint != null && (ACTION_VERBS.any { text.contains(it) } || hasEnglishVerb(text))) return true
        return STRONG_ACTION_PATTERNS.any { regex -> regex.containsMatchIn(text) } || hasEnglishVerb(text)
    }

    private fun hasEnglishVerb(text: String): Boolean =
        ENGLISH_ACTION_VERBS.any { regex -> regex.containsMatchIn(text) }

    private fun isQuestion(text: String): Boolean =
        QUESTION_MARKERS.any { text.contains(it) } &&
            !STRONG_ACTION_PATTERNS.any { it.containsMatchIn(text) } &&
            !hasEnglishVerb(text)

    private fun isAscii(value: String): Boolean =
        value.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }

    private companion object {
        val ACTION_VERBS = listOf(
            "打开", "启动", "帮我在", "帮我点", "点一杯", "点个", "点份", "下个单", "下单",
            "搜索", "搜一下", "搜一搜", "查一下", "买", "订", "加入购物车", "加购", "发消息",
            "发微信", "发送", "分享", "评论", "点赞", "关注", "播放", "设置", "关闭",
            "去", "用", "给我", "帮我",
        )
        val ENGLISH_ACTION_VERBS = listOf(
            Regex("\\b(open|launch|start|set|create|add|search|find|send|call|order|book|buy|play|share|post|comment|like|follow|turn\\s+on|turn\\s+off|go\\s+to|take|make|schedule)\\b", RegexOption.IGNORE_CASE),
        )
        val STRONG_ACTION_PATTERNS = listOf(
            Regex("帮我在.+?(点|买|订|搜|查|发|下|加|打开|启动)"),
            Regex("(打开|启动|点一杯|点个|点份|加入购物车|加购|下单|发微信|发消息|搜索一下|搜一下).+"),
            Regex("在(美团|微信|抖音|小红书|淘宝|支付宝|京东|饿了么|瑞幸|星巴克).+?(点|买|订|搜|发|下|加)"),
        )
        val QUESTION_MARKERS = listOf("?", "？", "吗", "什么", "怎么", "为什么", "介绍", "了解一下", "是不是", "能不能")
    }
}
