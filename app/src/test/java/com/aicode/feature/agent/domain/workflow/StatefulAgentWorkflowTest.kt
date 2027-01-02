package com.aicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.aicode.feature.agent.data.remote.anthropic.AnthropicApi
import com.aicode.feature.agent.data.remote.anthropic.AnthropicMessageRequest
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.AnthropicAdapter
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.provider.RetryErrorInfo
import com.aicode.feature.agent.domain.provider.RetryErrorKind
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import retrofit2.Call
import retrofit2.Callback
import retrofit2.Response

class StatefulAgentWorkflowTest {
    private val tools = mockk<ToolRegistry>()
    private val providers = mockk<AIProviderRepository>()
    private val factory = mockk<ProviderInstanceFactory>()
    private val prompts = mockk<SystemPromptProvider>()
    private val compactor = mockk<ContextCompactor>()
    private val metadata = mockk<ModelMetadataService>()
    private val compactionSettings = mockk<CompactionModelSettingsRepository>()
    private val defaultSettings = mockk<DefaultModelSettingsRepository>()
    private val provider = mockk<AIProvider>(relaxed = true)
    private val context = AgentContext(null, null, "/workspace", null)
    private val hooks = mockk<com.aicode.feature.plugin.runtime.PluginHookDispatcher>(relaxed = true)
    private val activeCharacters = mockk<com.aicode.feature.character.domain.ActiveCharacterRepository>(relaxed = true)
    private val sideEffectLedger = mockk<com.aicode.feature.agent.domain.audit.SideEffectLedger>(relaxed = true)
    private val auditPersistence = mockk<com.aicode.feature.agent.domain.session.AgentAuditPersistenceUseCase>(relaxed = true)
    private val checkpoints = mockk<com.aicode.feature.agent.domain.checkpoint.CheckpointManager>(relaxed = true)
    private val outputStore = mockk<com.aicode.feature.agent.domain.tool.ToolOutputStore>(relaxed = true)
    private val policy = mockk<com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine>(relaxed = true)
    private val sessions = mockk<com.aicode.feature.agent.domain.session.SessionUseCase>(relaxed = true)
    private val planApprovalManager = mockk<com.aicode.feature.agent.domain.tool.mode.PlanApprovalManager>(relaxed = true)
    private val notificationCenter = mockk<com.aicode.feature.agent.domain.notification.AgentNotificationCenter>(relaxed = true)
    private val eventInjector = mockk<com.aicode.feature.agent.domain.notification.AgentEventInjector>(relaxed = true)
    private val workflow = buildWorkflow()

    private fun buildWorkflow(
        maxStateChars: Int = 200_000,
        maxWorkflowTurns: Int = 60,
    ): StatefulAgentWorkflow = StatefulAgentWorkflow(
        toolRegistry = tools,
        aiProviderRepository = providers,
        providerFactory = factory,
        promptProvider = prompts,
        permissionManager = mockk(relaxed = true),
        policyEngine = policy,
        contextCompactor = compactor,
        planApprovalManager = planApprovalManager,
        toolOutputStore = outputStore,
        modelMetadataService = metadata,
        compactionModelSettingsRepository = compactionSettings,
        titleModelSettingsRepository = mockk(relaxed = true),
        defaultModelSettingsRepository = defaultSettings,
        sessionUseCase = sessions,
        messagePersistenceUseCase = mockk(relaxed = true),
        checkpointManager = checkpoints,
        llmCallRecordDao = mockk(relaxed = true),
        agentNotificationCenter = notificationCenter,
        eventInjector = eventInjector,
        fileAccess = mockk(relaxed = true),
        pluginHookDispatcher = hooks,
        activeCharacterRepository = activeCharacters,
        sideEffectLedger = sideEffectLedger,
        auditPersistence = auditPersistence,
        appContext = mockk(relaxed = true),
        modelCostCalculator = mockk(relaxed = true),
        maxStateChars = maxStateChars,
        maxWorkflowTurns = maxWorkflowTurns
    )

    @Before
    fun prepare() {
        mockkStatic(SystemClock::class)
        every { SystemClock.elapsedRealtime() } returns 1_000L
        every { tools.getTool(any()) } returns null
        every { prompts.build(any()) } returns "system"
        every { provider.providerId } returns "provider"
        every { provider.model } returns "model"
        val config = AIProviderConfig(
            id = "provider", name = "Provider", type = ProviderType.OPENAI,
            apiKey = "test-key", baseUrl = "", defaultModel = "model", models = listOf("model")
        )
        coEvery { defaultSettings.getDefaultProviderId() } returns config.id
        coEvery { defaultSettings.getDefaultModel() } returns config.defaultModel
        coEvery { providers.getProviderById(config.id) } returns config
        coEvery { factory.create(any(), any()) } returns provider
        coEvery { compactionSettings.getCompactionProviderId() } returns ""
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(id = "model", contextTokens = 128_000)
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers { CompactionResult(firstArg(), compacted = false) }
    }

    @After
    fun tearDown() {
        unmockkStatic(SystemClock::class)
    }

    private suspend fun collectEvents(
        runContext: AgentContext = context,
        workflow: StatefulAgentWorkflow = this.workflow,
        @Suppress("UNUSED_PARAMETER") extraDiagnostics: () -> String = { "" }
    ): List<AgentEvent> {
        val events = mutableListOf<AgentEvent>()
        workflow.executeEvents("request", runContext, emptyList()).collect { event ->
            events.add(event)
            when (event) {
                is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                is AgentEvent.ToolCallFinished -> event.persisted?.complete(Unit)
                else -> Unit
            }
        }
        return events
    }

