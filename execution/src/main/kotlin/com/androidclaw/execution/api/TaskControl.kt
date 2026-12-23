package com.androidclaw.execution.api

/** 悬浮球/通知栏急停的统一入口，由应用级会话运行时提供实现。 */
interface TaskControl {
    fun cancel()
    fun isActive(): Boolean
    fun statusText(): String = ""
    fun stepIndex(): Int = 0
}
