package com.androidclaw.core.data

import android.content.Context
import androidx.room.Room
import com.androidclaw.agent.core.model.AttachmentId
import com.androidclaw.agent.core.model.ContentBlock
import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.GenerationError
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.MessageContent
import com.androidclaw.agent.core.model.MessageId
import com.androidclaw.agent.core.model.MessageStatus
import com.androidclaw.agent.core.model.ModelConfigForm
import com.androidclaw.agent.core.model.ModelProviderKind
import com.androidclaw.agent.core.model.ModelRef
import com.androidclaw.agent.core.model.ModelSnapshot
import com.androidclaw.agent.core.model.RollingSummary
import com.androidclaw.agent.core.model.RunId
import com.androidclaw.agent.core.model.RunStatus
import com.androidclaw.agent.core.model.SessionId
import com.androidclaw.agent.core.model.SessionStatus
import com.androidclaw.agent.core.model.TitleSource
import com.androidclaw.agent.core.model.TokenUsage
import com.androidclaw.agent.core.port.EditResendCommit
import com.androidclaw.agent.core.port.FinalizeRunCommand
import com.androidclaw.agent.core.port.RegenerateCommit
import com.androidclaw.agent.core.port.RetryCommit
import com.androidclaw.agent.core.port.SendCommit
import com.androidclaw.agent.core.port.SessionFilter
import com.androidclaw.core.data.db.ClawDatabase
import com.androidclaw.core.data.repository.RoomSessionRepository
import com.androidclaw.core.data.repository.SharedPrefsModelConfigStore
import com.androidclaw.core.data.security.SecureStore
import java.util.Base64
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomSessionRepositoryTest {
    private lateinit var db: ClawDatabase
    private lateinit var repo: RoomSessionRepository

    private val model = ModelSnapshot(
        modelId = "deepseek-chat",
        displayName = "DeepSeek",
    )

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), ClawDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repo = RoomSessionRepository(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    private fun sendCommit(
        sessionId: String,
        userId: String,
        assistantId: String,
        runId: String,
        text: String,
        now: Long,
        owner: String = "inst-1",
        titleDraft: String = text.take(24),
        modelRef: ModelRef? = null,
    ): SendCommit = SendCommit(
        sessionId = SessionId(sessionId),
        userMessageId = MessageId(userId),
        assistantMessageId = MessageId(assistantId),
        runId = RunId(runId),
        text = text,
        titleDraft = titleDraft,
        modelRef = modelRef,
        model = model,
        ownerInstanceId = owner,
        now = now,
    )

    private fun finalizeCommand(
        runId: String,
        sessionId: String,
        assistantId: String,
        status: RunStatus,
        text: String,
        now: Long,
        finishReason: FinishReason? = FinishReason.STOP,
        error: GenerationError? = null,
        usage: TokenUsage? = null,
    ): FinalizeRunCommand = FinalizeRunCommand(
        runId = RunId(runId),
        sessionId = SessionId(sessionId),
        assistantMessageId = MessageId(assistantId),
        status = status,
        content = if (text.isEmpty()) MessageContent.Empty else MessageContent.text(text),
        plainText = text,
        finishReason = finishReason,
        usage = usage,
        error = error,
        now = now,
    )

    @Test
    fun send_stream_finalize_persists_consistent_state() = runTest {
        val commit = sendCommit("s1", "u1", "a1", "r1", "你好，请介绍一下自己", 100)
        assertTrue(repo.commitSend(commit))

        val snapshot = repo.loadSnapshot(SessionId("s1"))!!
        assertEquals(SessionStatus.RUNNING, snapshot.session.status)
        assertEquals("你好，请介绍一下自己", snapshot.session.title)
        assertEquals(TitleSource.AUTO, snapshot.session.titleSource)
        assertEquals("u1", snapshot.session.titleBaseMessageId?.value)
        assertEquals(listOf("u1", "a1"), snapshot.messages.map { it.id.value })
        assertEquals(MessageStatus.COMPLETE, snapshot.messages[0].status)
        assertEquals(MessageStatus.PENDING, snapshot.messages[1].status)
        assertEquals("u1", snapshot.messages[1].parentId?.value)
        assertEquals(model, snapshot.messages[1].modelSnapshot)
        assertNotNull(repo.getActiveRun(SessionId("s1")))
        assertNull(repo.getDraft(SessionId("s1")))

        assertTrue(repo.markRunConnecting(RunId("r1"), 101))
        assertTrue(repo.markRunStreaming(RunId("r1"), 102))
        assertEquals(RunStatus.STREAMING, repo.getRun(RunId("r1"))!!.status)
        assertEquals(MessageStatus.STREAMING, repo.getMessage(MessageId("a1"))!!.status)

        assertTrue(repo.checkpoint(RunId("r1"), MessageId("a1"), MessageContent.text("你"), "你", 1, 103))
        assertEquals("你", repo.getMessage(MessageId("a1"))!!.plainText)
        assertEquals(1L, repo.getRun(RunId("r1"))!!.lastCheckpointSeq)

        val usage = TokenUsage(promptTokens = 20, completionTokens = 8, cachedTokens = 0)
        assertTrue(
            repo.finalizeRun(
                finalizeCommand("r1", "s1", "a1", RunStatus.COMPLETED, "你好，世界", 110, usage = usage),
            ),
        )
        assertNull(repo.getActiveRun(SessionId("s1")))
        val run = repo.getRun(RunId("r1"))!!
        assertEquals(RunStatus.COMPLETED, run.status)
        assertEquals("你好，世界", run.contentText)
        assertEquals(usage, run.usage)
        assertEquals(FinishReason.STOP, run.finishReason)
        assertEquals(110L, run.finishedAt)

        val assistant = repo.getMessage(MessageId("a1"))!!
        assertEquals(MessageStatus.COMPLETE, assistant.status)
        assertEquals("你好，世界", assistant.plainText)
        assertEquals("你好，世界", assistant.content.toPlainText())
        assertEquals(usage, assistant.usage)
        assertEquals(110L, assistant.finishedAt)

        val session = repo.getSession(SessionId("s1"))!!
        assertEquals(SessionStatus.IDLE, session.status)
        assertEquals("你好，世界", session.preview)

        assertTrue(repo.commitSend(sendCommit("s1", "u2", "a2", "r2", "继续", 120)))
        val path = repo.getActivePath(SessionId("s1"))
        assertEquals(listOf("u1", "a1", "u2", "a2"), path.map { it.id.value })
        assertEquals("a1", path[2].parentId?.value)
        assertEquals(listOf("u1", "a1", "u2", "a2"), repo.loadSnapshot(SessionId("s1"))!!.messages.map { it.id.value })
    }

    @Test
    fun reasoning_block_round_trips_through_checkpoint_and_finalize() = runTest {
        assertTrue(repo.commitSend(sendCommit("s1", "u1", "a1", "r1", "问题", 100)))
        assertTrue(repo.markRunConnecting(RunId("r1"), 101))
        assertTrue(repo.markRunStreaming(RunId("r1"), 102))

        val content = MessageContent(
            blocks = listOf(
                ContentBlock.Reasoning("先分析问题"),
                ContentBlock.Text("答案"),
            ),
        )
        assertTrue(repo.checkpoint(RunId("r1"), MessageId("a1"), content, "答案", 1, 103))
        val checkpointed = repo.getMessage(MessageId("a1"))!!
        assertEquals("先分析问题", checkpointed.content.reasoningText())
        assertEquals("答案", checkpointed.plainText)

        assertTrue(
            repo.finalizeRun(
                finalizeCommand("r1", "s1", "a1", RunStatus.COMPLETED, "答案", 110).copy(content = content),
            ),
        )
        val finalized = repo.loadSnapshot(SessionId("s1"))!!.messages.last()
        assertEquals("先分析问题", finalized.content.reasoningText())
        assertEquals("答案", finalized.content.toPlainText())
        assertEquals("答案", finalized.plainText)
    }

    @Test
    fun only_one_active_run_per_session_and_failed_commit_leaves_no_orphans() = runTest {
        assertTrue(repo.commitSend(sendCommit("s1", "u1", "a1", "r1", "第一条", 100)))
        assertFalse(repo.commitSend(sendCommit("s1", "u2", "a2", "r2", "第二条", 101)))
        assertNull(repo.getMessage(MessageId("u2")))
        assertNull(repo.getMessage(MessageId("a2")))
        assertNull(repo.getRun(RunId("r2")))
        assertTrue(repo.getActivePath(SessionId("s1")).none { it.id.value == "u2" })

        assertTrue(repo.finalizeRun(finalizeCommand("r1", "s1", "a1", RunStatus.COMPLETED, "回答", 110)))
        assertTrue(repo.commitSend(sendCommit("s1", "u2", "a2", "r2", "第二条", 111)))
        assertEquals(4, repo.getActivePath(SessionId("s1")).size)

        assertTrue(repo.finalizeRun(finalizeCommand("r2", "s1", "a2", RunStatus.COMPLETED, "回答二", 120)))
        assertFalse(
            repo.finalizeRun(finalizeCommand("r2", "s1", "a2", RunStatus.FAILED, "覆盖", 121)),
        )
        val run = repo.getRun(RunId("r2"))!!
        assertEquals(RunStatus.COMPLETED, run.status)
        assertEquals("回答二", repo.getMessage(MessageId("a2"))!!.plainText)
        assertFalse(repo.commitSend(sendCommit("s1", "u1", "a9", "r9", "重复", 122)))
    }

    @Test
    fun regenerate_and_edit_create_branches_without_deleting_old_messages() = runTest {
        assertTrue(repo.commitSend(sendCommit("s1", "u1", "a1", "r1", "请解释协程", 100)))
        assertTrue(repo.finalizeRun(finalizeCommand("r1", "s1", "a1", RunStatus.COMPLETED, "旧回答", 110)))

        assertTrue(
            repo.commitRegenerate(
                RegenerateCommit(
                    sessionId = SessionId("s1"),
                    requestMessageId = MessageId("u1"),
                    newAssistantMessageId = MessageId("a1b"),
                    runId = RunId("r1b"),
                    modelRef = ModelRef("deepseek-reasoner"),
                    model = model.copy(modelId = "deepseek-reasoner"),
                    ownerInstanceId = "inst-1",
                    now = 120,
                ),
            ),
        )
        assertEquals(listOf("u1", "a1b"), repo.getActivePath(SessionId("s1")).map { it.id.value })
        assertEquals("a1", repo.getMessage(MessageId("a1"))!!.id.value)
        assertEquals(SessionStatus.RUNNING, repo.getSession(SessionId("s1"))!!.status)
        assertEquals("deepseek-reasoner", repo.getSession(SessionId("s1"))!!.modelOverride?.modelId)
        assertTrue(repo.finalizeRun(finalizeCommand("r1b", "s1", "a1b", RunStatus.COMPLETED, "新回答", 130)))

        assertTrue(
            repo.commitEditAndResend(
                EditResendCommit(
                    sessionId = SessionId("s1"),
                    originalUserMessageId = MessageId("u1"),
                    newUserMessageId = MessageId("u2"),
                    newAssistantMessageId = MessageId("a2"),
                    runId = RunId("r2"),
                    text = "换个问法：协程是什么",
                    modelRef = null,
                    model = model,
                    ownerInstanceId = "inst-1",
                    now = 140,
                ),
            ),
        )
        val path = repo.getActivePath(SessionId("s1"))
        assertEquals(listOf("u2", "a2"), path.map { it.id.value })
        assertNull(path[0].parentId)
        assertEquals("换个问法：协程是什么", path[0].plainText)
        assertEquals("请解释协程", repo.getMessage(MessageId("u1"))!!.plainText)
        assertNotNull(repo.getMessage(MessageId("a1b")))
        assertEquals("换个问法：协程是什么", repo.getSession(SessionId("s1"))!!.preview)
    }

    @Test
    fun retry_archives_previous_attempt_and_increments_attempt_no() = runTest {
        assertTrue(repo.commitSend(sendCommit("s1", "u1", "a1", "r1", "问题", 100)))
        val error = GenerationError(code = GenerationErrorCode.PROVIDER_ERROR, retryable = true, detail = "HTTP 503")
        assertTrue(
            repo.finalizeRun(
                finalizeCommand("r1", "s1", "a1", RunStatus.FAILED, "部分内容", 110, finishReason = null, error = error),
            ),
        )
        val failedMessage = repo.getMessage(MessageId("a1"))!!
        assertEquals(MessageStatus.FAILED, failedMessage.status)
        assertEquals("部分内容", failedMessage.plainText)
        assertEquals(error, failedMessage.error)
        assertEquals(SessionStatus.FAILED, repo.getSession(SessionId("s1"))!!.status)

        assertTrue(
            repo.commitRetry(
                RetryCommit(
                    sessionId = SessionId("s1"),
                    assistantMessageId = MessageId("a1"),
                    newRunId = RunId("r2"),
                    modelRef = null,
                    model = model,
                    ownerInstanceId = "inst-1",
                    now = 120,
                ),
            ),
        )
        val reset = repo.getMessage(MessageId("a1"))!!
        assertEquals(MessageStatus.PENDING, reset.status)
        assertEquals("", reset.plainText)
        assertEquals(MessageContent.Empty, reset.content)
        assertNull(reset.error)
        assertNull(reset.finishedAt)
        assertEquals("r2", reset.currentRunId?.value)
        assertEquals(2, repo.getActiveRun(SessionId("s1"))!!.attemptNo)
        assertEquals("部分内容", repo.getRun(RunId("r1"))!!.contentText)
        assertEquals(SessionStatus.RUNNING, repo.getSession(SessionId("s1"))!!.status)

        assertTrue(repo.finalizeRun(finalizeCommand("r2", "s1", "a1", RunStatus.COMPLETED, "完整内容", 130)))
        assertEquals(2, repo.getAttemptCount(MessageId("a1")))
        assertEquals(MessageStatus.COMPLETE, repo.getMessage(MessageId("a1"))!!.status)
        assertEquals("完整内容", repo.getMessage(MessageId("a1"))!!.plainText)
        assertEquals(SessionStatus.IDLE, repo.getSession(SessionId("s1"))!!.status)
    }

    @Test
    fun stopped_run_keeps_partial_content_and_blank_stop_stays_empty() = runTest {
        assertTrue(repo.commitSend(sendCommit("s1", "u1", "a1", "r1", "写一首诗", 100)))
        assertTrue(repo.checkpoint(RunId("r1"), MessageId("a1"), MessageContent.text("床前明月光"), "床前明月光", 1, 105))
        assertTrue(repo.finalizeRun(finalizeCommand("r1", "s1", "a1", RunStatus.STOPPED, "床前明月光", 110, finishReason = null)))
        val stopped = repo.getMessage(MessageId("a1"))!!
        assertEquals(MessageStatus.STOPPED, stopped.status)
        assertEquals("床前明月光", stopped.plainText)
        assertEquals(SessionStatus.IDLE, repo.getSession(SessionId("s1"))!!.status)

        assertTrue(repo.commitSend(sendCommit("s1", "u2", "a2", "r2", "再写一首", 120)))
        assertTrue(repo.finalizeRun(finalizeCommand("r2", "s1", "a2", RunStatus.STOPPED, "", 130, finishReason = null)))
        val blank = repo.getMessage(MessageId("a2"))!!
        assertEquals(MessageStatus.STOPPED, blank.status)
        assertEquals("", blank.plainText)
    }

    @Test
    fun recovery_distinguishes_cancelled_and_interrupted_runs() = runTest {
        assertTrue(repo.commitSend(sendCommit("s1", "u1", "a1", "r1", "会被中断", 100, owner = "old-inst")))
        assertTrue(repo.commitSend(sendCommit("s2", "u2", "a2", "r2", "已请求停止", 101, owner = "old-inst")))
        assertTrue(repo.commitSend(sendCommit("s3", "u3", "a3", "r3", "当前进程运行", 102, owner = "current")))
        repo.markCancelRequested(RunId("r2"), 105)

        assertEquals(2, repo.recoverInterruptedRuns("current", 200))

        val interruptedRun = repo.getRun(RunId("r1"))!!
        assertEquals(RunStatus.INTERRUPTED, interruptedRun.status)
        assertEquals(GenerationErrorCode.PROCESS_INTERRUPTED, interruptedRun.error?.code)
        assertEquals(MessageStatus.FAILED, repo.getMessage(MessageId("a1"))!!.status)
        assertEquals(GenerationErrorCode.PROCESS_INTERRUPTED, repo.getMessage(MessageId("a1"))!!.error?.code)
        assertEquals(SessionStatus.FAILED, repo.getSession(SessionId("s1"))!!.status)
        assertNull(repo.getActiveRun(SessionId("s1")))

        val stoppedRun = repo.getRun(RunId("r2"))!!
        assertEquals(RunStatus.STOPPED, stoppedRun.status)
        assertNull(stoppedRun.error)
        assertEquals(MessageStatus.STOPPED, repo.getMessage(MessageId("a2"))!!.status)
        assertEquals(SessionStatus.IDLE, repo.getSession(SessionId("s2"))!!.status)

        assertEquals(RunStatus.CONNECTING, repo.getRun(RunId("r3"))!!.status)
        assertEquals(MessageStatus.PENDING, repo.getMessage(MessageId("a3"))!!.status)
        assertEquals(SessionStatus.RUNNING, repo.getSession(SessionId("s3"))!!.status)
        assertNotNull(repo.getActiveRun(SessionId("s3")))
        assertEquals(0, repo.recoverInterruptedRuns("current", 300))
    }

    @Test
    fun search_filter_sort_pin_archive_rename_and_cascade_delete() = runTest {
        assertTrue(repo.commitSend(sendCommit("s1", "u1", "a1", "r1", "今天学习 Kotlin 协程", 100)))
        assertTrue(repo.commitSend(sendCommit("s2", "u2", "a2", "r2", "周末去爬山", 110)))
        assertTrue(repo.commitSend(sendCommit("s3", "u3", "a3", "r3", "机器学习入门", 120)))
        assertTrue(repo.finalizeRun(finalizeCommand("r1", "s1", "a1", RunStatus.COMPLETED, "好的，先看调度器", 130)))
        assertTrue(repo.finalizeRun(finalizeCommand("r2", "s2", "a2", RunStatus.COMPLETED, "记得带水", 140)))
        assertTrue(repo.finalizeRun(finalizeCommand("r3", "s3", "a3", RunStatus.COMPLETED, "从线性回归开始", 150)))

        assertEquals(listOf("s3", "s2", "s1"), repo.observeSessions("", SessionFilter.ALL).first().map { it.id.value })
        assertEquals(listOf("s1"), repo.observeSessions("kotlin", SessionFilter.ALL).first().map { it.id.value })
        assertEquals(listOf("s2"), repo.observeSessions("爬山", SessionFilter.CHAT).first().map { it.id.value })
        assertEquals(listOf("s1"), repo.observeSessions("调度器", SessionFilter.CHAT).first().map { it.id.value })
        assertTrue(repo.observeSessions("%", SessionFilter.ALL).first().isEmpty())
        assertTrue(repo.observeSessions("_", SessionFilter.ALL).first().isEmpty())

        assertTrue(repo.setPinned(SessionId("s1"), true, 200))
        assertEquals(listOf("s1", "s3", "s2"), repo.observeSessions("", SessionFilter.ALL).first().map { it.id.value })
        assertTrue(repo.setArchived(SessionId("s2"), true, 210))
        assertEquals(listOf("s1", "s3"), repo.observeSessions("", SessionFilter.ALL).first().map { it.id.value })
        assertEquals(listOf("s2"), repo.observeSessions("", SessionFilter.ARCHIVED).first().map { it.id.value })
        assertTrue(repo.observeSessions("", SessionFilter.TASK).first().isEmpty())

        assertTrue(repo.renameSession(SessionId("s3"), "  手动标题  ", 220))
        val renamed = repo.observeSession(SessionId("s3")).first()!!
        assertEquals("手动标题", renamed.title)
        assertEquals(TitleSource.MANUAL, renamed.titleSource)
        assertFalse(repo.updateAutoTitle(SessionId("s3"), "自动覆盖", MessageId("u3"), 230))
        assertTrue(repo.updateAutoTitle(SessionId("s1"), "自动生成的标题", MessageId("u1"), 230))
        assertEquals("自动生成的标题", repo.getSession(SessionId("s1"))!!.title)

        repo.saveDraft(SessionId("s1"), "继续写", emptyList(), 240)
        repo.saveRollingSummary(RollingSummary(SessionId("s1"), MessageId("a1"), "摘要", 12, 240))
        assertNotNull(repo.getDraft(SessionId("s1")))
        assertNotNull(repo.getRollingSummary(SessionId("s1")))

        assertTrue(repo.deleteSession(SessionId("s1")))
        assertNull(repo.getSession(SessionId("s1")))
        assertNull(repo.getMessage(MessageId("u1")))
        assertNull(repo.getMessage(MessageId("a1")))
        assertNull(repo.getRun(RunId("r1")))
        assertNull(repo.getDraft(SessionId("s1")))
        assertNull(repo.getRollingSummary(SessionId("s1")))
        assertTrue(repo.observeSessions("", SessionFilter.ALL).first().none { it.id.value == "s1" })
        assertFalse(repo.deleteSession(SessionId("s1")))
    }

    @Test
    fun draft_supports_unsent_session_and_summary_roundtrip() = runTest {
        val unsent = SessionId("new-session")
        assertNull(repo.getSession(unsent))
        repo.saveDraft(unsent, "还没发送的草稿", listOf(AttachmentId("att-1"), AttachmentId("att-2")), 50)
        val draft = repo.getDraft(unsent)!!
        assertEquals("还没发送的草稿", draft.text)
        assertEquals(listOf(AttachmentId("att-1"), AttachmentId("att-2")), draft.attachmentIds)
        assertEquals(50L, draft.updatedAt)
        repo.saveDraft(unsent, "更新后的草稿", emptyList(), 60)
        assertEquals("更新后的草稿", repo.getDraft(unsent)!!.text)
        repo.deleteDraft(unsent)
        assertNull(repo.getDraft(unsent))

        assertTrue(repo.commitSend(sendCommit("s1", "u1", "a1", "r1", "问题", 100)))
        repo.saveRollingSummary(RollingSummary(SessionId("s1"), MessageId("u1"), "滚动摘要", 42, 105))
        val summary = repo.getRollingSummary(SessionId("s1"))!!
        assertEquals(MessageId("u1"), summary.coveredToMessageId)
        assertEquals("滚动摘要", summary.summaryText)
        assertEquals(42, summary.tokenCount)
    }
}

