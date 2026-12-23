package com.androidclaw.core.data.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "sessions",
    indices = [
        Index(value = ["archived_at", "pinned_at", "last_activity_at"]),
        Index(value = ["last_activity_at"]),
    ],
)
data class SessionEntity(
    @PrimaryKey val id: String,
    val title: String,
    @ColumnInfo(name = "title_source") val titleSource: String,
    @ColumnInfo(name = "title_base_message_id") val titleBaseMessageId: String?,
    val mode: String,
    val status: String,
    @ColumnInfo(name = "active_leaf_id") val activeLeafId: String?,
    @ColumnInfo(name = "model_override_json") val modelOverrideJson: String?,
    @ColumnInfo(name = "instruction_override") val instructionOverride: String?,
    @ColumnInfo(name = "memory_enabled") val memoryEnabled: Boolean,
    val incognito: Boolean,
    val locked: Boolean,
    val preview: String,
    @ColumnInfo(name = "pinned_at") val pinnedAt: Long?,
    @ColumnInfo(name = "archived_at") val archivedAt: Long?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "last_activity_at") val lastActivityAt: Long,
)

@Entity(
    tableName = "messages",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["session_id"],
            onDelete = ForeignKey.CASCADE,
        ),
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["parent_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["session_id", "parent_id"]),
        Index(value = ["parent_id"]),
        Index(value = ["session_id", "created_at"]),
    ],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "parent_id") val parentId: String?,
    val role: String,
    val status: String,
    @ColumnInfo(name = "content_json") val contentJson: String,
    @ColumnInfo(name = "plain_text") val plainText: String,
    @ColumnInfo(name = "context_meta_json") val contextMetaJson: String?,
    @ColumnInfo(name = "model_snapshot_json") val modelSnapshotJson: String?,
    @ColumnInfo(name = "usage_json") val usageJson: String?,
    @ColumnInfo(name = "error_json") val errorJson: String?,
    @ColumnInfo(name = "current_run_id") val currentRunId: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "finished_at") val finishedAt: Long?,
)

@Entity(
    tableName = "generation_runs",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["session_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["assistant_message_id", "attempt_no"], unique = true),
        Index(value = ["status"]),
        Index(value = ["active_slot"], unique = true),
        Index(value = ["session_id"]),
    ],
)
data class GenerationRunEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "assistant_message_id") val assistantMessageId: String,
    @ColumnInfo(name = "request_message_id") val requestMessageId: String,
    @ColumnInfo(name = "attempt_no") val attemptNo: Int,
    @ColumnInfo(name = "model_id") val modelId: String,
    @ColumnInfo(name = "model_display_name") val modelDisplayName: String?,
    val status: String,
    @ColumnInfo(name = "owner_instance_id") val ownerInstanceId: String,
    @ColumnInfo(name = "active_slot") val activeSlot: String?,
    @ColumnInfo(name = "cancel_requested_at") val cancelRequestedAt: Long?,
    @ColumnInfo(name = "finish_reason") val finishReason: String?,
    @ColumnInfo(name = "error_json") val errorJson: String?,
    @ColumnInfo(name = "content_text") val contentText: String?,
    @ColumnInfo(name = "last_checkpoint_seq") val lastCheckpointSeq: Long,
    @ColumnInfo(name = "prompt_tokens") val promptTokens: Int?,
    @ColumnInfo(name = "completion_tokens") val completionTokens: Int?,
    @ColumnInfo(name = "cached_tokens") val cachedTokens: Int?,
    @ColumnInfo(name = "started_at") val startedAt: Long,
    @ColumnInfo(name = "first_token_at") val firstTokenAt: Long?,
    @ColumnInfo(name = "finished_at") val finishedAt: Long?,
)

@Entity(tableName = "session_drafts")
data class SessionDraftEntity(
    @PrimaryKey @ColumnInfo(name = "session_id") val sessionId: String,
    val text: String,
    @ColumnInfo(name = "attachment_ids_json") val attachmentIdsJson: String,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)

@Entity(
    tableName = "session_summaries",
    foreignKeys = [
        ForeignKey(
            entity = SessionEntity::class,
            parentColumns = ["id"],
            childColumns = ["session_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class RollingSummaryEntity(
    @PrimaryKey @ColumnInfo(name = "session_id") val sessionId: String,
    @ColumnInfo(name = "covered_to_message_id") val coveredToMessageId: String,
    @ColumnInfo(name = "summary_text") val summaryText: String,
    @ColumnInfo(name = "token_count") val tokenCount: Int,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
)
