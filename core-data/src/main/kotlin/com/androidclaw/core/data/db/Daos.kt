package com.androidclaw.core.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface SessionDao {
    @Query(
        """
        SELECT * FROM sessions s
        WHERE CASE :filter
            WHEN 'ARCHIVED' THEN s.archived_at IS NOT NULL
            WHEN 'CHAT' THEN s.archived_at IS NULL AND s.mode = 'CHAT'
            WHEN 'TASK' THEN s.archived_at IS NULL AND s.mode = 'TASK'
            ELSE s.archived_at IS NULL
        END
        AND (
            :pattern = ''
            OR s.title LIKE :pattern ESCAPE '!'
            OR EXISTS (
                SELECT 1 FROM messages m
                WHERE m.session_id = s.id AND m.plain_text LIKE :pattern ESCAPE '!'
            )
        )
        ORDER BY (s.pinned_at IS NULL) ASC, s.pinned_at DESC, s.last_activity_at DESC
        """,
    )
    fun observeSessions(filter: String, pattern: String): Flow<List<SessionEntity>>

    @Query("SELECT * FROM sessions WHERE id = :id LIMIT 1")
    fun observeSession(id: String): Flow<SessionEntity?>

    @Query("SELECT * FROM sessions WHERE id = :id LIMIT 1")
    suspend fun getSession(id: String): SessionEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(session: SessionEntity)

    @Update
    suspend fun update(session: SessionEntity)

    @Query("DELETE FROM sessions WHERE id = :id")
    suspend fun delete(id: String): Int

    @Query("UPDATE sessions SET title = :title, title_source = 'MANUAL', updated_at = :now WHERE id = :id")
    suspend fun rename(id: String, title: String, now: Long): Int

    @Query("UPDATE sessions SET pinned_at = :pinnedAt, updated_at = :now WHERE id = :id")
    suspend fun setPinned(id: String, pinnedAt: Long?, now: Long): Int

    @Query("UPDATE sessions SET archived_at = :archivedAt, updated_at = :now WHERE id = :id")
    suspend fun setArchived(id: String, archivedAt: Long?, now: Long): Int

    @Query("UPDATE sessions SET model_override_json = :json, updated_at = :now WHERE id = :id")
    suspend fun setModelOverride(id: String, json: String?, now: Long): Int

    @Query(
        """
        UPDATE sessions
        SET title = :title, title_base_message_id = :baseMessageId, updated_at = :now
        WHERE id = :id AND title_source = 'AUTO'
        """,
    )
    suspend fun updateAutoTitle(id: String, title: String, baseMessageId: String, now: Long): Int
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE id = :id LIMIT 1")
    suspend fun getMessage(id: String): MessageEntity?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(message: MessageEntity)

    @Update
    suspend fun update(message: MessageEntity)

    @Query(
        """
        WITH RECURSIVE path(id, parent_id, depth) AS (
            SELECT id, parent_id, 0 FROM messages WHERE id = :leafId AND session_id = :sessionId
            UNION ALL
            SELECT m.id, m.parent_id, p.depth + 1
            FROM messages m
            JOIN path p ON m.id = p.parent_id
            WHERE m.session_id = :sessionId AND p.depth < 10000
        )
        SELECT m.* FROM path p
        JOIN messages m ON m.id = p.id
        ORDER BY p.depth DESC
        """,
    )
    suspend fun activePath(sessionId: String, leafId: String): List<MessageEntity>

    @Query(
        """
        UPDATE messages SET status = 'STREAMING', updated_at = :now
        WHERE id = :id AND current_run_id = :runId AND status = 'PENDING'
        """,
    )
    suspend fun markStreaming(id: String, runId: String, now: Long): Int

    @Query(
        """
        UPDATE messages
        SET status = 'STREAMING', content_json = :contentJson, plain_text = :plainText, updated_at = :now
        WHERE id = :id AND current_run_id = :runId
        """,
    )
    suspend fun checkpoint(id: String, runId: String, contentJson: String, plainText: String, now: Long): Int

    @Query(
        """
        UPDATE messages
        SET status = :status, content_json = :contentJson, plain_text = :plainText,
            error_json = :errorJson, usage_json = :usageJson,
            finished_at = :now, updated_at = :now
        WHERE id = :id AND current_run_id = :runId
        """,
    )
    suspend fun finalize(
        id: String,
        runId: String,
        status: String,
        contentJson: String,
        plainText: String,
        errorJson: String?,
        usageJson: String?,
        now: Long,
    ): Int

    @Query(
        """
        UPDATE messages
        SET status = 'PENDING', content_json = :emptyContentJson, plain_text = '',
            error_json = NULL, usage_json = NULL, model_snapshot_json = :modelSnapshotJson,
            current_run_id = :runId, updated_at = :now, finished_at = NULL
        WHERE id = :id
        """,
    )
    suspend fun resetForRetry(
        id: String,
        runId: String,
        emptyContentJson: String,
        modelSnapshotJson: String?,
        now: Long,
    ): Int
}

