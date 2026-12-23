package com.androidclaw.agent.core.engine

import com.androidclaw.agent.core.model.SessionId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch

/**
 * 应用级会话命令队列：按 sessionId 串行执行变更命令，生命周期与页面无关。
 * 页面销毁只取消 UI 状态投影，不会取消已提交的发送/停止/删除等任务。
 */
class SessionCommandExecutor(private val scope: CoroutineScope) {
    private val queues = ConcurrentHashMap<SessionId, Channel<suspend () -> Unit>>()

    fun submit(sessionId: SessionId, command: suspend () -> Unit) {
        val channel = queues.computeIfAbsent(sessionId) { id ->
            val created = Channel<suspend () -> Unit>(Channel.UNLIMITED)
            scope.launch {
                for (queued in created) {
                    try {
                        queued()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (_: Throwable) {
                        // 单条命令失败不能终止该会话的队列；调用方已在命令内部负责回灌错误。
                    }
                }
            }
            created
        }
        channel.trySend(command)
    }
}
