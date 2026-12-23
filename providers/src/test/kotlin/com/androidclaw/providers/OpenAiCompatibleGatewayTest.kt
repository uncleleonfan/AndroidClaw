package com.androidclaw.providers

import com.androidclaw.agent.core.model.FinishReason
import com.androidclaw.agent.core.model.GenerationErrorCode
import com.androidclaw.agent.core.model.ModelCallException
import com.androidclaw.agent.core.model.ModelConfig
import com.androidclaw.agent.core.model.ModelConfigForm
import com.androidclaw.agent.core.model.ModelConfigView
import com.androidclaw.agent.core.model.ModelProviderKind
import com.androidclaw.agent.core.model.ModelRole
import com.androidclaw.agent.core.model.TokenUsage
import com.androidclaw.agent.core.port.ChatRequest
import com.androidclaw.agent.core.port.ModelStreamEvent
import com.androidclaw.agent.core.port.ModelConfigStore
import com.androidclaw.agent.core.port.PromptMessage
import com.androidclaw.agent.core.port.PromptRole
import com.androidclaw.agent.core.port.TextCompletionRequest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class OpenAiCompatibleGatewayTest {

    private lateinit var server: MockWebServer
    private lateinit var store: TestConfigStore
    private lateinit var gateway: OpenAiCompatibleGateway

    private class TestConfigStore(var config: ModelConfig?) : ModelConfigStore {
        override fun observeConfigView(): Flow<ModelConfigView> = flowOf(
            if (config == null) ModelConfigView() else ModelConfigView(
                configured = true,
                provider = config!!.provider,
                displayName = config!!.displayName,
                baseUrl = config!!.baseUrl,
                chatModelId = config!!.chatModelId,
                summaryModelId = config!!.summaryModelId,
                supportsVision = config!!.supportsVision,
                hasApiKey = config!!.apiKey.isNotBlank(),
            ),
        )

        override suspend fun getConfigView(): ModelConfigView = observeConfigView().first()
        override suspend fun getConfig(): ModelConfig? = config
        override suspend fun saveConfig(form: ModelConfigForm): Boolean = true
        override suspend fun clearConfig() { config = null }
    }

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        store = TestConfigStore(
            ModelConfig(
                provider = ModelProviderKind.DEEPSEEK,
                displayName = "DeepSeek 测试",
                baseUrl = server.url("/v1").toString().trimEnd('/'),
                apiKey = "sk-test-secret-1234567890",
                chatModelId = "deepseek-chat",
                summaryModelId = null,
                contextWindow = 8192,
                maxOutputTokens = 512,
            ),
        )
        gateway = OpenAiCompatibleGateway(
            configStore = store,
            client = OkHttpClient.Builder()
                .connectTimeout(2, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build(),
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun request(text: String = "你好") = ChatRequest(
        messages = listOf(
            PromptMessage(PromptRole.SYSTEM, "You are helpful."),
            PromptMessage(PromptRole.USER, text),
        ),
        maxOutputTokens = 256,
    )

    private fun sseResponse(body: String): MockResponse = MockResponse()
        .setResponseCode(200)
        .setHeader("Content-Type", "text/event-stream")
        .setBody(body)

    private fun expectModelError(block: suspend () -> Unit): ModelCallException {
        try {
            runBlocking { block() }
        } catch (e: ModelCallException) {
            return e
        }
        fail("Expected ModelCallException")
        throw AssertionError("unreachable")
    }

    @Test
    fun streamsStandardSseUsageAndReasoningContent() = runBlocking {
        server.enqueue(
            sseResponse(
                """
                : keep-alive

                data: {"choices":[{"delta":{"role":"assistant","reasoning_content":"hidden chain of thought"}}]}

                data: {"choices":[{"delta":{"content":"你好"}}]}

                data: {"choices":[{"delta":{"content":"，世界"}}]}

                data: {"choices":[{"delta":{},"finish_reason":"stop"}]}

                data: {"choices":[],"usage":{"prompt_tokens":12,"completion_tokens":8,"prompt_tokens_details":{"cached_tokens":2}}}

                data: [DONE]

                """.trimIndent(),
            ),
        )
        val events = gateway.streamChat(null, request()).toList()
        assertEquals(6, events.size)
        assertTrue(events[0] is ModelStreamEvent.Started)
        assertEquals("hidden chain of thought", (events[1] as ModelStreamEvent.ReasoningDelta).text)
        assertEquals("你好", (events[2] as ModelStreamEvent.TextDelta).text)
        assertEquals("，世界", (events[3] as ModelStreamEvent.TextDelta).text)
        assertEquals(TokenUsage(12, 8, 2), (events[4] as ModelStreamEvent.Usage).usage)
        assertEquals(FinishReason.STOP, (events[5] as ModelStreamEvent.Completed).finishReason)
        assertTrue(events.none { it is ModelStreamEvent.TextDelta && it.text.contains("hidden") })

        val recorded = server.takeRequest()
        assertEquals("/v1/chat/completions", recorded.path)
        assertEquals("Bearer sk-test-secret-1234567890", recorded.getHeader("Authorization"))
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"model\":\"deepseek-chat\""))
        assertTrue(body.contains("\"stream\":true"))
        assertTrue(body.contains("\"include_usage\":true"))
        assertTrue(body.contains("\"max_tokens\":256"))
        assertTrue(body.contains("You are helpful."))
    }

    @Test
    fun acceptsSingleLineDataWithoutBlankSeparators() = runBlocking {
        server.enqueue(
            sseResponse(
                listOf(
                    "data: {\"choices\":[{\"delta\":{\"content\":\"A\"}}]}",
                    "data: {\"choices\":[{\"delta\":{\"content\":\"B\"}}]}",
                    "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"length\"}]}",
                    "data: [DONE]",
                ).joinToString("\n"),
            ),
        )
        val events = gateway.streamChat(null, request()).toList()
        val texts = events.filterIsInstance<ModelStreamEvent.TextDelta>().map { it.text }
        assertEquals(listOf("A", "B"), texts)
        assertEquals(FinishReason.LENGTH, (events.last() as ModelStreamEvent.Completed).finishReason)
    }

    @Test
    fun incompleteStreamDoesNotEmitCompletedSoRuntimeCanMarkInterrupted() = runBlocking {
        server.enqueue(
            sseResponse("data: {\"choices\":[{\"delta\":{\"content\":\"partial\"}}]}\n\n"),
        )
        val events = gateway.streamChat(null, request()).toList()
        assertTrue(events.any { it is ModelStreamEvent.TextDelta && it.text == "partial" })
        assertTrue(events.none { it is ModelStreamEvent.Completed })
    }

    @Test
    fun http200ErrorObjectIsNormalizedWithoutLeakingKey() = runBlocking {
        server.enqueue(
            sseResponse(
                "data: {\"error\":{\"message\":\"Insufficient balance, key sk-test-secret-1234567890\",\"type\":\"insufficient_quota\",\"code\":\"insufficient_quota\"}}\n\n",
            ),
        )
        val error = expectModelError { gateway.streamChat(null, request()).toList() }
        assertEquals(GenerationErrorCode.QUOTA_EXCEEDED, error.code)
        assertFalse(error.retryable)
        assertEquals("insufficient_quota", error.providerCode)
        val detail = error.sanitizedMessage.orEmpty()
        assertTrue(detail.contains("***"))
        assertFalse(detail.contains("sk-test-secret-1234567890"))
    }

    @Test
    fun httpErrorsMapToNormalizedCodes() = runBlocking {
        data class Case(val status: Int, val body: String, val expected: GenerationErrorCode, val retryable: Boolean)
        val cases = listOf(
            Case(401, "{\"error\":{\"message\":\"invalid api key\",\"type\":\"authentication_error\"}}", GenerationErrorCode.AUTH_FAILED, false),
            Case(429, "{\"error\":{\"message\":\"You exceeded your current quota\",\"code\":\"insufficient_quota\"}}", GenerationErrorCode.QUOTA_EXCEEDED, false),
            Case(429, "{\"error\":{\"message\":\"rate limit reached\"}}", GenerationErrorCode.RATE_LIMITED, true),
            Case(400, "{\"error\":{\"message\":\"maximum context length exceeded\",\"code\":\"context_length_exceeded\"}}", GenerationErrorCode.CONTEXT_OVERFLOW, false),
            Case(404, "{\"error\":{\"message\":\"model not found\",\"code\":\"model_not_found\"}}", GenerationErrorCode.MODEL_NOT_FOUND, false),
            Case(503, "{\"error\":{\"message\":\"upstream unavailable\"}}", GenerationErrorCode.PROVIDER_ERROR, true),
            Case(400, "{\"error\":{\"message\":\"content policy violation\",\"code\":\"content_filter\"}}", GenerationErrorCode.CONTENT_FILTERED, false),
        )
        for (case in cases) {
            server.enqueue(
                MockResponse().setResponseCode(case.status)
                    .setHeader("Content-Type", "application/json")
                    .setBody(case.body),
            )
            val error = expectModelError { gateway.streamChat(null, request()).toList() }
            assertEquals("status ${case.status} body ${case.body}", case.expected, error.code)
            assertEquals("status ${case.status} retryable", case.retryable, error.retryable)
            assertEquals(case.status, error.httpStatus)
        }
    }

    @Test
    fun nonStreamingJsonResponseIsConvertedToStreamEvents() = runBlocking {
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"一次性回答\"},\"finish_reason\":\"stop\"}]," +
                        "\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":3}}",
                ),
        )
        val events = gateway.streamChat(null, request()).toList()
        assertEquals(4, events.size)
        assertTrue(events[0] is ModelStreamEvent.Started)
        assertEquals("一次性回答", (events[1] as ModelStreamEvent.TextDelta).text)
        assertEquals(TokenUsage(5, 3, null), (events[2] as ModelStreamEvent.Usage).usage)
        assertEquals(FinishReason.STOP, (events[3] as ModelStreamEvent.Completed).finishReason)
    }

    @Test
    fun completeTextUsesSummaryModelAndParsesContent() = runBlocking {
        store.config = store.config!!.copy(summaryModelId = "deepseek-summary")
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody(
                    "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"简洁标题\"},\"finish_reason\":\"stop\"}]," +
                        "\"usage\":{\"prompt_tokens\":20,\"completion_tokens\":4}}",
                ),
        )
        val result = gateway.completeText(
            ModelRole.SUMMARY,
            TextCompletionRequest(systemPrompt = "Give a title", userPrompt = "用户问了如何学习 Kotlin", maxOutputTokens = 32),
        )
        assertEquals("简洁标题", result.text)
        assertEquals(TokenUsage(20, 4, null), result.usage)
        val recorded = server.takeRequest()
        val body = recorded.body.readUtf8()
        assertTrue(body.contains("\"model\":\"deepseek-summary\""))
        assertTrue(body.contains("\"stream\":false"))
        assertTrue(body.contains("\"max_tokens\":32"))
        assertTrue(body.contains("Give a title"))
        // 未配置摘要模型时回退 Chat 模型
        store.config = store.config!!.copy(summaryModelId = null)
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"choices\":[{\"message\":{\"content\":\"回退标题\"},\"finish_reason\":\"stop\"}]}"),
        )
        val fallback = gateway.completeText(ModelRole.SUMMARY, TextCompletionRequest(userPrompt = "test"))
        assertEquals("回退标题", fallback.text)
        assertTrue(server.takeRequest().body.readUtf8().contains("\"model\":\"deepseek-chat\""))
    }

    @Test
    fun completeTextDisablesThinkingForDoubaoToProtectShortBudget() = runBlocking {
        store.config = store.config!!.copy(
            provider = ModelProviderKind.DOUBAO,
            baseUrl = server.url("/api/v3").toString().trimEnd('/'),
            chatModelId = "doubao-seed-2-2-turbo-261215",
        )
        server.enqueue(
            MockResponse().setResponseCode(200)
                .setHeader("Content-Type", "application/json")
                .setBody("{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"点咖啡\"},\"finish_reason\":\"stop\"}]}"),
        )
        val result = gateway.completeText(
            ModelRole.SUMMARY,
            TextCompletionRequest(systemPrompt = "Give a title", userPrompt = "帮我在美团点一杯咖啡", maxOutputTokens = 48),
        )
        assertEquals("点咖啡", result.text)
        val body = server.takeRequest().body.readUtf8()
        assertTrue(body.contains("\"thinking\":{\"type\":\"disabled\"}"))
        assertFalse(body.contains("reasoning_effort"))
    }

    @Test
    fun readinessReflectsConfigurationProblemsAndSessionOverride() = runBlocking {
        val base = store.config!!
        store.config = null
        assertFalse(gateway.resolveReadiness(null).ready)
        assertEquals(com.androidclaw.agent.core.model.ModelUnavailableReason.NOT_CONFIGURED, gateway.resolveReadiness(null).reason)

        store.config = base.copy(apiKey = " ")
        assertEquals(com.androidclaw.agent.core.model.ModelUnavailableReason.MISSING_API_KEY, gateway.resolveReadiness(null).reason)

        store.config = base.copy(chatModelId = " ")
        assertEquals(com.androidclaw.agent.core.model.ModelUnavailableReason.MISSING_MODEL, gateway.resolveReadiness(null).reason)

        store.config = base.copy(baseUrl = "ftp://example.com")
        assertEquals(com.androidclaw.agent.core.model.ModelUnavailableReason.INVALID_BASE_URL, gateway.resolveReadiness(null).reason)

        store.config = ModelConfig(
            provider = ModelProviderKind.DOUBAO,
            baseUrl = server.url("/api/v3").toString(),
            apiKey = "test-ark-key",
            chatModelId = "ep-default",
            supportsVision = true,
        )
        val normal = gateway.resolveReadiness(null)
        assertTrue(normal.ready)
        assertEquals("ep-default", normal.modelId)
        assertEquals("豆包", normal.displayName)
        assertTrue(com.androidclaw.agent.core.model.ModelCapability.VISION in normal.capabilities)
        val overridden = gateway.resolveReadiness(com.androidclaw.agent.core.model.ModelRef("ep-custom"))
        assertEquals("ep-custom", overridden.modelId)
        assertEquals("豆包", overridden.displayName)
    }

    @Test
    fun cancellationWhileWaitingForResponseCancelsCallPromptly() = runBlocking {
        server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.NO_RESPONSE))
        val collectJob = launch(Dispatchers.IO) {
            runCatching { gateway.streamChat(null, request()).collect { } }
        }
        assertNotNull(server.takeRequest(2, TimeUnit.SECONDS))
        delay(100)
        val start = System.nanoTime()
        withTimeout(2000) { collectJob.cancelAndJoin() }
        val elapsedMs = (System.nanoTime() - start) / 1_000_000
        assertTrue("Cancellation took too long: ${elapsedMs}ms", elapsedMs < 1500)
    }

    @Test
    fun connectionFailureMapsToNetworkError() = runBlocking {
        server.shutdown()
        val error = expectModelError { gateway.streamChat(null, request()).toList() }
        assertEquals(GenerationErrorCode.NO_NETWORK, error.code)
        assertTrue(error.retryable)
    }
}