@Dao
interface GenerationRunDao {
    @Query(
        """
        SELECT * FROM generation_runs
        WHERE session_id = :sessionId AND status IN ('QUEUED','CONNECTING','STREAMING')
        LIMIT 1
        """,
    )
    suspend fun getActiveRun(sessionId: String): GenerationRunEntity?

    @Query("SELECT * FROM generation_runs WHERE id = :id LIMIT 1")
    suspend fun getRun(id: String): GenerationRunEntity?

    @Query("SELECT COUNT(*) FROM generation_runs WHERE assistant_message_id = :assistantMessageId")
    suspend fun getAttemptCount(assistantMessageId: String): Int

    @Query("SELECT COALESCE(MAX(attempt_no), 0) FROM generation_runs WHERE assistant_message_id = :assistantMessageId")
    suspend fun maxAttemptNo(assistantMessageId: String): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(run: GenerationRunEntity)

    @Query(
        """
        UPDATE generation_runs SET status = 'CONNECTING'
        WHERE id = :id AND status IN ('QUEUED','CONNECTING','STREAMING')
        """,
    )
    suspend fun markConnecting(id: String): Int

    @Query(
        """
        UPDATE generation_runs
        SET status = 'STREAMING', first_token_at = COALESCE(first_token_at, :firstTokenAt)
        WHERE id = :id AND status IN ('QUEUED','CONNECTING','STREAMING')
        """,
    )
    suspend fun markStreaming(id: String, firstTokenAt: Long): Int

    @Query(
        """
        UPDATE generation_runs SET last_checkpoint_seq = :seq
        WHERE id = :id AND assistant_message_id = :assistantMessageId
          AND status IN ('QUEUED','CONNECTING','STREAMING')
        """,
    )
    suspend fun updateCheckpointSeq(id: String, assistantMessageId: String, seq: Long): Int

    @Query(
        """
        UPDATE generation_runs
        SET cancel_requested_at = COALESCE(cancel_requested_at, :now)
        WHERE id = :id AND status IN ('QUEUED','CONNECTING','STREAMING')
        """,
    )
    suspend fun markCancelRequested(id: String, now: Long): Int

    @Query(
        """
        UPDATE generation_runs
        SET status = :status, active_slot = NULL, finish_reason = :finishReason,
            error_json = :errorJson, content_text = :contentText,
            prompt_tokens = :promptTokens, completion_tokens = :completionTokens,
            cached_tokens = :cachedTokens, finished_at = :now
        WHERE id = :id AND status IN ('QUEUED','CONNECTING','STREAMING')
        """,
    )
    suspend fun finalize(
        id: String,
        status: String,
        finishReason: String?,
        errorJson: String?,
        contentText: String?,
        promptTokens: Int?,
        completionTokens: Int?,
        cachedTokens: Int?,
        now: Long,
    ): Int

    @Query("UPDATE generation_runs SET content_text = :contentText WHERE id = :id")
    suspend fun updateContentText(id: String, contentText: String?): Int

    @Query(
        """
        SELECT * FROM generation_runs
        WHERE status IN ('QUEUED','CONNECTING','STREAMING') AND owner_instance_id != :currentInstanceId
        """,
    )
    suspend fun activeRunsNotOwnedBy(currentInstanceId: String): List<GenerationRunEntity>

    @Query(
        """
        UPDATE generation_runs
        SET status = :status, active_slot = NULL, error_json = :errorJson, finished_at = :now
        WHERE id = :id AND status IN ('QUEUED','CONNECTING','STREAMING')
        """,
    )
    suspend fun markRecovered(id: String, status: String, errorJson: String?, now: Long): Int
}

@Dao
interface SessionDraftDao {
    @Query("SELECT * FROM session_drafts WHERE session_id = :sessionId LIMIT 1")
    suspend fun getDraft(sessionId: String): SessionDraftEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(draft: SessionDraftEntity)

    @Query("DELETE FROM session_drafts WHERE session_id = :sessionId")
    suspend fun delete(sessionId: String)
}

@Dao
interface RollingSummaryDao {
    @Query("SELECT * FROM session_summaries WHERE session_id = :sessionId LIMIT 1")
    suspend fun getSummary(sessionId: String): RollingSummaryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(summary: RollingSummaryEntity)
}
