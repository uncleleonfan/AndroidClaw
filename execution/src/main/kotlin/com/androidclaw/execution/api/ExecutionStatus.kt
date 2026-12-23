package com.androidclaw.execution.api

enum class ExecutionState { IDLE, RUNNING, PAUSED, SUCCESS, FAILED, CANCELLED }

data class ExecutionStatus(
    val state: ExecutionState = ExecutionState.IDLE,
    val runId: String? = null,
    val stepIndex: Int = 0,
    val totalSteps: Int = 0,
    val message: String = "",
)
