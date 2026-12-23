package com.androidclaw.execution.api

/** 分层执行引擎的层级标识；首期仅实现无障碍树层，其余为预留扩展位。 */
enum class ExecutionLayer {
    STRUCTURED,
    TREE,
    VISION,
}
