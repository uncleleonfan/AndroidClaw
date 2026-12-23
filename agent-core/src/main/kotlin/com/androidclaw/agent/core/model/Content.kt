package com.androidclaw.agent.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface ContentBlock {
    @Serializable
    @SerialName("text")
    data class Text(val text: String) : ContentBlock

    @Serializable
    @SerialName("image")
    data class Image(
        val attachmentId: AttachmentId,
        val alt: String? = null,
        val ocrText: String? = null,
    ) : ContentBlock

    /** 模型返回的推理/思考内容：可展示，但不进入 plainText，因此不会回传给模型或进入搜索索引。 */
    @Serializable
    @SerialName("reasoning")
    data class Reasoning(val text: String) : ContentBlock
}

@Serializable
data class MessageContent(
    val schemaVersion: Int = 1,
    val blocks: List<ContentBlock> = emptyList(),
) {
    fun toPlainText(): String = blocks
        .filterIsInstance<ContentBlock.Text>()
        .joinToString("\n") { it.text }

    fun reasoningText(): String = blocks
        .filterIsInstance<ContentBlock.Reasoning>()
        .joinToString("\n") { it.text }

    companion object {
        fun text(value: String): MessageContent = MessageContent(blocks = listOf(ContentBlock.Text(value)))
        val Empty: MessageContent = MessageContent()
    }
}