    private fun stubCompactorAnswer(
        answer: suspend (
            force: Boolean,
            messages: List<AgentMessage>,
            emitFailure: suspend (String) -> Unit
        ) -> CompactionResult
    ) {
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val messages = arg<List<AgentMessage>>(0)
            val force = arg<Boolean>(3)
            val onEvent = arg<suspend (AgentEvent) -> Unit>(8)
            answer(force, messages) { reason ->
                onEvent(AgentEvent.CompactionFailed(reason))
            }
        }
    }

    private val requestMessageId = "request-message"

    private fun anchoredBudgetContext(history: List<AgentMessage>): AgentContext =
        context.copy(
            sessionId = "session",
            history = history,
            inputMessageId = requestMessageId,
            lastInputTokens = 120_000
        )

    private fun toolHistoryContext(history: List<AgentMessage>): AgentContext =
        context.copy(history = history, inputMessageId = requestMessageId)

    private fun appendedRequest(history: List<AgentMessage>): List<AgentMessage> =
        history + AgentMessage.UserMessage(id = requestMessageId, content = "request")

    private fun toolPairHistory(): List<AgentMessage> {
        val toolCall = ToolCall("call-1", "readFile", emptyMap())
        return listOf(
            AgentMessage.AssistantMessage(
                id = "anchored-assistant",
                content = "earlier usage",
                inputTokens = 120_000
            ),
            AgentMessage.UserMessage(id = "old-user", content = "old request"),
            AgentMessage.AssistantMessage(
                id = "pair-assistant",
                content = "",
                toolCalls = listOf(toolCall)
            ),
            AgentMessage.ToolResultMessage(
                id = "call-1",
                toolName = "readFile",
                result = "tool result"
            )
        )
    }

    private fun assertToolPairComplete(messages: List<AgentMessage>) {
        messages.forEachIndexed { index, message ->
            if (message is AgentMessage.ToolResultMessage) {
                val previous = messages[index - 1] as AgentMessage.AssistantMessage
                assertTrue(previous.toolCalls.any { it.id == message.id })
            }
        }
    }

    @Test
    fun anthropicChatUsesModelOutputLimitWithinRemainingContext() = runTest {
        val modelId = "claude-sonnet-5-5"
        val modelMetadata = ModelMetadata(id = modelId, contextTokens = 1_000_000, outputTokens = 128_000)
        coEvery { defaultSettings.getDefaultModel() } returns modelId
        coEvery { providers.getProviderById("provider") } returns AIProviderConfig(
            id = "provider", name = "Provider", type = ProviderType.ANTHROPIC,
            apiKey = "test-key", baseUrl = "", defaultModel = modelId, models = listOf(modelId)
        )
        coEvery { metadata.resolve("provider", ProviderType.ANTHROPIC, modelId) } returns modelMetadata
        val api = mockk<AnthropicApi>()
        val requests = mutableListOf<AnthropicMessageRequest>()
        val call = mockk<Call<ResponseBody>>()
        every { call.enqueue(any()) } answers {
            val body = """
                data: {"type":"content_block_delta","index":0,"delta":{"type":"text_delta","text":"done"}}
                data: {"type":"message_delta","delta":{"stop_reason":"end_turn"}}
                data: {"type":"message_stop"}
            """.trimIndent().toResponseBody()
            firstArg<Callback<ResponseBody>>().onResponse(call, Response.success(body))
        }
        every { api.streamMessage(any(), any(), any(), any(), capture(requests)) } returns call
        val adapter = AnthropicAdapter(api).apply {
            providerId = "provider"
            apiKey = "test-key"
            model = modelId
            maxOutputTokens = modelMetadata.outputTokens
        }
        coEvery { factory.create(any(), any()) } returns adapter

        val shortContext = context.copy(reasoningEffort = "high")
        val longContext = shortContext.copy(
            history = listOf(
                AgentMessage.UserMessage(content = "earlier request"),
                AgentMessage.AssistantMessage(content = "earlier reply", inputTokens = 970_000)
            ),
            lastInputTokens = 970_000
        )
        val shortEvents = collectEvents(shortContext)
        val longEvents = collectEvents(longContext)
        val longUsage = longEvents.filterIsInstance<AgentEvent.ContextUsage>().first()

        assertEquals(listOf(128_000, 1_000_000 - longUsage.inputTokens), requests.map { it.max_tokens })
        assertEquals(991_808, longUsage.inputBudget)
        assertEquals(128_000, adapter.maxOutputTokens)
        assertEquals("done", shortEvents.filterIsInstance<AgentEvent.AssistantText>().single().content)
        assertEquals("done", longEvents.filterIsInstance<AgentEvent.AssistantText>().single().content)
    }

    @Test
    fun delegatedWriteUsesFinalPermissionsAndSkipsLocalExecutionAndCheckpoint() = runTest {
        val tool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { tool.name } returns "writeFile"
        every { tools.getTool("writeFile") } returns tool
        coEvery { sessions.getSessionById(any()) } returns null
        val finalArgs = kotlinx.serialization.json.JsonObject(mapOf("path" to kotlinx.serialization.json.JsonPrimitive("remote.txt")))
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } answers {
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult(
                arguments = finalArgs,
                delegation = com.aicode.feature.plugin.runtime.ToolDelegation(
                    mockk(relaxed = true), "1", "remote", arg(1), arg(2), "writeFile", "execution"
                )
            )
        }
        // 生产经 requestPermission 调用 6 参重载（project=null, taskKey=runId）；
        // 旧的 4 参重载仅保留为委托入口，工作流不再走它，故此处必须桩真实重载。
        coEvery { policy.evaluate(tool, "writeFile", any(), any(), any(), any()) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW, emptyList()
            )
        coEvery { hooks.executeDelegatedTool(any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Error("remote failed", "REMOTE_FAILED")
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("call", "writeFile", emptyMap()))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )
        val events = collectEvents(context.copy(sessionId = "session"))
        assertTrue(events.filterIsInstance<AgentEvent.ToolCallFinished>().single().isError)
        io.mockk.coVerify(exactly = 1) { policy.evaluate(tool, "writeFile", finalArgs, any(), any(), any()) }
        io.mockk.coVerify(exactly = 1) { hooks.executeDelegatedTool(any(), any(), "call", "writeFile", finalArgs, any()) }
        io.mockk.coVerify(exactly = 0) { tool.executeWithContext(any(), any()) }
        io.mockk.coVerify(exactly = 0) { checkpoints.beforeFileModified(any(), any()) }
    }

    @Test
    fun toolCycleKeepsStreamAndPersistedIdsAndCreatesNewIdForNextCall() = runTest {
        val requests = mutableListOf<List<AgentMessage>>()
        val toolCall = ToolCall("call", "readFile", emptyMap())
        every { provider.completeStream(any(), capture(requests), any(), any(), any()) } returnsMany listOf(
            flowOf(
                AIStreamChunk.ReasoningDelta("thinking"),
                AIStreamChunk.TextDelta("checking"),
                AIStreamChunk.ToolCallDeclared(toolCall.name),
                AIStreamChunk.Final(AIResponse("checking", toolCalls = listOf(toolCall)))
            ),
            flowOf(
                AIStreamChunk.ReasoningDelta("done thinking"),
                AIStreamChunk.TextDelta("done"),
                AIStreamChunk.Final(AIResponse("done"))
            )
        )

        val events = collectEvents()
        val responses = events.filterIsInstance<AgentEvent.AssistantText>()
        val textDeltas = events.filterIsInstance<AgentEvent.AssistantDelta>()
        val reasoningDeltas = events.filterIsInstance<AgentEvent.ReasoningDelta>()

        assertEquals(2, responses.size)
        assertEquals(responses.map { it.messageId }, textDeltas.map { it.messageId })
        assertEquals(responses.map { it.messageId }, reasoningDeltas.map { it.messageId })
        assertTrue(responses.all { it.messageId.isNotBlank() })
        assertNotEquals(responses[0].messageId, responses[1].messageId)
        assertEquals(listOf(toolCall), responses[0].toolCalls)
        val replayed = requests[1].filterIsInstance<AgentMessage.AssistantMessage>().single()
        assertEquals(responses[0].messageId, replayed.id)
        assertEquals("thinking", replayed.reasoning)
        assertTrue(events.last() is AgentEvent.Completed)
    }

    @Test
    fun toolCallLoopBeyondTurnCapTerminatesWithMaxTurnsReason() = runTest {
        // 状态硬上限是既有安全护栏，且在模型调用前的预算边界先于响应后的 MAX_TURNS 判定。
        // 本用例只覆盖“状态预算充足”的轮次上限分支：通过测试接缝抬高状态阈值并把轮次上限
        // 缩到 3，避免合成循环在 CI 中跑满 60 个真实工具调度/持久化事件；生产默认值仍为
        // 200_000/400_000 与 60。每轮 path/call id 不同，避免 NO_PROGRESS 守卫抢先终止。
        val turnWorkflow = buildWorkflow(
            maxStateChars = 10_000_000,
            maxWorkflowTurns = 3
        )
        coEvery { metadata.resolve(any(), any(), any()) } returns ModelMetadata(
            id = "model",
            contextTokens = 10_000_000
        )
        val modelCalls = java.util.concurrent.atomic.AtomicInteger(0)
        every { provider.completeStream(any(), any(), any(), any(), any()) } answers {
            modelCalls.incrementAndGet()
            val requestMessages = secondArg<List<AgentMessage>>()
            val turn = requestMessages.count { it is AgentMessage.AssistantMessage } + 1
            val toolCall = ToolCall(
                id = "call-$turn",
                name = "readFile",
                arguments = mapOf("path" to kotlinx.serialization.json.JsonPrimitive("/workspace/file-$turn.txt"))
            )
            flow { emit(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(toolCall)))) }
        }

        val auditRecords = mutableListOf<com.aicode.feature.agent.data.local.entity.AgentContinuationRecordEntity>()
        coEvery { auditPersistence.persistContinuationRecord(any()) } answers {
            auditRecords += firstArg<com.aicode.feature.agent.data.local.entity.AgentContinuationRecordEntity>()
        }

        val events = collectEvents(
            context.copy(sessionId = "session"),
            turnWorkflow,
            extraDiagnostics = {
                "modelCalls=${modelCalls.get()}; audits=${auditRecords.map {
                    "iteration=${it.iteration}, reason=${it.reasonCode}, terminal=${it.terminalReasonCode}, budget=${it.budgetSnapshotJson}"
                }}"
            }
        )
        val failed = events.filterIsInstance<AgentEvent.Failed>()
        assertEquals(1, failed.size)
        val lastAudit = auditRecords.lastOrNull()
        assertEquals(
            "MAX_TURNS; terminal=${lastAudit?.terminalReasonCode}; budgetSnapshot=${lastAudit?.budgetSnapshotJson}",
            "MAX_TURNS",
            failed.single().reasonCode
        )
        val lastUsage = events.filterIsInstance<AgentEvent.ContextUsage>().last()
        assertTrue(lastUsage.inputBudget > lastUsage.inputTokens)
    }


    @Test
    fun inputBudgetExceededPrecedesToolTurnCapWhenProviderUsageAnchorsOverBudget() = runTest {
        val toolCall = ToolCall("call", "readFile", emptyMap())
        every { provider.completeStream(any(), any(), any(), any(), any()) } returns flow {
            emit(
                AIStreamChunk.Final(
                    AIResponse(
                        content = "",
                        toolCalls = listOf(toolCall),
                        inputTokens = 120_000
                    )
                )
            )
        }

        val events = collectEvents()
        val failed = events.filterIsInstance<AgentEvent.Failed>()
        assertEquals(1, failed.size)
        assertEquals("input_budget_exceeded", failed.single().reasonCode)

        val usageEvents = events.filterIsInstance<AgentEvent.ContextUsage>()
        val realUsage = usageEvents.firstOrNull { !it.estimated }
        val anchoredPreflight = usageEvents.lastOrNull { it.estimated }
        assertEquals(119_808, anchoredPreflight?.inputBudget)
        assertTrue(anchoredPreflight!!.inputTokens >= 120_000)
        assertEquals(120_000, realUsage?.inputTokens)
    }

    @Test
    fun thresholdCompactionSuccessContinuesWithCompactedToolPairHistory() = runTest {
        val history = toolPairHistory()
        val compacted = listOf(
            AgentMessage.UserMessage(id = "marker", content = CONTEXT_COMPACTION_MARKER),
            AgentMessage.AssistantMessage(id = "summary", content = "summary")
        ) + history.drop(2)
        val forceCalls = mutableListOf<Boolean>()
        val modelRequests = mutableListOf<List<AgentMessage>>()
        stubCompactorAnswer { force, messages, _ ->
            forceCalls += force
            CompactionResult(compacted, compacted = true)
        }
        every {
            provider.completeStream(any(), capture(modelRequests), any(), any(), any())
        } returns flowOf(AIStreamChunk.Final(AIResponse("done")))

        val events = collectEvents(anchoredBudgetContext(history))

        assertEquals(listOf(false), forceCalls)
        assertEquals(1, modelRequests.size)
        assertEquals(compacted, modelRequests.single())
        assertToolPairComplete(modelRequests.single())
        assertTrue(events.none { it is AgentEvent.Failed })
    }

    @Test
    fun preflightForceCompactionRecoversAfterThresholdFailure() = runTest {
        val history = toolPairHistory()
        val compacted = listOf(
            AgentMessage.UserMessage(id = "marker", content = CONTEXT_COMPACTION_MARKER),
            AgentMessage.AssistantMessage(id = "summary", content = "summary")
        ) + history.drop(2)
        val followUpToolCall = ToolCall("call-2", "readFile", emptyMap())
        val forceCalls = mutableListOf<Boolean>()
        val compactionInputs = mutableListOf<List<AgentMessage>>()
        val modelRequests = mutableListOf<List<AgentMessage>>()
        stubCompactorAnswer { force, messages, emitFailure ->
            forceCalls += force
            compactionInputs += messages
            when {
                !force -> {
                    emitFailure("threshold summary unavailable")
                    CompactionResult(messages, compacted = false)
                }
                forceCalls.count { it } == 1 -> CompactionResult(compacted, compacted = true)
                else -> CompactionResult(messages, compacted = false)
            }
        }
        every {
            provider.completeStream(any(), capture(modelRequests), any(), any(), any())
        } returnsMany listOf(
            flowOf(
                AIStreamChunk.Final(AIResponse("", toolCalls = listOf(followUpToolCall)))
            ),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(anchoredBudgetContext(history))

        assertEquals(listOf(false, true, false), forceCalls)
        assertEquals(2, modelRequests.size)
        assertEquals(compacted, modelRequests.first())
        assertTrue(compactionInputs.last().any { it is AgentMessage.ToolResultMessage })
        assertToolPairComplete(compactionInputs.last())
        assertToolPairComplete(modelRequests.last())
        assertTrue(events.any { it is AgentEvent.CompactionFailed })
        assertTrue(events.none { it is AgentEvent.Failed })
    }

    @Test
    fun preflightCompactionFailurePreservesPairHistoryAndReturnsBudgetCode() = runTest {
        val history = toolPairHistory()
        val receivedMessages = mutableListOf<List<AgentMessage>>()
        val forceCalls = mutableListOf<Boolean>()
        stubCompactorAnswer { force, messages, emitFailure ->
            forceCalls += force
            receivedMessages += messages
            val reason = if (force) "forced summary failed" else "threshold summary failed"
            emitFailure(reason)
            CompactionResult(messages, compacted = false)
        }

        val events = collectEvents(anchoredBudgetContext(history))
        val failed = events.filterIsInstance<AgentEvent.Failed>().single()

        assertEquals("input_budget_exceeded", failed.reasonCode)
        assertTrue(failed.error.orEmpty().contains("forced summary failed"))
        assertTrue(failed.error.orEmpty().contains("状态字符数"))
        assertTrue(failed.error.orEmpty().contains("输入 token 估算"))
        assertEquals(listOf(false, true), forceCalls)
        assertEquals(appendedRequest(history), receivedMessages.last())
        assertToolPairComplete(receivedMessages.last())
        assertEquals(
            listOf("threshold summary failed", "forced summary failed"),
            events.filterIsInstance<AgentEvent.CompactionFailed>().map { it.reason }
        )
        io.mockk.coVerify(exactly = 0) {
            provider.completeStream(any(), any(), any(), any(), any())
        }
        io.mockk.coVerify(exactly = 1) {
            auditPersistence.persistContinuationRecord(match {
                it.terminalReasonCode == "input_budget_exceeded"
            })
        }
    }

    @Test
    fun streamOverflowForceCompactionSuccessRetriesWithCompactedHistory() = runTest {
        val original = toolPairHistory()
        val compacted = listOf(
            AgentMessage.UserMessage(id = "marker", content = CONTEXT_COMPACTION_MARKER),
            AgentMessage.AssistantMessage(id = "summary", content = "summary")
        )
        val forceCalls = mutableListOf<Boolean>()
        val modelRequests = mutableListOf<List<AgentMessage>>()
        stubCompactorAnswer { force, messages, _ ->
            forceCalls += force
            if (force) CompactionResult(compacted, compacted = true)
            else CompactionResult(messages, compacted = false)
        }
        every {
            provider.completeStream(any(), capture(modelRequests), any(), any(), any())
        } returnsMany listOf(
            flowOf(
                AIStreamChunk.Final(
                    AIResponse(content = "", stopReason = "model_context_window_exceeded")
                )
            ),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(toolHistoryContext(original))

        assertEquals(1, forceCalls.count { it })
        assertEquals(2, modelRequests.size)
        assertEquals(appendedRequest(original), modelRequests.first())
        assertEquals(compacted, modelRequests.last())
        assertTrue(events.none { it is AgentEvent.Failed })
    }

    @Test
    fun streamOverflowCompactionFailureKeepsContextErrorCodeAndOriginalHistory() = runTest {
        val original = toolPairHistory()
        val receivedMessages = mutableListOf<List<AgentMessage>>()
        val modelRequests = mutableListOf<List<AgentMessage>>()
        stubCompactorAnswer { force, messages, emitFailure ->
            receivedMessages += messages
            if (force) {
                emitFailure("overflow summary failed")
                CompactionResult(messages, compacted = false)
            } else {
                CompactionResult(messages, compacted = false)
            }
        }
        every {
            provider.completeStream(any(), capture(modelRequests), any(), any(), any())
        } returns flowOf(
            AIStreamChunk.Final(
                AIResponse(
                    content = "",
                    stopReason = "model_context_window_exceeded",
                    stopDetail = "input tokens exceed window"
                )
            )
        )

        val events = collectEvents(toolHistoryContext(original))
        val failed = events.filterIsInstance<AgentEvent.Failed>().single()

        assertEquals("model_context_window_exceeded", failed.reasonCode)
        assertTrue(failed.error.orEmpty().contains("overflow summary failed"))
        assertTrue(failed.error.orEmpty().contains("input tokens exceed window"))
        assertEquals(1, modelRequests.size)
        assertEquals(appendedRequest(original), receivedMessages.last())
        assertToolPairComplete(receivedMessages.last())
    }

    @Test
    fun exceptionOverflowCompactionFailurePreservesErrorCodeAndOriginalError() = runTest {
        val original = toolPairHistory()
        val receivedMessages = mutableListOf<List<AgentMessage>>()
        stubCompactorAnswer { force, messages, emitFailure ->
            receivedMessages += messages
            if (force) {
                emitFailure("exception summary failed")
                CompactionResult(messages, compacted = false)
            } else {
                CompactionResult(messages, compacted = false)
            }
        }
        every {
            provider.completeStream(any(), any(), any(), any(), any())
        } returns flow { throw RuntimeException("context_length_exceeded") }

        val events = collectEvents(toolHistoryContext(original))
        val failed = events.filterIsInstance<AgentEvent.Failed>().single()

        assertEquals("model_context_window_exceeded", failed.reasonCode)
        assertTrue(failed.error.orEmpty().contains("context_length_exceeded"))
        assertTrue(failed.error.orEmpty().contains("exception summary failed"))
        assertEquals(appendedRequest(original), receivedMessages.last())
        assertToolPairComplete(receivedMessages.last())
        io.mockk.coVerify(exactly = 1) {
            provider.completeStream(any(), any(), any(), any(), any())
        }
    }

    @Test
    fun toolBatchResultsAreAssembledBeforeNextCompactionAndModelRequest() = runTest {
        val toolCall = ToolCall("call-1", "readFile", emptyMap())
        val compactedInputs = mutableListOf<List<AgentMessage>>()
        val modelRequests = mutableListOf<List<AgentMessage>>()
        stubCompactorAnswer { _, messages, _ ->
            compactedInputs += messages
            CompactionResult(messages, compacted = false)
        }
        every {
            provider.completeStream(any(), capture(modelRequests), any(), any(), any())
        } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(toolCall)))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        collectEvents()

        assertEquals(2, modelRequests.size)
        val secondCompactionInput = compactedInputs.last()
        assertTrue(secondCompactionInput.any { it is AgentMessage.ToolResultMessage })
        assertToolPairComplete(secondCompactionInput)
        assertToolPairComplete(modelRequests.last())
    }

    @Test
    fun turnPersistenceReceivesReasoningTtfbCacheWriteAndRetryStats() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        val recorded = mutableListOf<LlmCallStats>()
        val persistence = object : TurnPersistence by TurnPersistence.Noop {
            override suspend fun recordLlmCall(stats: LlmCallStats) {
                recorded += stats
            }
        }
        val turn = WorkflowTurnContext(
            runId = "run",
            sessionRef = SessionRef.Room("session"),
            providerId = "provider",
            model = "model",
            workflowState = null,
            permissionMode = com.aicode.feature.agent.domain.model.AgentMode.BUILD,
            persistence = persistence
        )
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.UNKNOWN)))
            now = 1_042L
            emit(AIStreamChunk.Final(AIResponse(
                content = "done",
                inputTokens = 10,
                outputTokens = 5,
                cachedInputTokens = 2,
                cacheCreationTokens = 4
            )))
        }

        collectEvents(context.copy(sessionId = "session", reasoningEffort = "high", turn = turn))

        val stats = recorded.single()
        assertEquals("high", stats.reasoningEffort)
        assertEquals("effort=high", stats.reasoningWire)
        assertEquals(42, stats.ttfbMillis)
        assertEquals(4, stats.cacheCreationTokens)
        assertEquals(1, stats.retryCount)
    }

    @Test
    fun retryAndKeySwitchKeepResponseIdWhileResettingAccumulatedContent() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returns flowOf(
            AIStreamChunk.ReasoningDelta("old thinking"),
            AIStreamChunk.TextDelta("old text"),
            AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.UNKNOWN)),
            AIStreamChunk.ReasoningDelta("retry thinking"),
            AIStreamChunk.TextDelta("retry text"),
            AIStreamChunk.KeySwitched(2, 2),
            AIStreamChunk.ReasoningDelta("final thinking"),
            AIStreamChunk.TextDelta("final text"),
            AIStreamChunk.Final(AIResponse("final text"))
        )

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()
        val textDeltas = events.filterIsInstance<AgentEvent.AssistantDelta>()
        val reasoningDeltas = events.filterIsInstance<AgentEvent.ReasoningDelta>()

        assertEquals(listOf("old text", "retry text", "final text"), textDeltas.map { it.accumulated })
        assertEquals(listOf("old thinking", "retry thinking", "final thinking"), reasoningDeltas.map { it.accumulated })
        assertTrue(textDeltas.all { it.messageId == response.messageId })
        assertTrue(reasoningDeltas.all { it.messageId == response.messageId })
        assertEquals("final text", response.content)
        assertEquals("final thinking", response.reasoning)
        assertEquals(1, events.filterIsInstance<AgentEvent.Retrying>().size)
        assertEquals(1, events.filterIsInstance<AgentEvent.KeySwitched>().size)
    }

    @Test
    fun cancellationDuringModelStreamPropagatesWithoutWorkflowFailureEvents() = runTest {
        val streamStarted = kotlinx.coroutines.CompletableDeferred<Unit>()
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            streamStarted.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        }

        val events = mutableListOf<AgentEvent>()
        val job = launch {
            workflow.executeEvents("request", context, emptyList()).collect { events.add(it) }
        }
        streamStarted.await()
        job.cancel()
        job.join()

        assertTrue(events.none { it is AgentEvent.Failed || it is AgentEvent.Completed })
    }

    @Test
    fun interruptedResponsePersistsPartialTextAndReasoningWithStreamId() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            emit(AIStreamChunk.TextDelta("partial text"))
            throw IllegalStateException("connection lost")
        }

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()

        assertEquals("partial text", response.content)
        assertEquals("partial thinking", response.reasoning)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.AssistantDelta>().single().messageId)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.ReasoningDelta>().single().messageId)
        assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
    }

    @Test
    fun accumulatorDoesNotMaterializeTextOrReasoningWithinTheThrottleWindow() = runTest {
        var now = 1_000L
        // StreamAccumulator 经 WorkflowClock 取单调时间；注入读取可变 now 的可控时钟，
        // 替代旧的 SystemClock 静态桩（生产默认实现才委托 SystemClock）。
        val clock = object : WorkflowClock {
            override fun nowMs(): Long = now
            override fun elapsedRealtimeMs(): Long = now
        }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StatefulAgentWorkflow.StreamAccumulator(
            callStartElapsed = now,
            responseMessageId = "response",
            materialize = { materializations++; it.toString() },
            emit = { events.add(it) },
            clock = clock
        )

        stream.onChunk(AIStreamChunk.TextDelta("a"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("r"))
        assertEquals(2, materializations)
        repeat(59) {
            now++
            stream.onChunk(AIStreamChunk.TextDelta("b"))
            stream.onChunk(AIStreamChunk.ReasoningDelta("s"))
        }
        assertEquals(2, materializations)
        assertEquals(2, events.size)

        now = 1_060
        stream.onChunk(AIStreamChunk.TextDelta("c"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("t"))
        assertEquals(4, materializations)
        assertEquals("a" + "b".repeat(59) + "c", events.filterIsInstance<AgentEvent.AssistantDelta>().last().accumulated)
        assertEquals("r" + "s".repeat(59) + "t", events.filterIsInstance<AgentEvent.ReasoningDelta>().last().accumulated)
        stream.flush()
        assertEquals(4, materializations)
    }

    @Test
    fun finalFlushMaterializesOnlyDirtyBuffersInTextThenReasoningOrder() = runTest {
        var now = 1_000L
        // 可控单调时钟：测试通过 now++ 驱动 60ms 节流窗口，避免真实系统时钟不确定性。
        val clock = object : WorkflowClock {
            override fun nowMs(): Long = now
            override fun elapsedRealtimeMs(): Long = now
        }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StatefulAgentWorkflow.StreamAccumulator(
            now,
            "response",
            materialize = { materializations++; it.toString() },
            emit = { events.add(it) },
            clock = clock
        )
        stream.onChunk(AIStreamChunk.TextDelta("a"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("r"))
        now++
        stream.onChunk(AIStreamChunk.ReasoningDelta("s"))
        stream.onChunk(AIStreamChunk.TextDelta("b"))
        stream.onChunk(AIStreamChunk.Final(AIResponse("ab")))
        assertEquals(2, materializations)
        stream.flush()
        assertEquals(4, materializations)
        assertEquals(AgentEvent.AssistantDelta("ab", "response"), events[2])
        assertEquals(AgentEvent.ReasoningDelta("rs", "response"), events[3])
        stream.flush()
        assertEquals(4, materializations)
        assertEquals("ab", stream.finalResponse?.content)
    }

    @Test
    fun retryAndKeySwitchDiscardDirtyBuffersWithoutMaterializingThem() = runTest {
        var now = 1_000L
        // 可控单调时钟：测试通过 now++ 驱动 60ms 节流窗口，避免真实系统时钟不确定性。
        val clock = object : WorkflowClock {
            override fun nowMs(): Long = now
            override fun elapsedRealtimeMs(): Long = now
        }
        var materializations = 0
        val events = mutableListOf<AgentEvent>()
        val stream = StatefulAgentWorkflow.StreamAccumulator(
            now,
            "response",
            materialize = { materializations++; it.toString() },
            emit = { events.add(it) },
            clock = clock
        )
        stream.onChunk(AIStreamChunk.TextDelta("old"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("old reasoning"))
        now++
        stream.onChunk(AIStreamChunk.TextDelta(" discarded"))
        stream.onChunk(AIStreamChunk.ReasoningDelta(" discarded"))
        stream.onChunk(AIStreamChunk.Retrying(1, 3, RetryErrorInfo(RetryErrorKind.UNKNOWN)))
        stream.flush()
        assertEquals(2, materializations)
        assertTrue(stream.text.isEmpty())
        assertTrue(stream.reasoning.isEmpty())
        stream.onChunk(AIStreamChunk.TextDelta("retry"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("retry reasoning"))
        now++
        stream.onChunk(AIStreamChunk.TextDelta(" discarded"))
        stream.onChunk(AIStreamChunk.ReasoningDelta(" discarded"))
        stream.onChunk(AIStreamChunk.KeySwitched(2, 2))
        stream.flush()
        assertEquals(4, materializations)
        stream.onChunk(AIStreamChunk.TextDelta("final"))
        stream.onChunk(AIStreamChunk.ReasoningDelta("final reasoning"))
        stream.flush()
        assertEquals(6, materializations)
        assertEquals(listOf("old", "retry", "final"), events.filterIsInstance<AgentEvent.AssistantDelta>().map { it.accumulated })
        assertEquals(listOf("old reasoning", "retry reasoning", "final reasoning"), events.filterIsInstance<AgentEvent.ReasoningDelta>().map { it.accumulated })
        assertEquals(1, stream.retryAttempts)
    }

    @Test
    fun interruptedResponseUsesDirtyWindowTextAndReasoningForPartialPersistence() = runTest {
        var now = 1_000L
        every { SystemClock.elapsedRealtime() } answers { now }
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            emit(AIStreamChunk.TextDelta("partial text"))
            now++
            emit(AIStreamChunk.ReasoningDelta(" tail"))
            emit(AIStreamChunk.TextDelta(" tail"))
            throw IllegalStateException("connection lost")
        }
        val events = collectEvents()
        val partial = events.filterIsInstance<AgentEvent.AssistantText>().single()
        assertEquals("partial text tail", partial.content)
        assertEquals("partial thinking tail", partial.reasoning)
        assertEquals("partial text", events.filterIsInstance<AgentEvent.AssistantDelta>().single().accumulated)
        assertEquals("partial thinking", events.filterIsInstance<AgentEvent.ReasoningDelta>().single().accumulated)
    }

    @Test
    fun interruptedReasoningOnlyResponsePersistsWithStreamId() = runTest {
        every { provider.completeStream(any(), any(), any(), any()) } returns flow {
            emit(AIStreamChunk.ReasoningDelta("partial thinking"))
            throw IllegalStateException("connection lost")
        }

        val events = collectEvents()
        val response = events.filterIsInstance<AgentEvent.AssistantText>().single()

        assertEquals("", response.content)
        assertEquals("partial thinking", response.reasoning)
        assertEquals(response.messageId, events.filterIsInstance<AgentEvent.ReasoningDelta>().single().messageId)
        assertTrue(events.none { it is AgentEvent.AssistantDelta })
        assertEquals(1, events.filterIsInstance<AgentEvent.Failed>().size)
    }

    @Test
    fun exitingPlanWithTurnContextSyncsPermissionModeToAutoForSubsequentBash() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult()

        val planTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { planTool.name } returns "planMode"
        coEvery { planTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("exited"))

        val bashTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        every { tools.getTool("planMode") } returns planTool
        every { tools.getTool("Bash") } returns bashTool
        coEvery {
            planApprovalManager.awaitApproval(any(), any())
        } returns com.aicode.feature.agent.domain.tool.mode.PlanApprovalChoice.APPROVE

        val evaluatedModes = mutableListOf<com.aicode.feature.agent.domain.model.AgentMode>()
        // 捕获第 4 参 mode（6 参重载：tool, name, args, mode, project, taskKey）；
        // 模式同步/回滚语义未变，仅适配新增的 project/taskKey 实参。
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes), any(), any()) } answers {
            val mode = arg<com.aicode.feature.agent.domain.model.AgentMode>(3)
            if (mode == com.aicode.feature.agent.domain.model.AgentMode.PLAN) {
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.DENY,
                    emptyList(),
                    denyReason = "denied in plan"
                )
            } else {
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                    emptyList()
                )
            }
        }

        val exitArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("exit"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("ready")
        )
        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c2", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.aicode.feature.agent.domain.model.AgentMode.PLAN,
            modeBeforePlan = com.aicode.feature.agent.domain.model.AgentMode.AUTO,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.aicode.feature.agent.domain.model.AgentMode.PLAN,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
        assertEquals(listOf(com.aicode.feature.agent.domain.model.AgentMode.AUTO), evaluatedModes)
        assertTrue(finished.none { it.isError })
    }

    @Test
    fun pendingManualModeChangeToAutoSyncsTurnPermissionBeforeRequestPermission() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        every { eventInjector.inject(any(), any()) } answers { firstArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult()

        val bashTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))
        every { tools.getTool("Bash") } returns bashTool

        val pendingModeChange = com.aicode.feature.agent.domain.notification.PendingNotification(
            kind = com.aicode.feature.agent.domain.notification.AgentNotificationKind.MODE_CHANGE,
            sourceId = "user",
            title = "AUTO",
            outcome = com.aicode.feature.agent.domain.notification.NotificationOutcome.COMPLETED,
            newMode = com.aicode.feature.agent.domain.model.AgentMode.AUTO,
            seq = 1L
        )
        every { notificationCenter.peek("sess-1") } returns listOf(pendingModeChange)

        val evaluatedModes = mutableListOf<com.aicode.feature.agent.domain.model.AgentMode>()
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes), any(), any()) } returns
            com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                emptyList()
            )

        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.aicode.feature.agent.domain.model.AgentMode.PLAN,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.aicode.feature.agent.domain.model.AgentMode.PLAN,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>().single()
        assertEquals(listOf(com.aicode.feature.agent.domain.model.AgentMode.AUTO), evaluatedModes)
        assertTrue(!finished.isError)
        io.mockk.verify(exactly = 1) { notificationCenter.ack("sess-1", listOf(1L)) }
    }

    @Test
    fun rejectedPlanExitRollsBackPermissionModeToPlanAndPreservesModeBeforePlan() = runTest {
        every { prompts.resolvePrompt(any()) } returns ""
        every { outputStore.process(any(), any(), any()) } answers { thirdArg() }
        coEvery { hooks.beforeToolCall(any(), any(), any(), any(), any(), any(), any(), any()) } returns
            com.aicode.feature.plugin.runtime.ToolBeforeHookResult()

        val planTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { planTool.name } returns "planMode"
        coEvery { planTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        val bashTool = mockk<com.aicode.feature.agent.domain.tool.AgentTool>(relaxed = true)
        every { bashTool.name } returns "Bash"
        coEvery { bashTool.executeWithContext(any(), any()) } returns
            com.aicode.feature.agent.domain.tool.ToolResult.Success(kotlinx.serialization.json.JsonPrimitive("ok"))

        every { tools.getTool("planMode") } returns planTool
        every { tools.getTool("Bash") } returns bashTool
        coEvery {
            planApprovalManager.awaitApproval(any(), any())
        } returnsMany listOf(
            com.aicode.feature.agent.domain.tool.mode.PlanApprovalChoice.REFINE,
            com.aicode.feature.agent.domain.tool.mode.PlanApprovalChoice.APPROVE
        )

        val evaluatedModes = mutableListOf<com.aicode.feature.agent.domain.model.AgentMode>()
        // 捕获第 4 参 mode（6 参重载：tool, name, args, mode, project, taskKey）；
        // 模式同步/回滚语义未变，仅适配新增的 project/taskKey 实参。
        coEvery { policy.evaluate(bashTool, "Bash", any(), capture(evaluatedModes), any(), any()) } answers {
            val mode = arg<com.aicode.feature.agent.domain.model.AgentMode>(3)
            if (mode == com.aicode.feature.agent.domain.model.AgentMode.PLAN) {
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.DENY,
                    emptyList(),
                    denyReason = "denied in plan"
                )
            } else {
                com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.EvalResult(
                    com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine.Verdict.ALLOW,
                    emptyList()
                )
            }
        }

        val enterArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("enter"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("plan")
        )
        val exitArgs = mapOf(
            "action" to kotlinx.serialization.json.JsonPrimitive("exit"),
            "reason" to kotlinx.serialization.json.JsonPrimitive("ready")
        )
        val bashArgs = mapOf("command" to kotlinx.serialization.json.JsonPrimitive("ls"))
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c1", "planMode", enterArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c2", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c3", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c4", "planMode", exitArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("", toolCalls = listOf(ToolCall("c5", "Bash", bashArgs))))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val runContext = context.copy(
            sessionId = "sess-1",
            mode = com.aicode.feature.agent.domain.model.AgentMode.AUTO,
            turn = WorkflowTurnContext(
                runId = "run-1",
                sessionRef = SessionRef.Room("sess-1"),
                providerId = null,
                model = null,
                workflowState = null,
                permissionMode = com.aicode.feature.agent.domain.model.AgentMode.AUTO,
                persistence = TurnPersistence.Noop
            )
        )

        val events = collectEvents(runContext)
        val finished = events.filterIsInstance<AgentEvent.ToolCallFinished>()
        assertEquals(
            listOf(
                com.aicode.feature.agent.domain.model.AgentMode.PLAN,
                com.aicode.feature.agent.domain.model.AgentMode.AUTO
            ),
            evaluatedModes
        )
        assertTrue(finished.first { it.id == "c3" }.isError)
        assertTrue(!finished.first { it.id == "c5" }.isError)
    }
}
