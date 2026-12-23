package com.androidclaw.agent.core.model

import java.util.UUID
import kotlinx.serialization.Serializable

@Serializable
@JvmInline
value class SessionId(val value: String) {
    override fun toString(): String = value
}

@Serializable
@JvmInline
value class MessageId(val value: String) {
    override fun toString(): String = value
}

@Serializable
@JvmInline
value class RunId(val value: String) {
    override fun toString(): String = value
}

@Serializable
@JvmInline
value class AttachmentId(val value: String) {
    override fun toString(): String = value
}

fun interface IdGenerator {
    fun newId(): String
}

fun interface Clock {
    fun now(): Long
}

object SystemIdGenerator : IdGenerator {
    override fun newId(): String = UUID.randomUUID().toString()
}

object SystemClock : Clock {
    override fun now(): Long = System.currentTimeMillis()
}