private class FakeSecureStore : SecureStore {
    private val passphrase = ByteArray(32) { index -> (index + 1).toByte() }

    override fun getOrCreateDatabasePassphrase(): ByteArray = passphrase.copyOf()

    override fun encrypt(plaintext: String): String =
        "enc:" + Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))

    override fun decrypt(ciphertext: String): String? {
        if (!ciphertext.startsWith("enc:")) return null
        return runCatching {
            String(Base64.getDecoder().decode(ciphertext.removePrefix("enc:")), Charsets.UTF_8)
        }.getOrNull()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SharedPrefsModelConfigStoreTest {
    private lateinit var store: SharedPrefsModelConfigStore
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences(SharedPrefsModelConfigStore.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        store = SharedPrefsModelConfigStore(context, FakeSecureStore())
    }

    private fun form(apiKey: String?): ModelConfigForm = ModelConfigForm(
        provider = ModelProviderKind.DEEPSEEK,
        displayName = "DeepSeek",
        baseUrl = "https://api.deepseek.com/v1",
        apiKey = apiKey,
        chatModelId = "deepseek-chat",
        summaryModelId = "deepseek-chat",
        supportsVision = false,
    )

    @Test
    fun api_key_is_encrypted_and_never_exposed_in_view() = runTest {
        assertNull(store.getConfig())
        assertFalse(store.getConfigView().configured)
        assertFalse(store.saveConfig(form(apiKey = null)))
        assertFalse(store.saveConfig(form(apiKey = "   ")))

        val secret = "sk-test-secret-123456"
        assertTrue(store.saveConfig(form(apiKey = secret)))

        val view = store.getConfigView()
        assertTrue(view.configured)
        assertTrue(view.hasApiKey)
        assertEquals("deepseek-chat", view.chatModelId)
        assertFalse(view.toString().contains(secret))
        val prefs = context.getSharedPreferences(SharedPrefsModelConfigStore.PREFS_NAME, Context.MODE_PRIVATE)
        assertTrue(prefs.all.values.none { it.toString().contains(secret) })

        val config = store.getConfig()!!
        assertEquals(secret, config.apiKey)
        assertEquals("https://api.deepseek.com/v1", config.baseUrl)
        assertEquals("deepseek-chat", config.summaryModelId)

        val cipherBefore = prefs.all.entries.first { it.value.toString().startsWith("enc:") }.value
        assertTrue(store.saveConfig(form(apiKey = "")))
        assertEquals(secret, store.getConfig()!!.apiKey)
        assertEquals(
            cipherBefore,
            prefs.all.entries.first { it.value.toString().startsWith("enc:") }.value,
        )

        val newSecret = "sk-test-secret-new"
        assertTrue(store.saveConfig(form(apiKey = newSecret)))
        assertEquals(newSecret, store.getConfig()!!.apiKey)

        store.clearConfig()
        assertNull(store.getConfig())
        assertFalse(store.observeConfigView().first().configured)
        assertFalse(store.getConfigView().hasApiKey)
    }
}
