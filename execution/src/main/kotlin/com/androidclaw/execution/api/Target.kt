package com.androidclaw.execution.api

sealed interface Target {
    data class ByRef(val ref: String) : Target
    data class ByCoords(val x: Int, val y: Int) : Target
    data class ByViewId(val id: String) : Target
    data class ByText(val text: String, val regex: Boolean = false) : Target
}
