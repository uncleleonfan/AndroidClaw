package com.androidclaw.execution.api

import com.androidclaw.agent.core.model.Clock
import com.androidclaw.execution.core.ActionProvider
import com.androidclaw.execution.core.ExecutionLoop
import com.androidclaw.execution.core.LoopDetector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ExecutionState { IDLE, RUNNING, PAUSED, SUCCESS, FAILED, CANCELLED }

data class ExecutionStatus(
    val state: ExecutionState = ExecutionState.IDLE,
    val runId: String? = null,
    val stepIndex: Int = 0,
    val totalSteps: Int = 0,
    val message: String = "",
)

/** 对外唯一入口：启动、暂停、继续、急停，并暴露执行状态。 */
class DeviceExecutionEngine(
    private val bridgeProvider: DeviceBridgeProvider,
    private val actionProvider: ActionProvider,
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val loopDetector: LoopDetector = LoopDetector(),
) {
    private val _state = MutableStateFlow(ExecutionStatus())
    val state: StateFlow<ExecutionStatus> = _state.asStateFlow()

    private var job: Job? = null

    @Volatile
    private var pauseGate: CompletableDeferred<Unit>? = null

    fun start(goal: String, targetPackage: String): String? {
        if (job?.isActive == true) return null
        val bridge = bridgeProvider.current()
        if (bridge == null || !bridge.isReady()) {
            _state.value = ExecutionStatus(
                state = ExecutionState.FAILED,
                message = "无障碍服务未就绪，请先在系统设置中开启",
            )
            return null
        }

        val runId = "exec-${clock.now()}-${java.util.UUID.randomUUID().toString().take(8)}"
        pauseGate = null
        _state.value = ExecutionStatus(state = ExecutionState.RUNNING, runId = runId, message = "准备执行")

        job = scope.launch {
            val loop = ExecutionLoop(
                bridge = bridge,
                actionProvider = actionProvider,
                loopDetector = loopDetector,
                clock = clock,
                onStatus = { status -> _state.value = status.copy(runId = runId) },
                awaitResume = { pauseGate?.await() },
            )
            try {
                val result = loop.run(goal, targetPackage)
                _state.value = _state.value.copy(
                    state = if (result.success) ExecutionState.SUCCESS else ExecutionState.FAILED,
                    message = result.message,
                )
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    _state.value = _state.value.copy(state = ExecutionState.CANCELLED, message = "已停止")
                }
                throw ce
            } catch (t: Throwable) {
                _state.value = _state.value.copy(
                    state = ExecutionState.FAILED,
                    message = t.message ?: "执行异常",
                )
            }
        }
        return runId
    }

    fun pause() {
        if (_state.value.state != ExecutionState.RUNNING) return
        if (pauseGate == null) pauseGate = CompletableDeferred<Unit>()
        _state.value = _state.value.copy(state = ExecutionState.PAUSED, message = "已暂停")
    }

    fun resume() {
        pauseGate?.complete(Unit)
        pauseGate = null
        if (_state.value.state == ExecutionState.PAUSED) {
            _state.value = _state.value.copy(state = ExecutionState.RUNNING, message = "")
        }
    }

    fun cancel() {
        pauseGate?.complete(Unit)
        pauseGate = null
        job?.cancel()
        job = null
        _state.value = _state.value.copy(state = ExecutionState.CANCELLED, message = "已停止")
    }
}
