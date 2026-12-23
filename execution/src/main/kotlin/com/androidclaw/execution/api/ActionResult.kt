package com.androidclaw.execution.api

data class ActionResult(
    val success: Boolean,
    val layer: ExecutionLayer,
    val evidence: String?,
    val snapshot: ScreenSnapshot?,
    val durationMs: Long,
) {
    companion object {
        fun failure(reason: String, durationMs: Long = 0): ActionResult = ActionResult(
            success = false,
            layer = ExecutionLayer.TREE,
            evidence = reason,
            snapshot = null,
            durationMs = durationMs,
        )
    }
}
