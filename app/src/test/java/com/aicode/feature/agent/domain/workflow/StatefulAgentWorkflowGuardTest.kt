package com.aicode.feature.agent.domain.workflow

import android.os.SystemClock
import com.aicode.feature.agent.data.local.entity.AgentContinuationRecordEntity
import com.aicode.feature.agent.domain.audit.ContinuationReason
import com.aicode.feature.agent.domain.audit.StopReason
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.agent.domain.model.AgentMessage

import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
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
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 审计 G3 / G7：无进展空转终止与预算护栏的工作流级回归测试。
 * 复用 [StatefulAgentWorkflowTest] 的 mockk + runTest harness；既有构造函数 mock
 * （sideEffectLedger、auditPersistence 等 relaxed mock）保持不变。
 */
class StatefulAgentWorkflowGuardTest {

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
        clock: WorkflowClock = WorkflowClock.SystemDefault,
        maxStateChars: Int = 200_000,
    ): StatefulAgentWorkflow =
        StatefulAgentWorkflow(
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
            clock = clock,
            maxStateChars = maxStateChars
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
        testWorkflow: StatefulAgentWorkflow = workflow,
        @Suppress("UNUSED_PARAMETER") extraDiagnostics: () -> String = { "" }
    ): List<AgentEvent> {
        val events = mutableListOf<AgentEvent>()
        testWorkflow.executeEvents("request", runContext, emptyList()).collect { event ->
            events.add(event)
            when (event) {
                is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                is AgentEvent.ToolCallFinished -> event.persisted?.complete(Unit)
                else -> Unit
            }
        }
        return events
    }

    // ---- 场景 2：连续无新事实 / 动作 / 证据 → NO_PROGRESS 终止 ----

    @Test
    fun repeatedIdenticalToolCallsTerminateWithNoProgressCode() = runTest {
        val toolCall = ToolCall("call", "readFile", emptyMap())
        coEvery { metadata.resolve(any(), any(), any()) } returns
            ModelMetadata(id = "model", contextTokens = 10_000_000)
        val noProgressWorkflow = buildWorkflow(
            clock = WorkflowClock.SystemDefault,
            maxStateChars = 10_000_000
        )
        every { provider.completeStream(any(), any(), any(), any(), any()) } returns flowOf(
            AIStreamChunk.Final(AIResponse("", toolCalls = listOf(toolCall)))
        )
        val auditRecords = mutableListOf<AgentContinuationRecordEntity>()
        coEvery { auditPersistence.persistContinuationRecord(any()) } answers {
            auditRecords += firstArg<AgentContinuationRecordEntity>()
        }

        val events = collectEvents(
            runContext = context.copy(sessionId = "session"),
            testWorkflow = noProgressWorkflow,
            extraDiagnostics = {
                "audits=${auditRecords.map {
                    "iteration=${it.iteration}, reason=${it.reasonCode}, terminal=${it.terminalReasonCode}, budget=${it.budgetSnapshotJson}"
                }}"
            }
        )
        val failed = events.filterIsInstance<AgentEvent.Failed>()

        assertEquals(1, failed.size)
        assertEquals(StopReason.NO_PROGRESS_CODE, failed.single().reasonCode)
    }

    // ---- 场景 7：硬预算护栏（token 口径）；状态字符仅触发压缩/审计 ----

    @Test
    fun cumulativeTokenOverflowTerminatesWithBudgetExceededCodeAndSnapshotRecord() = runTest {
        val persisted = mutableListOf<AgentContinuationRecordEntity>()
        coEvery { auditPersistence.persistContinuationRecord(any()) } answers {
            persisted.add(firstArg())
        }

        val toolCall = ToolCall("call", "readFile", emptyMap())
        every { provider.completeStream(any(), any(), any(), any()) } returnsMany listOf(
            flowOf(
                AIStreamChunk.Final(
                    AIResponse(
                        "working",
                        toolCalls = listOf(toolCall),
                        inputTokens = 1_500_000,
                        outputTokens = 600_000
                    )
                )
            ),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(context.copy(sessionId = "session"))
        val failed = events.filterIsInstance<AgentEvent.Failed>()

        assertEquals(1, failed.size)
        assertEquals(StopReason.BUDGET_EXCEEDED_CODE, failed.single().reasonCode)

        val terminal = persisted.lastOrNull { it.terminalReasonCode == StopReason.BUDGET_EXCEEDED_CODE }
        assertNotNull(terminal)
        assertEquals(ContinuationReason.PLAIN_CONTINUATION.code, terminal!!.reasonCode)
        assertTrue(terminal.budgetSnapshotJson!!.contains("inputTokens"))
        assertTrue(terminal.budgetSnapshotJson!!.contains("outputTokens"))
    }

    @Test
    fun oversizedStateHistoryTriggersCompactionAndContinuesWithStateCharsAudit() = runTest {
        val persisted = mutableListOf<AgentContinuationRecordEntity>()
        coEvery { auditPersistence.persistContinuationRecord(any()) } answers {
            persisted.add(firstArg())
        }

        val longHistory = listOf(
            AgentMessage.UserMessage(content = "a".repeat(250_000))
        )
        val compactedHistory = listOf(
            AgentMessage.UserMessage(id = "marker", content = com.aicode.feature.agent.domain.model.CONTEXT_COMPACTION_MARKER),
            AgentMessage.AssistantMessage(id = "summary", content = "summary")
        )
        val toolCall = ToolCall("call", "readFile", emptyMap())
        val forceCalls = mutableListOf<Boolean>()
        val modelRequests = mutableListOf<List<AgentMessage>>()
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            val messages = arg<List<AgentMessage>>(0)
            val force = arg<Boolean>(3)
            forceCalls += force
            if (force) {
                CompactionResult(compactedHistory, compacted = true)
            } else {
                CompactionResult(messages, compacted = false)
            }
        }
        every {
            provider.completeStream(any(), capture(modelRequests), any(), any(), any())
        } returnsMany listOf(
            flowOf(AIStreamChunk.Final(AIResponse("working", toolCalls = listOf(toolCall)))),
            flowOf(AIStreamChunk.Final(AIResponse("done")))
        )

        val events = collectEvents(context.copy(sessionId = "session", history = longHistory))
        val failed = events.filterIsInstance<AgentEvent.Failed>()

        assertTrue(failed.isEmpty())
        assertEquals(true, forceCalls.first())
        assertTrue(forceCalls.drop(1).none { it })
        assertEquals(2, modelRequests.size)
        assertEquals(compactedHistory, modelRequests.first())

        val secondRequest = modelRequests.last()
        val toolResultIndex = secondRequest.indexOfLast { it is AgentMessage.ToolResultMessage }
        assertTrue(toolResultIndex > 0)
        val toolResult = secondRequest[toolResultIndex] as AgentMessage.ToolResultMessage
        val precedingAssistant = secondRequest[toolResultIndex - 1] as AgentMessage.AssistantMessage
        assertTrue(precedingAssistant.toolCalls.any { it.id == toolResult.id })
        assertTrue(events.any { it is AgentEvent.Completed })

        // 250_000 字符历史 + 本次 "request" 用户消息；字符数仍作为审计快照落库。
        assertTrue(
            persisted.any {
                it.budgetSnapshotJson?.contains("\"stateChars\":250007") == true
            }
        )
        assertTrue(
            persisted.none {
                it.terminalReasonCode == StopReason.BUDGET_EXCEEDED_CODE
            }
        )
    }

    @Test
    fun oversizedStateHistoryCompactionFailureContinuesWhenTokenBudgetAllows() = runTest {
        val longHistory = listOf(
            AgentMessage.UserMessage(content = "a".repeat(250_000))
        )
        val forceCalls = mutableListOf<Boolean>()
        val modelRequests = mutableListOf<List<AgentMessage>>()
        coEvery {
            compactor.compactIfNeeded(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } coAnswers {
            forceCalls += arg<Boolean>(3)
            val messages = arg<List<AgentMessage>>(0)
            val onEvent = arg<suspend (AgentEvent) -> Unit>(8)
            onEvent(AgentEvent.CompactionFailed("state summary unavailable"))
            CompactionResult(messages, compacted = false)
        }
        every {
            provider.completeStream(any(), capture(modelRequests), any(), any(), any())
        } returns flowOf(AIStreamChunk.Final(AIResponse("done")))

        val events = collectEvents(context.copy(sessionId = "session", history = longHistory))

        assertEquals(listOf(true), forceCalls)
        assertEquals(1, modelRequests.size)
        assertTrue(events.any { it is AgentEvent.CompactionFailed })
        assertTrue(events.none { it is AgentEvent.Failed })
    }

    // ---- §4-5：运行时长超限 → BUDGET_EXCEEDED（注入可控时钟推进超过 MAX_RUN_DURATION_MS） ----

    /**
     * 测试用可控时钟：首次 [nowMs] 返回基线（运行起点），之后返回超过 MAX_RUN_DURATION_MS 的值，
     * 使预算护栏在首个 CallLlm 边界判定 `elapsedMs > 阈值` 成立。生产默认 [WorkflowClock.SystemDefault]。
     */
    private class AdvancingClock : WorkflowClock {
        private var nowCalls = 0
        override fun nowMs(): Long {
            nowCalls++
            return if (nowCalls == 1) 0L else 10L * 60L * 1_000L + 1_000L
        }
        override fun elapsedRealtimeMs(): Long = 0L
    }

    @Test
    fun runDurationOverrunTerminatesWithBudgetExceededCode() = runTest {
        // 生产阈值 MAX_RUN_DURATION_MS = 10 分钟；判定条件 elapsedMs > 阈值（严格大于）。
        val timedWorkflow = buildWorkflow(AdvancingClock())
        val persisted = mutableListOf<AgentContinuationRecordEntity>()
        coEvery { auditPersistence.persistContinuationRecord(any()) } answers {
            persisted.add(firstArg())
        }

        val events = mutableListOf<AgentEvent>()
        timedWorkflow.executeEvents("request", context.copy(sessionId = "session"), emptyList()).collect { event ->
            events.add(event)
            when (event) {
                is AgentEvent.AssistantText -> event.persisted?.complete(Unit)
                is AgentEvent.ToolCallFinished -> event.persisted?.complete(Unit)
                else -> Unit
            }
        }
        val failed = events.filterIsInstance<AgentEvent.Failed>()

        assertEquals(1, failed.size)
        assertEquals(StopReason.BUDGET_EXCEEDED_CODE, failed.single().reasonCode)
        val terminal = persisted.lastOrNull { it.terminalReasonCode == StopReason.BUDGET_EXCEEDED_CODE }
        assertNotNull(terminal)
        assertTrue(terminal!!.budgetSnapshotJson!!.contains("elapsedMs"))
    }
}
