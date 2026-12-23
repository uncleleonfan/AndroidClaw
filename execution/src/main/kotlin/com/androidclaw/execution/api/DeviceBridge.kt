package com.androidclaw.execution.api

/** 设备感知与执行的抽象，由无障碍服务实现；循环逻辑只依赖此接口，便于 JVM 单测。 */
interface DeviceBridge {
    fun isReady(): Boolean
    fun currentPackage(): String?
    suspend fun snapshot(): ScreenSnapshot
    suspend fun execute(action: UiAction): ActionResult
    suspend fun awaitChange(timeoutMs: Long): Boolean
}

fun interface DeviceBridgeProvider {
    fun current(): DeviceBridge?
}
