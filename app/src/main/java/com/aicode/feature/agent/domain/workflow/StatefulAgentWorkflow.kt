package com.aicode.feature.agent.domain.workflow

import android.content.Context
import android.util.Base64
import com.aicode.R
import com.aicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import com.aicode.feature.agent.data.local.dao.LlmCallRecordDao
import com.aicode.feature.agent.data.local.entity.LlmCallRecordEntity
import com.aicode.feature.agent.domain.model.AgentContext
import com.aicode.feature.plugin.runtime.PermissionReviewDecision
import com.aicode.feature.plugin.runtime.PluginHookDispatcher
import com.aicode.feature.plugin.runtime.ToolDelegation
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.model.AgentMode
import com.aicode.feature.agent.domain.notification.AgentEventInjector
import com.aicode.feature.agent.domain.notification.AgentNotificationCenter
import com.aicode.feature.agent.domain.notification.AgentNotificationKind
import com.aicode.feature.agent.domain.notification.PendingNotification
import com.aicode.feature.agent.domain.session.SessionUseCase
import com.aicode.feature.agent.domain.session.MessagePersistenceUseCase
import com.aicode.feature.agent.domain.session.AgentAuditPersistenceUseCase
import com.aicode.feature.agent.domain.checkpoint.CheckpointManager
import com.aicode.feature.agent.data.local.entity.AgentContinuationRecordEntity
import com.aicode.feature.agent.domain.audit.AgentStatePackage
import com.aicode.feature.agent.domain.audit.AgentStatePackageBuilder
import com.aicode.feature.agent.domain.audit.ContinuationReason
import com.aicode.feature.agent.domain.audit.ExternalObservationGuard
import com.aicode.feature.agent.domain.audit.ReplayDecision
import com.aicode.feature.agent.domain.audit.SideEffectHasher
import com.aicode.feature.agent.domain.audit.SideEffectLedger
import com.aicode.feature.agent.domain.audit.SideEffectNatureClassifier
import com.aicode.feature.agent.domain.audit.SideEffectRecord
import com.aicode.feature.agent.domain.audit.SideEffectStatus
import com.aicode.feature.agent.domain.audit.StopReason
import com.aicode.feature.agent.domain.audit.ToolNature
import com.aicode.feature.agent.domain.model.GoalStatus
import com.aicode.feature.agent.domain.tool.ToolDependencyScheduler
import com.aicode.feature.character.domain.ActiveCharacterRepository
import com.aicode.feature.agent.domain.permission.PermissionChoice
import com.aicode.feature.agent.domain.permission.PermissionScope
import com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine
import com.aicode.feature.agent.domain.prompt.SystemPromptProvider
import com.aicode.feature.agent.domain.model.id
import com.aicode.feature.agent.domain.provider.AIProvider
import com.aicode.feature.agent.domain.provider.AIResponse
import com.aicode.feature.agent.domain.provider.AIStreamChunk
import com.aicode.feature.agent.domain.provider.ThinkingSignatureInvalidException
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.StreamingAgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.mode.PlanApprovalChoice
import com.aicode.feature.agent.domain.tool.mode.PlanApprovalManager
import com.aicode.feature.agent.domain.tool.ToolPermissionManager
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolRegistry
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.agent.domain.tool.ToolOutputStore
import com.aicode.feature.agent.domain.tool.ToolStreamEvent
import com.aicode.feature.agent.domain.tool.modelToolResultText
import com.aicode.feature.agent.domain.tool.toTransportString
import com.aicode.feature.agent.presentation.AgentAttachment
import com.aicode.feature.settings.data.remote.ModelMetadataService
import com.aicode.feature.settings.data.repository.CompactionModelSettingsRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.data.repository.TitleModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.agent.domain.provider.AnthropicAdapter
import com.aicode.feature.agent.domain.provider.GeminiAdapter
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.provider.StreamApiException
import com.aicode.feature.agent.domain.provider.clampedFrom
import com.aicode.feature.agent.domain.provider.reasoningPlanFor
import com.aicode.feature.agent.domain.provider.toReasoningCapability
import com.aicode.feature.agent.domain.provider.wireSummary
import com.aicode.feature.plugin.runtime.PluginProviderIds
import com.aicode.feature.settings.domain.model.ProviderType
import com.aicode.feature.settings.domain.model.ModelContextPolicy
import com.aicode.feature.settings.domain.model.ModelMetadata
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.settings.domain.service.ModelCostCalculator
import com.aicode.feature.workspace.domain.FileAccessProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject

/**
 * 阶段三重构 (完全版)：基于不可变状态 (Immutable State) 与 MVI 架构的 Agent 工作流引擎。
 * 通过定义明确的 AgentSessionState, AgentAction 与 AgentSideEffect，
 * 采用 Reducer 来进行状态扭转，将纯函数的业务逻辑与带有副作用的外部环境操作完全解耦。
 */
class StatefulAgentWorkflow @Inject constructor(
    private val toolRegistry: ToolRegistry,
    private val aiProviderRepository: AIProviderRepository,
    private val providerFactory: ProviderInstanceFactory,
    private val promptProvider: SystemPromptProvider,
    private val permissionManager: ToolPermissionManager,
    private val policyEngine: ToolPermissionPolicyEngine,
    private val contextCompactor: ContextCompactor,
    private val planApprovalManager: PlanApprovalManager,
    private val toolOutputStore: ToolOutputStore,
    private val modelMetadataService: ModelMetadataService,
    private val compactionModelSettingsRepository: CompactionModelSettingsRepository,
    private val titleModelSettingsRepository: TitleModelSettingsRepository,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val sessionUseCase: SessionUseCase,
    private val messagePersistenceUseCase: MessagePersistenceUseCase,
    private val checkpointManager: CheckpointManager,
    private val llmCallRecordDao: LlmCallRecordDao,
    private val agentNotificationCenter: AgentNotificationCenter,
    private val eventInjector: AgentEventInjector,
    private val fileAccess: FileAccessProvider,
    private val pluginHookDispatcher: PluginHookDispatcher,
    private val activeCharacterRepository: ActiveCharacterRepository,
    private val sideEffectLedger: SideEffectLedger,
    private val auditPersistence: AgentAuditPersistenceUseCase,
    @param:ApplicationContext private val appContext: Context,
    private val modelCostCalculator: ModelCostCalculator? = null,
    private val clock: WorkflowClock = WorkflowClock.SystemDefault,
    // 仅用于确定性测试夹具；生产默认值与 G7 阈值保持一致，不提供用户配置入口。
    private val stateBudgetSoftChars: Int = StateBudgetGuard.SOFT_STATE_CHARS,
    private val maxStateChars: Int = MAX_STATE_CHARS,
    private val maxWorkflowTurns: Int = MAX_WORKFLOW_TURNS
) : AgentWorkflow {

    private companion object {
        const val TAG = "StatefulAgentWorkflow"
        const val LIVE_TAIL_CHARS = 4_000
        const val PROGRESS_INTERVAL_MS = 250L
        /** 单次运行内允许的最大「模型回复 → 工具调用」轮次；超过即视为循环失控，终止流程。 */
        const val MAX_WORKFLOW_TURNS = 60

        // ---- G3 无进展空转守卫（与 MAX_WORKFLOW_TURNS 轮次上限相互独立） ----
        /** 连续多少轮没有新事实 / 新动作 / 新证据即终止；达到后终止码为 NO_PROGRESS。 */
        const val MAX_NO_PROGRESS_TURNS = 3

        // ---- G7 预算护栏（既有 token / 上下文压缩阈值与 Goal 预算之外，只补时间、状态大小、副作用风险口径） ----
        /** 单次运行最大时长（毫秒）：默认 10 分钟。 */
        const val MAX_RUN_DURATION_MS = 10L * 60L * 1_000L
        /** 累计输入 + 输出 token 上限（保守默认，防止失控循环耗尽额度）。 */
        const val MAX_CUMULATIVE_TOKENS = 2_000_000
        /** 状态大小上限：历史消息文本估算字符数。 */
        const val MAX_STATE_CHARS = 200_000
        /** 在途不可逆副作用数量上限。 */
        const val MAX_PENDING_IRREVERSIBLE = 8
        /** 终止原因详情落库截断长度；避免把长错误堆栈 / 大段正文写进会话表。 */
        const val MAX_STOP_REASON_DETAIL_CHARS = 500
        const val TITLE_GENERATOR_FILE = "agent/title-generator.md"
        const val TITLE_MAX_CHARS = 50
        const val COMMIT_GENERATOR_FILE = "agent/commit-generator.md"
        /** 模式提醒提示词：复用 prompts 目录文件（用户可自定义覆盖），切换时随消息注入而非进 system。 */
        const val MODE_REMINDER_PLAN_FILE = "agent/plan-mode.md"
        const val MODE_REMINDER_AUTO_FILE = "agent/auto-mode.md"
        const val MODE_REMINDER_EXPERT_FILE = "agent/expert-mode.md"
        val LEADING_COMMENT = Regex("(?s)^\\s*<!--.*?-->\\s*")
        /** 模型直出图片落盘目录（与 GenerateImageTool 保持一致）。 */
        const val GENERATED_IMAGE_DIR = "~/.aicode/generated-images"
        const val MAX_GENERATED_IMAGE_BYTES = 20L * 1024 * 1024
    }

    /**
     * 每会话「上次已注入模式提醒的模式」。模式提醒只在变化时注入，避免每轮把同一段文本
     * 重复拼到最新用户消息上——那样下一轮重建历史时该位置（Anthropic 缓存断点）内容不一致，
     * 会白白丢掉一段前缀缓存。进程内缓存，重启后首轮再注入一次（无害）。
     */
    private val lastInjectedMode = java.util.concurrent.ConcurrentHashMap<String, AgentMode>()

    /** 不可变状态树 */
    data class AgentSessionState(
        val messages: List<AgentMessage> = emptyList(),
        val iterations: Int = 0,
        val isFinished: Boolean = false,
        val error: String? = null,
        /** 错误类型码（如服务端 stop_reason），供 UI 换成本地化文案；null 表示直接展示 [error]。 */
        val errorCode: String? = null,
        /** 本批模型返回的 toolCalls（原始顺序，用于最后按序组装 tool 响应） */
        val batchToolCalls: List<ToolCall> = emptyList(),
        /** 待请求权限的 toolCall（逐个弹窗收集） */
        val pendingPermissionCalls: List<ToolCall> = emptyList(),
        /** 已批准、待并行执行的 toolCall */
        val approvedToolCalls: List<ToolCall> = emptyList(),
        /** 被策略/系统拒绝（非用户拒绝）的 tool 结果，key = toolCall.id */
        val rejectedToolResults: Map<String, ToolBatchResult> = emptyMap(),
        // ---- G3 无进展空转守卫状态 ----
        /** 连续无新事实 / 新动作 / 新证据的轮次；出现进展即清零。 */
        val noProgressStreak: Int = 0,
        /** 最近一轮工具结果文本指纹；变化视为产生新事实。 */
        val lastFactFingerprint: String? = null,
        /** 最近一轮工具动作签名（工具名 + 参数哈希排序）；变化视为产生新动作。 */
        val lastActionSignature: String? = null
    )

    /** 改变状态的动作 (Action) */
    sealed interface AgentAction {
        data class InitRequest(
            val initialMessages: List<AgentMessage>,
            /** 恢复 / 压缩等可恢复路径复用时携带的续段原因；首轮为 null（纯续段）。 */
            val continuationReason: ContinuationReason? = null
        ) : AgentAction
        data class LlmResponse(val response: AIResponse, val messageId: String) : AgentAction
        data class LlmError(val error: String, val reasonCode: String? = null) : AgentAction
        data class PermissionEvaluated(
            val toolCall: ToolCall,
            val approved: Boolean,
            val argsPreview: String,
            val denyReason: String = "用户拒绝执行该工具",
            val errorCode: String = StopReason.USER_REJECTED_CODE
        ) : AgentAction
        data class ToolBatchFinished(
            val results: List<ToolBatchResult>
        ) : AgentAction
    }

    private data class PermissionCheckResult(
        val approved: Boolean,
        val denyReason: String = "用户拒绝执行该工具",
        val errorCode: String = StopReason.USER_REJECTED_CODE
    )

    private data class ToolRunResult(
        val raw: String,
        val isError: Boolean,
        /** 仅 sendFile 等展示型工具：随结果附带的文件卡片元数据，供 UI 渲染，不回放进模型上下文。 */
        val attachments: List<AgentAttachment> = emptyList(),
        val images: List<AgentImage> = emptyList()
    )

    private data class LlmCallResult(
        val state: AgentSessionState,
        val baselineEstimate: Int,
        val baselineUsage: Int,
        val compactionAttemptFailed: Boolean,
        val overflowRecoveryAttempted: Boolean,
        val toolCalls: Int,
        val inputTokens: Int,
        val outputTokens: Int,
        /** 本次 LLM 调用预估费用（USD）；无单价按 0.0 计入累计预算快照。 */
        val costUsd: Double,
        val nextAction: AgentAction
    )

    /** 批量工具执行结果：携带 toolCall 元信息，供最后按原始顺序组装 ToolResultMessage。 */
    data class ToolBatchResult(
        val id: String,
        val toolName: String,
        val result: String,
        val isError: Boolean,
        /** 仅 sendFile 等展示型工具：随结果附带的文件卡片元数据，供 UI 渲染，不回放进模型上下文。 */
        val attachments: List<AgentAttachment> = emptyList(),
        val images: List<AgentImage> = emptyList()
    )

    /** 需要在外部环境中执行的副作用 (SideEffect) */
    sealed interface AgentSideEffect {
        /** 进入下一次 LLM 调用；[reason] 为本轮续段的结构化原因（审计 G2）。 */
        data class CallLlm(val reason: ContinuationReason, val callId: String? = null) : AgentSideEffect
        data class PersistUser(
            val message: AgentMessage.UserMessage,
            val reason: ContinuationReason,
            val iteration: Int
        ) : AgentSideEffect
        data class RequestPermission(val toolCall: ToolCall) : AgentSideEffect
        /** 批量并行执行已批准的工具；传入空列表表示本批无工具可执行，直接进入收尾。 */
        data class ExecuteToolBatch(val toolCalls: List<ToolCall>) : AgentSideEffect
        /** 整批取消（用户拒绝批次中某个调用）：补发已启动工具的完成事件，清理 UI「执行中」状态。 */
        data class CancelToolBatch(val toolCalls: List<ToolCall>) : AgentSideEffect
    }

    private suspend fun getEffectiveProvider(sessionId: String?): AIProvider {
        val config = resolveProviderConfig(sessionId)
            ?: throw IllegalStateException("当前会话未配置模型，请先选择一个模型")
        if (!config.hasUsableApiKey) throw IllegalStateException("「${config.name}」未填写 API Key")
        if (config.effectiveModel.isBlank()) throw IllegalStateException("「${config.name}」未选择模型")
        return createStandaloneProvider(config, sessionId)
    }

    private suspend fun getEffectiveProvider(context: AgentContext): AIProvider {
        val turn = context.turn
        val config = if (turn?.providerId.isNullOrBlank()) {
            resolveProviderConfig(context.sessionId)
        } else {
            val selected = findProviderConfig(turn.providerId!!)
            selected?.takeIf { it.isEnabled && it.hasUsableApiKey }
                ?.copy(selectedModel = turn.model?.takeIf { it.isNotBlank() } ?: selected.effectiveModel)
        } ?: throw IllegalStateException("当前会话未配置模型，请先选择一个模型")
        if (config.effectiveModel.isBlank()) throw IllegalStateException("「${config.name}」未选择模型")
        return createStandaloneProvider(config, context.sessionId)
    }

    /** 角色卡显式绑定的 provider/model；未绑定、提供商失效或模型不在列表时返回 null。 */
    private suspend fun resolveCardBoundConfig(sessionId: String?): AIProviderConfig? {
        val card = activeCharacterRepository.activeCard(sessionId) ?: return null
        val providerId = card.providerId?.takeIf { it.isNotBlank() } ?: return null
        val config = findProviderConfig(providerId) ?: return null
        if (!config.isEnabled || !config.hasUsableApiKey) return null
        val boundModel = card.model?.takeIf { it.isNotBlank() }
        if (boundModel != null && boundModel !in config.models) {
            FileLogger.w(TAG, "角色卡绑定模型不在提供商模型列表: cardId=${card.id} model=$boundModel")
            return null
        }
        FileLogger.i(TAG, "角色卡绑定模型生效: cardId=${card.id} providerId=$providerId model=${boundModel ?: config.effectiveModel}")
        return if (boundModel != null) config.copy(selectedModel = boundModel) else config
    }

    /**
     * 解析当前生效的 provider 配置：优先用 session 绑定的 providerId/model，其次角色卡绑定，
     * 最后回退全局 active provider。session 绑定的 provider 不存在或已禁用时回退全局，保证老会话与异常数据不中断。
     */
    private suspend fun resolveProviderConfig(sessionId: String?): AIProviderConfig? {
        if (sessionId != null) {
            val session = sessionUseCase.getSessionById(sessionId)
            val boundProviderId = session?.providerId
            val boundModel = session?.model
            if (!boundProviderId.isNullOrBlank()) {
                val config = findProviderConfig(boundProviderId)
                if (config == null && PluginProviderIds.isPluginId(boundProviderId)) {
                    throw IllegalStateException("插件提供商已被删除，或提供它的插件已停用/卸载，请重新选择模型")
                }
                if (config != null && config.isEnabled && config.hasUsableApiKey) {
                    // 绑定的模型可能已被移出该 provider 的模型列表，此时绑定失效、继续往下回退默认模型
                    if (boundModel.isNullOrBlank()) return config
                    if (boundModel in config.models) return config.copy(selectedModel = boundModel)
                }
            }
        }
        resolveCardBoundConfig(sessionId)?.let { return it }
        // 回退：新会话默认模型（主页空会话中选择后记忆）；未设置则返回 null，由调用方报错引导。
        val defaultProviderId = defaultModelSettingsRepository.getDefaultProviderId()
        val defaultModel = defaultModelSettingsRepository.getDefaultModel()
        if (defaultProviderId.isNotBlank() && defaultModel.isNotBlank()) {
            val config = findProviderConfig(defaultProviderId)
            if (config == null && PluginProviderIds.isPluginId(defaultProviderId)) {
                throw IllegalStateException("默认插件提供商已被删除，或提供它的插件已停用/卸载，请重新选择模型")
            }
            if (config != null && config.isEnabled && config.hasUsableApiKey && defaultModel in config.models) {
                return config.copy(selectedModel = defaultModel)
            }
        }
        return null
    }

    override suspend fun compactSession(sessionId: String, onEvent: suspend (AgentEvent) -> Unit): Boolean {
        val config = resolveProviderConfig(sessionId)
            ?: throw IllegalStateException("当前会话未配置模型，请先选择一个模型")
        if (!config.hasUsableApiKey) throw IllegalStateException("「${config.name}」未填写 API Key")
        if (config.effectiveModel.isBlank()) throw IllegalStateException("「${config.name}」未选择模型")
        val provider = createStandaloneProvider(config, sessionId)
        val history = messagePersistenceUseCase.buildHistory(sessionId, "__manual_compress__")
        if (history.size <= 2) return false
        val compactionProvider = resolveCompactionFallbackProvider(sessionId) ?: provider
        // 摘要仍用专用压缩模型（尊重用户选择），但保留最近消息的窗口预算按主聊天模型算，
        // 与自动压缩一致——否则小窗口的压缩模型会让手动压缩保留的最近上下文偏少。
        val result = contextCompactor.compactIfNeeded(history, compactionProvider, sessionId, force = true, windowProvider = provider, onEvent = onEvent)
        return result.compacted
    }

    /** 插件提供商注册后就是普通提供商记录，直接查仓库即可。 */
    private suspend fun findProviderConfig(id: String): AIProviderConfig? =
        aiProviderRepository.getProviderById(id)

    /**
     * 根据 [config] 创建一个全新的、独立的 [AIProvider] 实例。
     * [scopeId] 用于 Key 粘性与 AI 日志：主会话传会话 id，压缩等旁路请求沿用调用方作用域。
     */
    private suspend fun createStandaloneProvider(config: AIProviderConfig, scopeId: String?): AIProvider =
        providerFactory.create(config, scopeId)

    /** 核心 Reducer，接收旧状态与 Action，返回新状态以及触发的副作用列表 (纯函数) */
    private fun reduce(
        state: AgentSessionState,
        action: AgentAction
    ): Pair<AgentSessionState, List<AgentSideEffect>> {
        var newState = state
        val effects = mutableListOf<AgentSideEffect>()

        when (action) {
            is AgentAction.InitRequest -> {
                newState = state.copy(messages = action.initialMessages)
                effects.add(
                    AgentSideEffect.CallLlm(action.continuationReason ?: ContinuationReason.PLAIN_CONTINUATION)
                )
            }
            is AgentAction.LlmResponse -> {
                val assistantMsg = AgentMessage.AssistantMessage(
                    id = action.messageId,
                    content = action.response.content,
                    toolCalls = action.response.toolCalls,
                    reasoning = action.response.reasoning ?: "",
                    signature = action.response.signature ?: "",
                    thinkingBlocksJson = action.response.thinkingBlocksJson ?: "",
                    images = action.response.images,
                    inputTokens = action.response.inputTokens
                )
                val nextIterations = state.iterations + 1
                newState = state.copy(
                    messages = state.messages + assistantMsg,
                    iterations = nextIterations
                )

                if (action.response.toolCalls.isEmpty()) {
                    if (action.response.isAborted) {
                        // 拒答/上下文超限：正文可能为空，静默结束会让用户看到空白气泡以为卡死。
                        newState = newState.copy(
                            isFinished = true,
                            error = action.response.stopDetail ?: "",
                            errorCode = StopReason.MODEL_ABORTED_CODE
                        )
                    } else if (action.response.isTruncated) {
                        val continuation = AgentMessage.UserMessage(content = "Your response was truncated. Continue from where it stopped.")
                        newState = newState.copy(messages = newState.messages + continuation)
                        effects.add(
                            AgentSideEffect.PersistUser(
                                continuation,
                                ContinuationReason.OUTPUT_TRUNCATED,
                                nextIterations
                            )
                        )
                        effects.add(AgentSideEffect.CallLlm(ContinuationReason.OUTPUT_TRUNCATED, assistantMsg.id))
                    } else {
                        newState = newState.copy(isFinished = true)
                    }
                } else if (nextIterations > maxWorkflowTurns) {
                    // 轮次护栏：模型持续返回工具调用且超过上限，判定为循环失控，终止本轮运行。
                    // 与可恢复的工具错误不同——这是循环本身无法继续的 fatal 终止，携带停止原因供 UI 展示。
                    newState = newState.copy(
                        isFinished = true,
                        error = "已达到工具循环轮次上限（$maxWorkflowTurns 轮），流程已停止。",
                        errorCode = StopReason.MAX_TURNS_CODE
                    )
                } else {
                    // 本批多个 tool_call：全部进入待权限队列，逐个弹窗收集批准；
                    // 全部批准后才进入并行执行阶段（见 PermissionEvaluated / ToolBatchFinished）。
                    val toolCalls = action.response.toolCalls.toList()
                    // G3：本轮模型产生了新工具动作；与上一轮动作签名比对，判定是否空转。
                    val progressed = evaluateProgress(state, newState.messages, toolCalls)
                    newState = progressed.copy(
                        // evaluateProgress 基于旧 state 计算指纹；这里必须显式保留本轮
                        // 已递增的 iterations，否则工具调用分支会把轮次计数复位，
                        // 导致 MAX_TURNS 永远无法触发。
                        iterations = nextIterations,
                        // evaluateProgress 只回写进度指纹/计数；必须保留本轮已追加的
                        // AssistantMessage(toolCalls)，否则下一轮工具观察请求会缺少
                        // assistant 消息，且工具结果会变成无前置 tool_call 的孤立消息。
                        messages = newState.messages,
                        batchToolCalls = toolCalls,
                        pendingPermissionCalls = toolCalls,
                        approvedToolCalls = emptyList(),
                        rejectedToolResults = emptyMap()
                    )
                    if (noProgressFinished(newState)) {
                        newState = newState.copy(
                            isFinished = true,
                            error = "连续 $MAX_NO_PROGRESS_TURNS 轮没有产生新的事实、工具动作或证据，流程已停止。",
                            errorCode = StopReason.NO_PROGRESS_CODE
                        )
                    } else {
                        effects.add(AgentSideEffect.RequestPermission(toolCalls.first()))
                    }
                }
            }
            is AgentAction.LlmError -> {
                newState = state.copy(
                    isFinished = true,
                    error = action.error,
                    errorCode = action.reasonCode ?: StopReason.LLM_ERROR_CODE
                )
            }
            is AgentAction.PermissionEvaluated -> {
                if (action.approved) {
                    // 批准：当前 toolCall 移入已批准集合；若还有待请求权限的则继续弹窗，否则开始并行执行。
                    val remaining = newState.pendingPermissionCalls.filterNot { it.id == action.toolCall.id }
                    val approved = newState.approvedToolCalls + action.toolCall
                    newState = newState.copy(
                        pendingPermissionCalls = remaining,
                        approvedToolCalls = approved
                    )
                    if (remaining.isNotEmpty()) {
                        effects.add(AgentSideEffect.RequestPermission(remaining.first()))
                    } else {
                        effects.add(AgentSideEffect.ExecuteToolBatch(approved))
                    }
                } else {
                    val rawResult = ToolResult.Error(action.denyReason, action.errorCode).toTransportString()
                    if (action.errorCode == StopReason.USER_REJECTED_CODE) {
                        // 模型一次可能返回多个 tool_calls。用户拒绝批次中任意一个 → 整批取消：
                        // 按 batchToolCalls 原始顺序为所有调用补上 tool 响应（不重复不遗漏），
                        // 否则 assistant(toolCalls=N) 后只有部分 tool 消息，OpenAI 会报 400
                        // "insufficient tool messages following tool_calls"。
                        val cancelled = newState.batchToolCalls.map { call ->
                            AgentMessage.ToolResultMessage(
                                id = call.id,
                                toolName = call.name,
                                result = ToolResult.Error(
                                    "用户拒绝了本轮工具调用，该调用未执行。",
                                    StopReason.USER_REJECTED_CODE
                                ).toTransportString()
                            )
                        }
                        newState = state.copy(
                            messages = state.messages + cancelled,
                            batchToolCalls = emptyList(),
                            pendingPermissionCalls = emptyList(),
                            approvedToolCalls = emptyList(),
                            isFinished = true,
                            error = action.denyReason,
                            errorCode = StopReason.USER_REJECTED_CODE
                        )
                        // 已批准未执行（已收到 ToolCallStarted）的工具需补发完成事件，
                        // 否则 UI 与落库消息会一直停留在「执行中」。
                        if (state.approvedToolCalls.isNotEmpty()) {
                            effects.add(AgentSideEffect.CancelToolBatch(state.approvedToolCalls))
                        }
                        return newState to effects
                    }
                    // 策略/系统拒绝（如 PLAN 模式禁止执行）：记录拒绝结果，继续收集后续权限。
                    val remaining = newState.pendingPermissionCalls.filterNot { it.id == action.toolCall.id }
                    newState = newState.copy(
                        pendingPermissionCalls = remaining,
                        rejectedToolResults = newState.rejectedToolResults + (
                            action.toolCall.id to ToolBatchResult(
                                id = action.toolCall.id,
                                toolName = action.toolCall.name,
                                result = rawResult,
                                isError = true
                            )
                        )
                    )
                    if (remaining.isNotEmpty()) {
                        effects.add(AgentSideEffect.RequestPermission(remaining.first()))
                    } else {
                        effects.add(AgentSideEffect.ExecuteToolBatch(newState.approvedToolCalls))
                    }
                }
            }
            is AgentAction.ToolBatchFinished -> {
                // 本批工具全部执行完，按 batchToolCalls 原始顺序组装 tool 响应：
                // 优先取策略拒绝结果，其次取并行执行结果，保证与 assistant(toolCalls) 顺序一致。
                val resultsById = action.results.associateBy { it.id }
                val appendedMessages = mutableListOf<AgentMessage>()
                newState.batchToolCalls.forEach { call ->
                    val batchResult = newState.rejectedToolResults[call.id] ?: resultsById[call.id] ?: return@forEach
                    // G6：外部观察进入模型历史前加数据分区标注头；工具意图仍只认 response.toolCalls。
                    val guardedResult = ExternalObservationGuard.annotate(batchResult.result)
                    appendedMessages.add(
                        AgentMessage.ToolResultMessage(
                            id = batchResult.id,
                            toolName = batchResult.toolName,
                            result = guardedResult,
                            images = batchResult.images,
                            modelResult = modelToolResultText(batchResult.toolName, guardedResult)
                        )
                    )
                }
                val mergedMessages = state.messages + appendedMessages
                // G3：工具结果阶段必须沿用刚执行批次的动作签名；传空列表会把签名清零，
                // 被 ProgressGuard 误判为“新动作”，导致连续相同工具调用永远无法累积 NO_PROGRESS。
                val progressed = evaluateProgress(state, mergedMessages, state.batchToolCalls)
                newState = progressed.copy(
                    messages = mergedMessages,
                    batchToolCalls = emptyList(),
                    pendingPermissionCalls = emptyList(),
                    approvedToolCalls = emptyList(),
                    rejectedToolResults = emptyMap()
                )
                if (noProgressFinished(newState)) {
                    newState = newState.copy(
                        isFinished = true,
                        error = "连续 $MAX_NO_PROGRESS_TURNS 轮没有产生新的事实、工具动作或证据，流程已停止。",
                        errorCode = StopReason.NO_PROGRESS_CODE
                    )
                } else {
                    val lastCallId = state.batchToolCalls.lastOrNull()?.id
                    effects.add(
                        AgentSideEffect.CallLlm(ContinuationReason.TOOL_OBSERVATION_PENDING, lastCallId)
                    )
                }
            }
        }
        
        return Pair(newState, effects)
    }

    // ---- G3 无进展空转判定（纯函数抽离至 [ProgressGuard]，审计 §4-5） ----

    /** 比对历史指纹 / 动作签名 / 证据强度；有进展清零 streak，否则 streak +1。 */
    private fun evaluateProgress(
        state: AgentSessionState,
        messages: List<AgentMessage>,
        toolCalls: List<ToolCall>
    ): AgentSessionState {
        val guarded = ProgressGuard.evaluateProgress(
            previousMessages = state.messages,
            currentMessages = messages,
            toolCalls = toolCalls,
            previousFactFingerprint = state.lastFactFingerprint,
            previousActionSignature = state.lastActionSignature,
            previousStreak = state.noProgressStreak
        )
        return state.copy(
            lastFactFingerprint = guarded.factFingerprint,
            lastActionSignature = guarded.actionSignature,
            noProgressStreak = guarded.noProgressStreak
        )
    }

    private fun noProgressFinished(state: AgentSessionState): Boolean =
        ProgressGuard.noProgressFinished(state.noProgressStreak, MAX_NO_PROGRESS_TURNS)

    // ---- G7 预算快照与护栏纯函数 ----

    /** 运行态预算快照：时长、累计 token、状态大小、在途不可逆副作用计数、累计费用（USD）。 */
    private data class BudgetSnapshot(
        val elapsedMs: Long,
        val inputTokens: Int,
        val outputTokens: Int,
        val stateChars: Int,
        val pendingIrreversible: Int,
        val costUsd: Double = 0.0
    )

    /**
     * 历史消息文本规模估算（字符数）；不做分词，只作为状态大小护栏口径。
     * 已修正为与实际喂模型一致的 [StateBudgetGuard.metrics] 模型口径：
     * 工具结果优先取 `modelResult`，并计入 Anthropic 回传必需的 signature/thinkingBlocks。
     * UI/Room 全量口径见 [StateBudgetGuard.metrics] 的 `persistedChars`，二者不相加、不双算。
     */
    private fun estimateStateChars(messages: List<AgentMessage>): Int =
        StateBudgetGuard.metrics(messages).modelFacingChars

    /** 返回超限原因；未超限返回 null。阈值集中在 companion object，保守默认。 */
    private fun budgetViolation(snapshot: BudgetSnapshot, stateLimitChars: Int = maxStateChars): String? = when {
        snapshot.elapsedMs > MAX_RUN_DURATION_MS -> "运行时长超过上限"
        snapshot.inputTokens + snapshot.outputTokens > MAX_CUMULATIVE_TOKENS -> "累计 token 超过上限"
        snapshot.stateChars > stateLimitChars -> "状态大小（历史消息字符数）超过上限"
        snapshot.pendingIrreversible > MAX_PENDING_IRREVERSIBLE -> "在途不可逆副作用数量超过上限"
        else -> null
    }

    /** 状态字符本地裁剪后仍不可恢复时的稳定用户文案：错误码、分类字符、备份位置与恢复路径。 */
    private fun buildStateHardLimitError(
        stateChars: Int,
        reason: String,
        backupDir: String?,
        metrics: StateBudgetGuard.BudgetMetrics? = null,
        beforeChars: Int? = null,
        fullArchive: StateBudgetGuard.FullStateArchive? = null,
    ): String {
        val backupHint = when {
            fullArchive != null ->
                "完整旧 head 已归档：${fullArchive.path}（${fullArchive.bytes} bytes，" +
                    "${fullArchive.messageCount} 条消息；manifest=${fullArchive.manifestPath ?: fullArchive.path}）。"
            !backupDir.isNullOrBlank() ->
                "被裁剪的早期工具输出/思考原文已归档在：$backupDir（含 manifest.jsonl）。"
            else ->
                "当前无法写入本地备份目录，为避免静默丢失原文未执行裁剪。"
        }
        val categoryText = metrics?.categoryChars?.entries?.joinToString(", ") { (key, value) ->
            "$key=$value"
        }.orEmpty()
        val beforeAfter = if (beforeChars != null && metrics != null) {
            "裁剪前模型字符=$beforeChars，裁剪后模型字符=${metrics.modelFacingChars}；"
        } else {
            ""
        }
        return "运行预算超限：历史消息字符数已达 $stateChars，本地安全裁剪/语义压缩/全量归档后仍无法降到安全范围" +
            "（错误码 ${StopReason.BUDGET_STATE_HARD_LIMIT_CODE}，原因=$reason）。" +
            "${beforeAfter}分类字符数：$categoryText。" +
            "$backupHint 可从归档路径导出/恢复，或备份当前会话后新建会话继续；" +
            "若当前轮已有写操作/文件修改/推送在途，不会被中断，待其确认后再恢复。"
    }

    // ---- G1 / G2 状态包摘要与续段记录落库 ----

    /** 四层状态包压缩为一行审计摘要；各层缺失时降级空文本，不抛异常。 */
    private fun statePackageSummary(pkg: AgentStatePackage): String {
        val goal = pkg.goalLayer.goalText.orEmpty()
        val evidence = pkg.progressLayer.keyEvidence.takeLast(3).joinToString(" | ")
        val toolCount = pkg.capabilityLayer.availableTools.size
        return listOf(
            "goal=$goal",
            "evidence=$evidence",
            "tools=$toolCount"
        ).joinToString(" || ")
    }

    /** 续段原因裁决：工具清单变化优先记 CAPABILITY_UPDATE；目标激活期工具结果续段记 GOAL_UNMET_NEXT_STEP。 */
    private fun resolveContinuationReason(
        base: ContinuationReason,
        context: AgentContext,
        tools: List<AgentTool>,
        previousToolNames: List<String>
    ): ContinuationReason {
        val toolNames = tools.map { it.name }
        if (previousToolNames.isNotEmpty() && toolNames != previousToolNames) {
            return ContinuationReason.CAPABILITY_UPDATE
        }
        val goalActive = context.goal != null && context.goalStatus == GoalStatus.ACTIVE
        if (goalActive && base == ContinuationReason.TOOL_OBSERVATION_PENDING) {
            return ContinuationReason.GOAL_UNMET_NEXT_STEP
        }
        return base
    }

    /**
     * 落库一条续段 / 终止审计记录。sessionId 不可得（无会话上下文）时跳过；
     * [terminalReasonCode] 为 null 表示普通续段，非 null 表示运行终止行。
     * [planMeta] 携带工具调度计划的分组元数据（并行组数、串行链数、备注列表），
     * 写入既有预算快照 JSON 的扩展字段，不新建表 / 列（审计 §4-3）。
     */
    private suspend fun persistContinuationRecord(
        state: AgentSessionState,
        context: AgentContext,
        tools: List<AgentTool>,
        userRequest: String?,
        runId: String,
        reason: ContinuationReason,
        callId: String?,
        inputTokens: Int,
        outputTokens: Int,
        pendingIrreversible: Int,
        runStartedAtMs: Long,
        terminalReasonCode: String?,
        costUsd: Double = 0.0,
        planMeta: SchedulerPlanMeta? = null
    ) {
        val sessionId = context.sessionId
            ?: (context.turn?.sessionRef as? SessionRef.Room)?.opaqueId
            ?: return
        val statePackage = AgentStatePackageBuilder.build(
            history = state.messages,
            userRequest = userRequest,
            availableTools = tools.map { it.name }
        )
        val elapsedMs = clock.nowMs() - runStartedAtMs
        val snapshot = BudgetSnapshot(
            elapsedMs = elapsedMs,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            stateChars = estimateStateChars(state.messages),
            pendingIrreversible = pendingIrreversible,
            costUsd = costUsd
        )
        val budgetFields = mutableMapOf<String, JsonElement>(
            "elapsedMs" to kotlinx.serialization.json.JsonPrimitive(snapshot.elapsedMs),
            "inputTokens" to kotlinx.serialization.json.JsonPrimitive(snapshot.inputTokens),
            "outputTokens" to kotlinx.serialization.json.JsonPrimitive(snapshot.outputTokens),
            "stateChars" to kotlinx.serialization.json.JsonPrimitive(snapshot.stateChars),
            "pendingIrreversible" to kotlinx.serialization.json.JsonPrimitive(snapshot.pendingIrreversible),
            // §4-2：累计费用（USD）；旧 JSON 无该字段时读取方按 0.0 容错。
            "costUsd" to kotlinx.serialization.json.JsonPrimitive(snapshot.costUsd)
        )
        planMeta?.let { meta ->
            budgetFields["parallelGroupCount"] = kotlinx.serialization.json.JsonPrimitive(meta.parallelGroupCount)
            budgetFields["serialChainCount"] = kotlinx.serialization.json.JsonPrimitive(meta.serialChainCount)
            budgetFields["planNotes"] = JsonArray(meta.notes.map { kotlinx.serialization.json.JsonPrimitive(it) })
        }
        val budgetJson = JsonObject(budgetFields).toString()
        auditPersistence.persistContinuationRecord(
            AgentContinuationRecordEntity(
                id = UUID.randomUUID().toString(),
                sessionId = sessionId,
                runId = runId,
                iteration = state.iterations,
                reasonCode = reason.code,
                callId = callId,
                latestStateSummary = statePackageSummary(statePackage),
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                elapsedMillis = elapsedMs,
                budgetSnapshotJson = budgetJson,
                terminalReasonCode = terminalReasonCode,
                createdAt = clock.nowMs()
            )
        )
    }

    /** 工具调度计划元数据（并行组数、串行链数、备注列表），随续段记录 JSON 落库（§4-3）。 */
    private data class SchedulerPlanMeta(
        val parallelGroupCount: Int,
        val serialChainCount: Int,
        val notes: List<String>
    )

    /**
     * 把本次运行的终止原因码与人类可读详情写入会话表（§4-1）；
     * 历史旧会话两列保持 null，本方法只在运行终止路径调用。详情取 [state.error]，不落原始堆栈。
     */
    private suspend fun persistSessionStopReason(
        context: AgentContext,
        state: AgentSessionState,
        terminalReasonCode: String?
    ) {
        val sessionId = context.sessionId
            ?: (context.turn?.sessionRef as? SessionRef.Room)?.opaqueId
            ?: return
        val detail = state.error?.take(MAX_STOP_REASON_DETAIL_CHARS)
        sessionUseCase.updateStopReason(sessionId, terminalReasonCode, detail)
        context.turn?.persistence?.persistTerminalReason(terminalReasonCode, detail)
    }

    /** 构造一条台账记录（G4）；sessionId 不可得时落到 `no-session` 占位，不抛异常。 */
    private fun buildSideEffectRecord(
        call: ToolCall,
        sessionId: String?,
        runId: String,
        status: SideEffectStatus
    ): SideEffectRecord {
        val tool = toolRegistry.getTool(call.name)
        val nature = SideEffectNatureClassifier.classify(tool, call.arguments)
        return SideEffectRecord(
            id = UUID.randomUUID().toString(),
            sessionId = sessionId ?: "no-session",
            runId = runId,
            callId = call.id,
            toolName = call.name,
            argsHash = SideEffectHasher.argsHash(call.name, call.arguments),
            resourceRefs = SideEffectNatureClassifier.resourceRefs(call),
            nature = nature,
            status = status,
            createdAt = clock.nowMs()
        )
    }

    override fun executeEvents(
        userRequest: String,
        context: AgentContext,
        tools: List<AgentTool>
    ): Flow<AgentEvent> {
        val hookSessionId = context.sessionId
        var hookRunId = ""
        var hookStarted = false
        var hookCompleted = false
        var hookTerminalError = false
        var runProvider: AIProvider? = null
        var hookErrorCode: String? = null
        var hookToolCalls = 0
        var hookMode = context.mode.name
        val hookScope = if (context.agentDefinition != null) "subagent" else "main"
        val hookAgentName = context.agentDefinition?.name

        // ---- G7 运行态预算快照（时间 / token / 状态大小 / 在途不可逆副作用计数 / 累计费用） ----
        val runStartedAtMs = clock.nowMs()
        var cumInputTokens = 0
        var cumOutputTokens = 0
        var cumCostUsd = 0.0
        val pendingIrreversible = AtomicInteger(0)
        var lastInputTokens = 0
        var lastOutputTokens = 0
        var lastToolNames: List<String> = emptyList()
        var terminalRecordPersisted = false
        /** 最近一批工具调度计划的分组元数据（§4-3），随下一条续段记录落库。 */
        var lastPlanMeta: SchedulerPlanMeta? = null

        return channelFlow {
            val delegations = mutableMapOf<String, ToolDelegation>()
            if (hookSessionId != null) {
                hookRunId = UUID.randomUUID().toString()
                hookStarted = true
                pluginHookDispatcher.dispatchRunStarted(
                    sessionId = hookSessionId,
                    runId = hookRunId,
                    mode = hookMode,
                    scope = hookScope,
                    agentName = hookAgentName
                )
            }
        var currentContext = context
        var state = AgentSessionState()
        var currentTools = tools
        val actionQueue = ArrayDeque<AgentAction>()
        // 模式提醒仅在模式变化时随最新用户消息注入一次（不进 system，避免切换时 system 前缀变化打断缓存）。
        val modeReminder = takeModeReminderIfChanged(currentContext.sessionId, currentContext.mode)
        actionQueue.addLast(
            AgentAction.InitRequest(
                currentContext.history + AgentMessage.UserMessage(
                    id = currentContext.inputMessageId,
                    content = if (modeReminder == null) userRequest else "$userRequest\n\n$modeReminder",
                    images = currentContext.inputImages
                )
            )
        )

        // 提示词构建会读取技能/子代理/记忆等文件（远程模式经 SFTP），必须离开收集本工作流的线程（Main），
        // 否则远程模式下每次会话首次发消息都会在主线程做多次文件/网络往返。
        val promptStartedNs = System.nanoTime()
        FileLogger.memoryCheckpoint(TAG, "prompt.start", details = "operation=$promptStartedNs")
        val systemPrompt = runInterruptible(Dispatchers.IO) { promptProvider.build(currentContext) }
        FileLogger.memoryCheckpoint(
            TAG,
            "prompt.ready",
            elapsedMs = (System.nanoTime() - promptStartedNs) / 1_000_000,
            details = "operation=$promptStartedNs promptChars=${systemPrompt.length}"
        )
        val providerStartedNs = System.nanoTime()
        FileLogger.memoryCheckpoint(TAG, "provider.start", details = "operation=$providerStartedNs")
        val aiProvider = getEffectiveProvider(currentContext)
        runProvider = aiProvider
        FileLogger.memoryCheckpoint(
            TAG,
            "provider.ready",
            elapsedMs = (System.nanoTime() - providerStartedNs) / 1_000_000,
            details = "operation=$providerStartedNs"
        )
        // 压缩失败后本轮（本次用户请求内）不再重复尝试压缩，避免每次 LLM 调用都白试一次。
        var compactionAttemptFailed = false
        // 状态字符预算的本地确定性裁剪每轮只尝试一次；裁剪后仍超限则走可恢复硬上限错误。
        var budgetLocalTrimAttempted = false
        // 原文归档目录：裁剪前把旧工具结果/思考全文落盘，保证可恢复、可审计。目录不可用时不做有损裁剪。
        val budgetBackupSink: StateBudgetGuard.FileBudgetBackupSink? = runCatching {
            StateBudgetGuard.FileBudgetBackupSink(
                java.io.File(appContext.filesDir, "agent-budget-backup/${currentContext.sessionId ?: "default"}")
            )
        }.getOrElse {
            FileLogger.w(TAG, "budget_backup_sink_unavailable", it)
            null
        }
        val metadata = modelMetadataService.resolve(aiProvider.providerId, when (aiProvider) {
            is AnthropicAdapter -> ProviderType.ANTHROPIC
            is GeminiAdapter -> ProviderType.GEMINI
            else -> ProviderType.OPENAI
        }, aiProvider.model)
        // 思考能力随模型走：每次请求刷新，切模型后档位集合立即变化（resolver 用它判断能否关闭与降级目标）。
        aiProvider.reasoningCapability = metadata.toReasoningCapability()
        val lastAssistantIndex = currentContext.history.indexOfLast { it is AgentMessage.AssistantMessage && it.inputTokens > 0 }
        var baselineEstimate = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            ContextTokenEstimator.estimate(systemPrompt,
                currentContext.history.take(lastAssistantIndex.coerceAtLeast(0)), currentTools)
        }
        var baselineUsage = if (currentContext.lastInputTokens > 0 && lastAssistantIndex >= 0) {
            (currentContext.history[lastAssistantIndex] as AgentMessage.AssistantMessage).inputTokens
        } else 0
        var overflowRecoveryAttempted = false

        while (!state.isFinished && actionQueue.isNotEmpty()) {
            val action = actionQueue.removeFirst()
            val (newState, effects) = reduce(state, action)
            state = newState

            for (effect in effects) {
                when (effect) {
                    is AgentSideEffect.PersistUser -> {
                        if (currentContext.turn != null) {
                            currentContext.turn.persistence.persistUserContinuation(
                                effect.message,
                                continuationReason = effect.reason.code,
                                iteration = effect.iteration
                            )
                        } else {
                            currentContext.sessionId?.let { sessionId ->
                                messagePersistenceUseCase.persist(
                                    sessionId,
                                    com.aicode.feature.agent.presentation.MessageRole.USER,
                                    effect.message.content,
                                    id = effect.message.id,
                                    continuationReason = effect.reason.code,
                                    iteration = effect.iteration
                                )
                                messagePersistenceUseCase.invalidateHistory(sessionId)
                            }
                        }
                    }
                    is AgentSideEffect.CallLlm -> {
                        // G7：进入下一次 LLM 前检查运行预算；超限即终止，终止行落续段记录。
                        val budgetSnapshot = BudgetSnapshot(
                            elapsedMs = clock.nowMs() - runStartedAtMs,
                            inputTokens = cumInputTokens,
                            outputTokens = cumOutputTokens,
                            stateChars = estimateStateChars(state.messages),
                            pendingIrreversible = pendingIrreversible.get(),
                            costUsd = cumCostUsd
                        )
                        val budgetExceeded = budgetViolation(budgetSnapshot)
                        // 仅“状态字符大小”这一维度允许先做本地确定性压缩；时长/token/在途副作用仍直接终止。
                        val isStateSizeViolation = budgetExceeded != null &&
                            budgetSnapshot.stateChars > stateBudgetSoftChars &&
                            budgetExceeded.contains("状态大小")
                        var terminalBudgetCode: String? = null
                        var terminalBudgetError: String? = null
                        var budgetRecovered = false
                        var semanticBudgetCompactionAttempted = false
                        var fullBudgetArchiveAttempted = false
                        var lastBudgetMetrics: StateBudgetGuard.BudgetMetrics? = null
                        var lastBudgetBeforeChars: Int? = null
                        var lastFullStateArchive: StateBudgetGuard.FullStateArchive? = null

                        // 语义压缩前移：本地规则裁剪无法处理“多条中等工具结果 / 大量正文 /
                        // toolArgs”时，在硬终止前强制复用既有 ContextCompactor 试一次。
                        if (budgetExceeded != null &&
                            isStateSizeViolation &&
                            pendingIrreversible.get() == 0 &&
                            !semanticBudgetCompactionAttempted &&
                            !compactionAttemptFailed
                        ) {
                            semanticBudgetCompactionAttempted = true
                            val semanticEstimate = withContext(kotlinx.coroutines.Dispatchers.Default) {
                                ContextTokenEstimator.estimate(systemPrompt, state.messages, currentTools)
                            }
                            val semanticResult = contextCompactor.compactIfNeeded(
                                messages = state.messages,
                                aiProvider = aiProvider,
                                sessionId = currentContext.sessionId.takeIf { currentContext.turn == null },
                                force = true,
                                windowProvider = aiProvider,
                                systemPrompt = systemPrompt,
                                tools = currentTools,
                                currentInputTokens = semanticEstimate,
                                onEvent = { event ->
                                    if (event is AgentEvent.CompactionFailed) {
                                        compactionAttemptFailed = true
                                    }
                                    send(event)
                                },
                                persistence = currentContext.turn?.persistence
                            )
                            if (semanticResult.compacted) {
                                state = state.copy(messages = semanticResult.messages)
                                compactionAttemptFailed = false
                                FileLogger.i(
                                    TAG,
                                    "budget_semantic_compaction before=${budgetSnapshot.stateChars} " +
                                        "after=${estimateStateChars(state.messages)}"
                                )
                                if (estimateStateChars(state.messages) <= stateBudgetSoftChars) {
                                    budgetRecovered = true
                                } else {
                                    // 压缩已执行但没有把状态降到安全线，本轮及后续请求不再重复语义压缩。
                                    compactionAttemptFailed = true
                                }
                            } else {
                                compactionAttemptFailed = true
                            }
                        }

                        // 语义压缩失败/无收益时，把旧 head 全量序列化归档，并替换为带 manifest
                        // 的结构化交接摘要；当前活跃工具单元与 Room 原文均不处理。
                        if (!budgetRecovered &&
                            budgetExceeded != null &&
                            isStateSizeViolation &&
                            pendingIrreversible.get() == 0 &&
                            !fullBudgetArchiveAttempted &&
                            budgetBackupSink != null
                        ) {
                            fullBudgetArchiveAttempted = true
                            val archiveOutcome = withContext(kotlinx.coroutines.Dispatchers.Default) {
                                StateBudgetGuard.archiveOldHeadForBudget(
                                    messages = state.messages,
                                    sink = budgetBackupSink,
                                    softCeiling = stateBudgetSoftChars
                                )
                            }
                            when (archiveOutcome) {
                                is StateBudgetGuard.BudgetTrimResult.FullArchiveCompacted -> {
                                    state = state.copy(messages = archiveOutcome.messages)
                                    budgetRecovered = true
                                    FileLogger.i(
                                        TAG,
                                        "budget_full_state_archive before=${archiveOutcome.beforeModelChars} " +
                                            "after=${archiveOutcome.afterModelChars} " +
                                            "bytes=${archiveOutcome.archive.bytes} path=${archiveOutcome.archive.path}"
                                    )
                                }
                                is StateBudgetGuard.BudgetTrimResult.HardLimit -> {
                                    lastBudgetMetrics = archiveOutcome.metrics
                                    lastBudgetBeforeChars = archiveOutcome.beforeModelChars
                                    lastFullStateArchive = archiveOutcome.fullArchive
                                }
                                else -> Unit
                            }
                        }

                        if (budgetExceeded != null && !budgetRecovered && terminalBudgetCode == null) {
                            when {
                                // 可自动压缩：无在途不可逆副作用、本轮尚未裁剪、备份 sink 可用。
                                isStateSizeViolation &&
                                    !budgetLocalTrimAttempted &&
                                    pendingIrreversible.get() == 0 &&
                                    budgetBackupSink != null -> {
                                    val trimOutcome = withContext(kotlinx.coroutines.Dispatchers.Default) {
                                        StateBudgetGuard.trimForBudget(state.messages, budgetBackupSink)
                                    }
                                    when (trimOutcome) {
                                        is StateBudgetGuard.BudgetTrimResult.Compacted -> {
                                            budgetLocalTrimAttempted = true
                                            state = state.copy(messages = trimOutcome.messages)
                                            FileLogger.i(
                                                TAG,
                                                "budget_auto_compacted before=${trimOutcome.beforeModelChars} " +
                                                    "after=${trimOutcome.afterModelChars} " +
                                                    "archived=${trimOutcome.archived.size} " +
                                                    "backupDir=${budgetBackupSink.dir.absolutePath}"
                                            )
                                            // 不 break：使用裁剪后的 messages 继续本轮 LLM 调用。
                                        }
                                        is StateBudgetGuard.BudgetTrimResult.HardLimit -> {
                                            budgetLocalTrimAttempted = true
                                            lastBudgetMetrics = trimOutcome.metrics
                                            lastBudgetBeforeChars = trimOutcome.beforeModelChars
                                            terminalBudgetCode = StopReason.BUDGET_STATE_HARD_LIMIT_CODE
                                            terminalBudgetError = buildStateHardLimitError(
                                                stateChars = budgetSnapshot.stateChars,
                                                reason = trimOutcome.reason,
                                                backupDir = trimOutcome.backupDir,
                                                metrics = trimOutcome.metrics,
                                                beforeChars = trimOutcome.beforeModelChars,
                                                fullArchive = trimOutcome.fullArchive
                                            )
                                        }
                                        is StateBudgetGuard.BudgetTrimResult.FullArchiveCompacted -> {
                                            budgetLocalTrimAttempted = true
                                            budgetRecovered = true
                                            state = state.copy(messages = trimOutcome.messages)
                                            lastBudgetMetrics = StateBudgetGuard.metrics(trimOutcome.messages)
                                            lastBudgetBeforeChars = trimOutcome.beforeModelChars
                                            lastFullStateArchive = trimOutcome.archive
                                        }
                                        is StateBudgetGuard.BudgetTrimResult.AlreadyWithin -> {
                                            terminalBudgetCode = StopReason.BUDGET_EXCEEDED_CODE
                                            terminalBudgetError = "运行预算超限：$budgetExceeded，流程已停止。"
                                        }
                                    }
                                }
                                // 已尝试过裁剪仍超限，或备份不可用：状态维度终态硬上限。
                                // 若存在在途不可逆副作用，或属于时长/token 等其他维度，沿用原 BUDGET_EXCEEDED。
                                else -> {
                                    val stateCompressionBlocked = isStateSizeViolation &&
                                        pendingIrreversible.get() == 0 &&
                                        (budgetLocalTrimAttempted || budgetBackupSink == null)
                                    terminalBudgetCode = if (stateCompressionBlocked) {
                                        StopReason.BUDGET_STATE_HARD_LIMIT_CODE
                                    } else {
                                        StopReason.BUDGET_EXCEEDED_CODE
                                    }
                                    terminalBudgetError = if (stateCompressionBlocked) {
                                        buildStateHardLimitError(
                                            stateChars = budgetSnapshot.stateChars,
                                            reason = if (budgetBackupSink == null) {
                                                "BACKUP_UNAVAILABLE"
                                            } else {
                                                "STILL_OVER_SOFT_LIMIT"
                                            },
                                            backupDir = budgetBackupSink?.dir?.absolutePath,
                                            metrics = lastBudgetMetrics,
                                            beforeChars = lastBudgetBeforeChars,
                                            fullArchive = lastFullStateArchive
                                        )
                                    } else {
                                        "运行预算超限：$budgetExceeded，流程已停止。"
                                    }
                                }
                            }
                        }

                        if (lastFullStateArchive != null && terminalBudgetCode != null) {
                            terminalBudgetCode = StopReason.BUDGET_STATE_HARD_LIMIT_CODE
                            terminalBudgetError = buildStateHardLimitError(
                                stateChars = lastBudgetMetrics?.modelFacingChars
                                    ?: budgetSnapshot.stateChars,
                                reason = "FULL_ARCHIVE_STILL_OVER_SOFT_LIMIT",
                                backupDir = budgetBackupSink?.dir?.absolutePath,
                                metrics = lastBudgetMetrics,
                                beforeChars = lastBudgetBeforeChars,
                                fullArchive = lastFullStateArchive
                            )
                        }

                        if (terminalBudgetCode != null) {
                            state = state.copy(
                                isFinished = true,
                                error = terminalBudgetError,
                                errorCode = terminalBudgetCode
                            )
                            persistContinuationRecord(
                                state = state,
                                context = currentContext,
                                tools = currentTools,
                                userRequest = userRequest,
                                runId = hookRunId,
                                reason = ContinuationReason.PLAIN_CONTINUATION,
                                callId = effect.callId,
                                inputTokens = lastInputTokens,
                                outputTokens = lastOutputTokens,
                                pendingIrreversible = pendingIrreversible.get(),
                                runStartedAtMs = runStartedAtMs,
                                terminalReasonCode = terminalBudgetCode,
                                costUsd = cumCostUsd
                            )
                            persistSessionStopReason(currentContext, state, terminalBudgetCode)
                            terminalRecordPersisted = true
                            break
                        }
                        // G2：裁决最终续段原因并落库续段记录（含 G1 状态包摘要、本轮 token、预算快照）。
                        val finalReason = resolveContinuationReason(
                            effect.reason, currentContext, currentTools, lastToolNames
                        )
                        persistContinuationRecord(
                            state = state,
                            context = currentContext,
                            tools = currentTools,
                            userRequest = userRequest,
                            runId = hookRunId,
                            reason = finalReason,
                            callId = effect.callId,
                            inputTokens = lastInputTokens,
                            outputTokens = lastOutputTokens,
                            pendingIrreversible = pendingIrreversible.get(),
                            runStartedAtMs = runStartedAtMs,
                            terminalReasonCode = null,
                            costUsd = cumCostUsd,
                            planMeta = lastPlanMeta
                        )
                        val result = executeLlmCall(
                            state = state,
                            context = currentContext,
                            tools = currentTools,
                            provider = aiProvider,
                            systemPrompt = systemPrompt,
                            modelMetadata = metadata,
                            baselineEstimate = baselineEstimate,
                            baselineUsage = baselineUsage,
                            compactionAttemptFailed = compactionAttemptFailed,
                            overflowRecoveryAttempted = overflowRecoveryAttempted,
                            hookSessionId = hookSessionId,
                            hookRunId = hookRunId,
                            hookScope = hookScope,
                            hookAgentName = hookAgentName
                        ) { send(it) }
                        state = result.state
                        baselineEstimate = result.baselineEstimate
                        baselineUsage = result.baselineUsage
                        compactionAttemptFailed = result.compactionAttemptFailed
                        overflowRecoveryAttempted = result.overflowRecoveryAttempted
                        hookToolCalls += result.toolCalls
                        lastInputTokens = result.inputTokens
                        lastOutputTokens = result.outputTokens
                        cumInputTokens += result.inputTokens
                        cumOutputTokens += result.outputTokens
                        cumCostUsd += result.costUsd
                        lastToolNames = currentTools.map { it.name }
                        actionQueue.addLast(result.nextAction)
                    }
                    is AgentSideEffect.RequestPermission -> {
                        if (hookSessionId != null) {
                            agentNotificationCenter.peek(hookSessionId)
                                .lastOrNull { it.kind == AgentNotificationKind.MODE_CHANGE }
                                ?.newMode
                                ?.let { newMode ->
                                    currentContext = applyExternalModeChange(currentContext, newMode)
                                }
                        }
                        val tool = toolRegistry.getTool(effect.toolCall.name)
                        var toolCall = effect.toolCall
                        val hookDecision = if (tool != null && hookSessionId != null) {
                            pluginHookDispatcher.beforeToolCall(
                                sessionId = hookSessionId,
                                runId = hookRunId,
                                callId = toolCall.id,
                                toolName = toolCall.name,
                                mode = currentContext.mode.name,
                                scope = hookScope,
                                agentName = hookAgentName,
                                arguments = JsonObject(toolCall.arguments)
                            )
                        } else {
                            null
                        }
                        if (hookDecision != null) {
                            toolCall = toolCall.copy(
                                arguments = hookDecision.arguments ?: JsonObject(toolCall.arguments)
                            )
                        }
                        val argsPreview = JsonObject(toolCall.arguments).toString().take(500)
                        // 参数可能已被插件改写：必须按最终参数重新走完整权限判断，原批准不沿用。
                        val checkResult = if (hookDecision?.denied == true) {
                            PermissionCheckResult(
                                approved = false,
                                denyReason = hookDecision.denyReason ?: "插件阻止了该工具调用",
                                errorCode = StopReason.PLUGIN_HOOK_DENIED_CODE
                            )
                        } else {
                            requestPermissionIfNeeded(
                                tool = tool,
                                callId = toolCall.id,
                                arguments = toolCall.arguments,
                                argsPreview = argsPreview,
                                mode = currentContext.permissionMode,
                                sessionId = currentContext.sessionId,
                                runId = hookRunId,
                                scope = hookScope,
                                agentName = hookAgentName,
                                excludedPluginId = hookDecision?.delegation?.hook?.pluginId
                            )
                        }

                        delegations.remove(toolCall.id)
                        if (checkResult.approved) {
                            hookDecision?.delegation?.let { delegations[toolCall.id] = it }
                        }
                        if (!checkResult.approved) {
                            // G4：策略 / 用户拒绝的调用回填台账 REJECTED，不留 PENDING 悬挂。
                            val rejectedRecord = buildSideEffectRecord(
                                toolCall, hookSessionId, hookRunId, SideEffectStatus.REJECTED
                            )
                            sideEffectLedger.begin(rejectedRecord)
                            sideEffectLedger.markRejected(toolCall.id, checkResult.denyReason ?: "工具调用被拒绝")
                            val rawResult = ToolResult.Error(checkResult.denyReason, checkResult.errorCode).toTransportString()
                            send(AgentEvent.ToolCallFinished(toolCall.id, toolCall.name, rawResult, true, argsPreview))
                        } else {
                            send(AgentEvent.ToolCallStarted(toolCall.id, toolCall.name, argsPreview))
                        }
                        actionQueue.addLast(AgentAction.PermissionEvaluated(toolCall, checkResult.approved, argsPreview, checkResult.denyReason, checkResult.errorCode))
                    }
                    is AgentSideEffect.CancelToolBatch -> {
                        // 整批取消：已批准未执行的工具补发完成事件（内容为未执行），
                        // 让 ViewModel 清理 runningTool 并 REPLACE 掉「执行中」占位消息。
                        effect.toolCalls.forEach { toolCall ->
                            // G4：用户拒绝整批，已登记调用回填 REJECTED，避免台账悬挂 PENDING。
                            val rejectedRecord = buildSideEffectRecord(
                                toolCall, hookSessionId, hookRunId, SideEffectStatus.REJECTED
                            )
                            sideEffectLedger.begin(rejectedRecord)
                            sideEffectLedger.markRejected(toolCall.id, "用户拒绝了本轮工具调用")
                            delegations.remove(toolCall.id)
                            send(
                                AgentEvent.ToolCallFinished(
                                    id = toolCall.id,
                                    toolName = toolCall.name,
                                    result = ToolResult.Error(
                                        "用户拒绝了本轮工具调用，该调用未执行。",
                                        StopReason.USER_REJECTED_CODE
                                    ).toTransportString(),
                                    isError = true
                                )
                            )
                        }
                    }
                    is AgentSideEffect.ExecuteToolBatch -> {
                        val (updatedContext, batchResults, planMeta) = executeToolBatch(
                            toolCalls = effect.toolCalls,
                            context = currentContext,
                            delegations = delegations,
                            hookSessionId = hookSessionId,
                            hookRunId = hookRunId,
                            hookScope = hookScope,
                            hookAgentName = hookAgentName,
                            pendingIrreversible = pendingIrreversible
                        ) { send(it) }
                        currentContext = updatedContext
                        lastPlanMeta = planMeta
                        actionQueue.addLast(AgentAction.ToolBatchFinished(batchResults))
                    }
                }
            }
        }

        // §4-1 / §4-4：运行终止时把终止原因码与说明落到续段记录、会话表与 Turn 持久化；
        // 自然完成（无错误码）同样落 COMPLETED，成功完成与失败终止可区分。
        val terminalCode = state.errorCode ?: StopReason.COMPLETED_CODE
        if (!terminalRecordPersisted) {
            persistContinuationRecord(
                state = state,
                context = currentContext,
                tools = currentTools,
                userRequest = userRequest,
                runId = hookRunId,
                reason = ContinuationReason.PLAIN_CONTINUATION,
                callId = null,
                inputTokens = lastInputTokens,
                outputTokens = lastOutputTokens,
                pendingIrreversible = pendingIrreversible.get(),
                runStartedAtMs = runStartedAtMs,
                terminalReasonCode = terminalCode,
                costUsd = cumCostUsd,
                planMeta = lastPlanMeta
            )
        }
        persistSessionStopReason(currentContext, state, terminalCode)

        state.error?.let {
            hookTerminalError = true
            hookErrorCode = state.errorCode
            send(AgentEvent.Failed(it, state.errorCode))
        }
        hookMode = currentContext.mode.name
        send(AgentEvent.Completed)
        hookCompleted = true
    }.onCompletion { cause ->
        runCatching { runProvider?.close() }
        if (!hookStarted || hookSessionId == null) return@onCompletion
        if (hookRunId.isNotEmpty()) {
            policyEngine.clearPhoneControlTask(hookRunId)
        }
        val status = when {
            hookCompleted -> if (hookTerminalError) "error" else "success"
            cause is CancellationException -> "cancelled"
            cause != null -> "error"
            hookTerminalError -> "error"
            else -> "success"
        }
        val code = if (status == "error" && hookErrorCode == null) {
            cause?.javaClass?.simpleName
        } else {
            hookErrorCode
        }
        pluginHookDispatcher.dispatchRunFinished(
            sessionId = hookSessionId,
            runId = hookRunId,
            mode = hookMode,
            scope = hookScope,
            agentName = hookAgentName,
            status = status,
            toolCalls = hookToolCalls,
            errorCode = code
        )
    }
    }

    private suspend fun executeLlmCall(
        state: AgentSessionState,
        context: AgentContext,
        tools: List<AgentTool>,
        provider: AIProvider,
        systemPrompt: String,
        modelMetadata: ModelMetadata,
        baselineEstimate: Int,
        baselineUsage: Int,
        compactionAttemptFailed: Boolean,
        overflowRecoveryAttempted: Boolean,
        hookSessionId: String?,
        hookRunId: String,
        hookScope: String,
        hookAgentName: String?,
        sendEvent: suspend (AgentEvent) -> Unit
    ): LlmCallResult {
        val compactionProvider = resolveCompactionFallbackProvider(context.sessionId) ?: provider
        var currentState = state
        var currentBaselineEstimate = baselineEstimate
        var currentBaselineUsage = baselineUsage
        var didCompactionAttemptFail = compactionAttemptFailed
        var didAttemptOverflowRecovery = overflowRecoveryAttempted
        var compactedMessages = currentState.messages
        var callInputTokens = 0
        var callOutputTokens = 0
        var lastCallCostUsd = 0.0

        if (!didCompactionAttemptFail) {
            val estimate = kotlinx.coroutines.withContext(Dispatchers.Default) {
                ContextTokenEstimator.estimate(systemPrompt, currentState.messages, tools)
            }
            val predictedInput = ContextTokenEstimator.calibrated(
                estimate,
                currentBaselineEstimate,
                currentBaselineUsage
            )
            val compaction = contextCompactor.compactIfNeeded(
                currentState.messages,
                compactionProvider,
                context.sessionId.takeIf { context.turn == null },
                windowProvider = provider,
                systemPrompt = systemPrompt,
                tools = tools,
                currentInputTokens = predictedInput,
                persistence = context.turn?.persistence,
                onEvent = { event ->
                    if (event is AgentEvent.CompactionFailed) didCompactionAttemptFail = true
                    sendEvent(event)
                }
            )
            compactedMessages = compaction.messages
            if (compaction.compacted) {
                currentState = currentState.copy(messages = compaction.messages)
                currentBaselineUsage = 0
                currentBaselineEstimate = 0
                pluginHookDispatcher.dispatchCompaction(
                    sessionId = hookSessionId,
                    runId = hookRunId,
                    mode = context.mode.name,
                    scope = hookScope,
                    agentName = hookAgentName,
                    estimatedInputTokens = predictedInput
                )
            }
        }

        val requestEstimate = kotlinx.coroutines.withContext(Dispatchers.Default) {
            ContextTokenEstimator.estimate(systemPrompt, compactedMessages, tools)
        }
        val predictedInput = ContextTokenEstimator.calibrated(
            requestEstimate,
            currentBaselineEstimate,
            currentBaselineUsage
        )
        val inputBudget = ModelContextPolicy.effectiveInputBudget(modelMetadata)
        sendEvent(AgentEvent.ContextUsage(predictedInput, inputBudget, true))
        if (predictedInput >= inputBudget) {
            return LlmCallResult(
                currentState,
                currentBaselineEstimate,
                currentBaselineUsage,
                didCompactionAttemptFail,
                didAttemptOverflowRecovery,
                0,
                callInputTokens,
                callOutputTokens,
                0.0,
                AgentAction.LlmError("", "input_budget_exceeded")
            )
        }

        val requestId = UUID.randomUUID().toString()
        pluginHookDispatcher.dispatchRequestStarted(
            sessionId = hookSessionId,
            runId = hookRunId,
            requestId = requestId,
            mode = context.mode.name,
            scope = hookScope,
            agentName = hookAgentName,
            messageCount = compactedMessages.size,
            toolCount = tools.size,
            estimatedInputTokens = predictedInput
        )

        val callStartElapsed = clock.elapsedRealtimeMs()
        val callStartWall = clock.nowMs()
        var callError: String? = null
        var callCompleted = false
        var hookToolCalls = 0
        var callDurationMillis: Int? = null
        val responseMessageId = UUID.randomUUID().toString()
        val stream = StreamAccumulator(callStartElapsed, responseMessageId, emit = sendEvent, clock = clock)
        var nextAction: AgentAction? = null

        try {
            val supportsVision = activeModelSupportsVision(context)
            val messagesToSend = sanitizeImagesForModel(compactedMessages, supportsVision)
            val modelOutputLimit = provider.maxOutputTokens
            if (provider is AnthropicAdapter) {
                // 部分 Messages 端点会在生成前校验输入与 max_tokens 的总和。
                val contextWindow = modelMetadata.contextTokens.takeIf { it > 0 } ?: ModelContextPolicy.DEFAULT_CONTEXT_TOKENS
                val outputLimit = modelOutputLimit?.takeIf { it > 0 } ?: ModelContextPolicy.outputReserveTokens(modelMetadata)
                provider.maxOutputTokens = outputLimit.coerceAtMost(contextWindow - predictedInput)
            }
            try {
                provider.completeStream(
                    systemPrompt = systemPrompt,
                    messages = messagesToSend,
                    tools = tools,
                    reasoningEffort = context.reasoningEffort,
                    fastMode = context.fastMode
                ).collect { stream.onChunk(it) }
            } finally {
                if (provider is AnthropicAdapter) provider.maxOutputTokens = modelOutputLimit
            }
            callDurationMillis = stream.durationElapsed?.toInt()
                ?: (clock.elapsedRealtimeMs() - callStartElapsed).toInt()
            stream.flush()
            val aiResponse = stream.finalResponse ?: AIResponse(content = stream.text.toString())
            hookToolCalls = aiResponse.toolCalls.size
            val (persistedImages, attachments) = if (aiResponse.images.isNotEmpty()) {
                persistModelImages(aiResponse.images)
            } else {
                emptyList<AgentImage>() to emptyList()
            }
            callCompleted = true

            if (aiResponse.stopReason == "model_context_window_exceeded" && !didAttemptOverflowRecovery) {
                didAttemptOverflowRecovery = true
                val recovery = contextCompactor.compactIfNeeded(
                    currentState.messages,
                    compactionProvider,
                    context.sessionId.takeIf { context.turn == null },
                    force = true,
                    windowProvider = provider,
                    systemPrompt = systemPrompt,
                    tools = tools,
                    currentInputTokens = predictedInput,
                    onEvent = sendEvent,
                    persistence = context.turn?.persistence
                )
                if (recovery.compacted) {
                    currentState = currentState.copy(messages = recovery.messages)
                    currentBaselineUsage = 0
                    currentBaselineEstimate = 0
                    nextAction = AgentAction.InitRequest(recovery.messages, ContinuationReason.RECOVERABLE_FAILURE)
                }
            }

            if (nextAction == null) {
                currentBaselineEstimate = requestEstimate
                currentBaselineUsage = aiResponse.inputTokens
                sendEvent(
                    AgentEvent.ContextUsage(
                        if (currentBaselineUsage > 0) currentBaselineUsage else requestEstimate,
                        inputBudget,
                        currentBaselineUsage <= 0
                    )
                )
                val responseWithReasoning = if (stream.reasoning.isNotEmpty()) {
                    aiResponse.copy(reasoning = stream.reasoning.toString())
                } else {
                    aiResponse
                }

                callInputTokens = aiResponse.inputTokens
                callOutputTokens = aiResponse.outputTokens
                if (aiResponse.content.isNotBlank() || aiResponse.toolCalls.isNotEmpty() || attachments.isNotEmpty()) {
                    val persisted = kotlinx.coroutines.CompletableDeferred<Unit>()
                    sendEvent(
                        AgentEvent.AssistantText(
                            aiResponse.content,
                            aiResponse.toolCalls,
                            stream.reasoning.toString(),
                            aiResponse.signature ?: "",
                            aiResponse.inputTokens,
                            aiResponse.outputTokens,
                            aiResponse.cachedInputTokens,
                            aiResponse.thinkingBlocksJson ?: "",
                            attachments = attachments,
                            messageId = responseMessageId,
                            persisted = persisted,
                            ttfbMillis = stream.ttfbElapsed?.toInt(),
                            generationWindowMillis = stream.generationWindowMillis(callDurationMillis)
                        )
                    )
                    persisted.await()
                }
                nextAction = AgentAction.LlmResponse(
                    if (persistedImages.isNotEmpty()) responseWithReasoning.copy(images = persistedImages)
                    else responseWithReasoning,
                    messageId = responseMessageId
                )
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            callDurationMillis = (clock.elapsedRealtimeMs() - callStartElapsed).toInt()
            // 签名校验失败：按官方恢复步骤清掉报错位置及其后的 thinking 快照、落库，再重发一次。
            if (error is ThinkingSignatureInvalidException && stream.text.isEmpty() && stream.reasoning.isEmpty()) {
                val (stripped, changedIds) = stripThinkingSnapshots(currentState.messages, error.fromMessageId)
                if (changedIds.isNotEmpty()) {
                    currentState = currentState.copy(messages = stripped)
                    context.sessionId?.let { sessionId ->
                        runCatching { messagePersistenceUseCase.clearThinkingSnapshots(sessionId, changedIds) }
                    }
                    callError = error.message
                    nextAction = AgentAction.InitRequest(stripped, ContinuationReason.RECOVERABLE_FAILURE)
                }
            }
            if (!didAttemptOverflowRecovery && stream.text.isEmpty() && stream.reasoning.isEmpty() && isContextOverflow(error)) {
                didAttemptOverflowRecovery = true
                val recovery = contextCompactor.compactIfNeeded(
                    currentState.messages,
                    compactionProvider,
                    context.sessionId.takeIf { context.turn == null },
                    force = true,
                    windowProvider = provider,
                    systemPrompt = systemPrompt,
                    tools = tools,
                    currentInputTokens = predictedInput,
                    onEvent = sendEvent,
                    persistence = context.turn?.persistence
                )
                if (recovery.compacted) {
                    currentState = currentState.copy(messages = recovery.messages)
                    currentBaselineUsage = 0
                    currentBaselineEstimate = 0
                    callError = error.message
                    nextAction = AgentAction.InitRequest(recovery.messages, ContinuationReason.RECOVERABLE_FAILURE)
                }
            }
            if (nextAction == null) {
                val partial = stream.text.toString()
                val reasoning = stream.reasoning.toString()
                if (partial.isNotEmpty() || reasoning.isNotBlank()) {
                    sendEvent(AgentEvent.AssistantText(partial, emptyList(), reasoning, messageId = responseMessageId))
                }
                nextAction = AgentAction.LlmError("LLM 调用失败: ${error.message}")
                callError = error.message ?: error.javaClass.simpleName
            }
        } finally {
            recordRequestFinished(
                stream = stream,
                context = context,
                provider = provider,
                callStartElapsed = callStartElapsed,
                callStartWall = callStartWall,
                callDurationMillis = callDurationMillis,
                callCompleted = callCompleted,
                callError = callError,
                requestId = requestId,
                hookSessionId = hookSessionId,
                hookRunId = hookRunId,
                hookScope = hookScope,
                hookAgentName = hookAgentName,
                onCostRecorded = { recorded -> lastCallCostUsd = recorded }
            )
        }

        return LlmCallResult(
            currentState,
            currentBaselineEstimate,
            currentBaselineUsage,
            didCompactionAttemptFail,
            didAttemptOverflowRecovery,
            hookToolCalls,
            callInputTokens,
            callOutputTokens,
            lastCallCostUsd,
            checkNotNull(nextAction)
        )
    }

    private suspend fun recordRequestFinished(
        stream: StreamAccumulator,
        context: AgentContext,
        provider: AIProvider,
        callStartElapsed: Long,
        callStartWall: Long,
        callDurationMillis: Int?,
        callCompleted: Boolean,
        callError: String?,
        requestId: String,
        hookSessionId: String?,
        hookRunId: String,
        hookScope: String,
        hookAgentName: String?,
        onCostRecorded: (Double) -> Unit = {}
    ) {
        val durationMillis = callDurationMillis ?: (clock.elapsedRealtimeMs() - callStartElapsed).toInt()
        val usage = stream.finalResponse
        val status = when {
            callCompleted -> "success"
            callError != null -> "error"
            else -> "cancelled"
        }
        // §4-2：本地定价折算；calculator 缺失或模型无单价时返回 null，预算快照按 0.0 计入，不凭空收费。
        val providerType = when (provider) {
            is AnthropicAdapter -> ProviderType.ANTHROPIC
            is GeminiAdapter -> ProviderType.GEMINI
            else -> ProviderType.OPENAI
        }
        val costUsd: Double? = try {
            modelCostCalculator?.costUsd(
                providerId = provider.providerId.ifBlank { "" },
                providerType = providerType,
                model = provider.model,
                inputTokens = (usage?.inputTokens ?: 0).toLong(),
                cachedInputTokens = (usage?.cachedInputTokens ?: 0).toLong(),
                outputTokens = (usage?.outputTokens ?: 0).toLong(),
                cacheCreationTokens = (usage?.cacheCreationTokens ?: 0).toLong()
            )
        } catch (t: Throwable) {
            null
        }
        onCostRecorded(costUsd ?: 0.0)
        pluginHookDispatcher.dispatchRequestFinished(
            sessionId = hookSessionId,
            runId = hookRunId,
            requestId = requestId,
            mode = context.mode.name,
            scope = hookScope,
            agentName = hookAgentName,
            status = status,
            inputTokens = usage?.inputTokens ?: 0,
            outputTokens = usage?.outputTokens ?: 0,
            toolCalls = usage?.toolCalls?.size ?: 0,
            durationMs = durationMillis,
            stopReason = usage?.stopReason,
            errorCode = callError
        )
        runCatching {
            val reasoningPlan = reasoningPlanFor(provider, context.reasoningEffort)
            if (context.turn != null) {
                context.turn.persistence.recordLlmCall(
                    LlmCallStats(
                        providerId = provider.providerId.ifBlank { null },
                        model = provider.model,
                        kind = "chat",
                        inputTokens = usage?.inputTokens ?: 0,
                        outputTokens = usage?.outputTokens ?: 0,
                        cachedInputTokens = usage?.cachedInputTokens ?: 0,
                        durationMillis = durationMillis,
                        status = status,
                        errorMessage = callError,
                        stopReason = usage?.stopReason,
                        createdAt = callStartWall,
                        cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                        reasoningEffort = context.reasoningEffort,
                        reasoningWire = reasoningPlan.wireSummary(),
                        reasoningClampedFrom = reasoningPlan.clampedFrom(context.reasoningEffort),
                        ttfbMillis = stream.ttfbElapsed?.toInt(),
                        retryCount = stream.retryAttempts,
                        costUsd = costUsd
                    )
                )
            } else {
                llmCallRecordDao.insert(
                    LlmCallRecordEntity(
                        sessionId = context.sessionId,
                        providerId = provider.providerId.ifBlank { null },
                        model = provider.model,
                        reasoningEffort = context.reasoningEffort,
                        reasoningWire = reasoningPlan.wireSummary(),
                        reasoningClampedFrom = reasoningPlan.clampedFrom(context.reasoningEffort),
                        kind = "chat",
                        inputTokens = usage?.inputTokens ?: 0,
                        outputTokens = usage?.outputTokens ?: 0,
                        cachedInputTokens = usage?.cachedInputTokens ?: 0,
                        cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                        ttfbMillis = stream.ttfbElapsed?.toInt(),
                        durationMillis = durationMillis,
                        status = status,
                        errorMessage = callError,
                        stopReason = usage?.stopReason,
                        retryCount = stream.retryAttempts,
                        createdAt = callStartWall
                    )
                )
            }
        }
    }

    // Keep batch orchestration outside channelFlow so its suspend state machine stays bounded.
    private suspend fun executeToolBatch(
        toolCalls: List<ToolCall>,
        context: AgentContext,
        delegations: MutableMap<String, ToolDelegation>,
        hookSessionId: String?,
        hookRunId: String,
        hookScope: String,
        hookAgentName: String?,
        pendingIrreversible: AtomicInteger,
        sendEvent: suspend (AgentEvent) -> Unit
    ): Triple<AgentContext, List<ToolBatchResult>, SchedulerPlanMeta> {
        var currentContext = context
        val toolStartedAt = ConcurrentHashMap<String, Long>()
        toolCalls.forEach { toolCall ->
            if (toolCall.id !in delegations && (toolCall.name == "editFile" || toolCall.name == "writeFile")) {
                (toolCall.arguments["path"] as? JsonPrimitive)?.contentOrNull?.let { path ->
                    currentContext.sessionId?.let { sessionId ->
                        if (currentContext.turn == null || currentContext.turn.sessionRef is SessionRef.Room) {
                            checkpointManager.beforeFileModified(sessionId, path)
                        }
                    }
                }
            }
        }

        // ---- G4 台账决策：复用成功结果 / 拦截未知记录 / 允许本次执行 ----
        val ledgerRecords = mutableMapOf<String, SideEffectRecord>()
        val prebuiltResults = mutableMapOf<String, ToolBatchResult>()
        val allowedCalls = mutableListOf<ToolCall>()
        if (toolCalls.isNotEmpty()) {
            val sessionId = currentContext.sessionId
                ?: (currentContext.turn?.sessionRef as? SessionRef.Room)?.opaqueId
            for (call in toolCalls) {
                val record = buildSideEffectRecord(call, sessionId, hookRunId, SideEffectStatus.PENDING)
                val existing = sessionId?.let { sideEffectLedger.findCompleted(it, call.name, record.argsHash) }
                when (sideEffectLedger.decideReplay(record, existing)) {
                    ReplayDecision.SKIP_DUPLICATE -> {
                        // 既有 SUCCESS：复用上次成功结果，台账既有记录做结果配对，不再执行工具。
                        val summary = existing?.resultSummary ?: "（重复执行已跳过，复用上次成功结果）"
                        prebuiltResults[call.id] = ToolBatchResult(call.id, call.name, summary, false)
                        existing?.let { sideEffectLedger.markSuccess(it.callId, summary) }
                    }
                    ReplayDecision.BLOCK_UNKNOWN -> {
                        // UNKNOWN 记录：结果未核对，禁止盲目重放，返回配对错误观察。
                        val blocked = ToolResult.Error(
                            "结果待核对，禁止盲目重放：请先查询台账或外部状态确认上次调用结果。",
                            "RESULT_UNKNOWN"
                        ).toTransportString()
                        prebuiltResults[call.id] = ToolBatchResult(call.id, call.name, blocked, true)
                    }
                    ReplayDecision.ALLOW -> {
                        sideEffectLedger.begin(record)
                        ledgerRecords[call.id] = record
                        if (record.nature == ToolNature.IRREVERSIBLE) pendingIrreversible.incrementAndGet()
                        allowedCalls.add(call)
                    }
                }
            }
        }

        // ---- G5 依赖调度：并行组内并发，串行链依次执行；per-path Mutex 在执行层继续生效 ----
        val runResults = mutableMapOf<String, ToolRunResult>()
        var planMeta = SchedulerPlanMeta(0, 0, emptyList())
        if (allowedCalls.isNotEmpty()) {
            val scheduler = ToolDependencyScheduler { toolRegistry.getTool(it) }
            val plan = scheduler.schedule(allowedCalls)
            planMeta = SchedulerPlanMeta(
                parallelGroupCount = plan.parallelGroups.size,
                serialChainCount = plan.serialChains.size,
                notes = plan.notes
            )
            coroutineScope {
                val pathLocks = ConcurrentHashMap<String, Mutex>()

                suspend fun runOne(call: ToolCall): ToolRunResult {
                    toolStartedAt[call.id] = clock.elapsedRealtimeMs()
                    pluginHookDispatcher.dispatchToolStarted(
                        sessionId = hookSessionId,
                        runId = hookRunId,
                        callId = call.id,
                        toolName = call.name,
                        mode = currentContext.mode.name,
                        scope = hookScope,
                        agentName = hookAgentName
                    )
                    val run: suspend () -> ToolRunResult = {
                        val delegation = delegations[call.id]
                        val tool = toolRegistry.getTool(call.name)
                        if (delegation != null) {
                            runToolDelegate(delegation, hookRunId, call, sendEvent)
                        } else if (tool is StreamingAgentTool) {
                            runToolStream(tool, call, currentContext, sendEvent)
                        } else {
                            runToolSync(tool, call, currentContext)
                        }
                    }
                    // Same-path calls must remain serial; calls for different paths can still run concurrently.
                    val path = (call.arguments["path"] as? JsonPrimitive)?.contentOrNull
                    val locked: suspend () -> ToolRunResult = {
                        if (path.isNullOrBlank()) run()
                        else pathLocks.computeIfAbsent(path) { Mutex() }.withLock { run() }
                    }
                    return try {
                        val result = locked()
                        val record = ledgerRecords[call.id]
                        if (record != null) {
                            val summary = result.raw.take(2000)
                            if (result.isError) sideEffectLedger.markFailed(call.id, summary)
                            else sideEffectLedger.markSuccess(call.id, summary)
                            if (record.nature == ToolNature.IRREVERSIBLE) pendingIrreversible.decrementAndGet()
                        }
                        result
                    } catch (cancel: CancellationException) {
                        // 取消在途或结果无法核对：回填 UNKNOWN，避免不可逆动作在取消后被盲目重试。
                        ledgerRecords[call.id]?.let { record ->
                            sideEffectLedger.markUnknown(call.id, "执行被取消，结果未核对")
                            if (record.nature == ToolNature.IRREVERSIBLE) pendingIrreversible.decrementAndGet()
                        }
                        throw cancel
                    }
                }

                for (group in plan.parallelGroups) {
                    if (group.isEmpty()) continue
                    val deferreds = group.map { call -> async { runOne(call) } }
                    deferreds.awaitAll().forEachIndexed { index, result -> runResults[group[index].id] = result }
                }
                for (chain in plan.serialChains) {
                    for (call in chain) runResults[call.id] = runOne(call)
                }
            }
        }

        val batchResults = mutableListOf<ToolBatchResult>()
        toolCalls.forEach { toolCall ->
            delegations.remove(toolCall.id)
            val prebuilt = prebuiltResults[toolCall.id]
            if (prebuilt != null) {
                batchResults.add(prebuilt)
                return@forEach
            }
            val runResult = runResults[toolCall.id]
                ?: ToolRunResult(ToolResult.Error("工具未执行", "TOOL_NOT_EXECUTED").toTransportString(), true)
            var rawResult = runResult.raw
            var isError = runResult.isError
            val (newContext, updated) = checkAndUpdateMode(toolCall, isError, currentContext)
            if (updated) {
                val reason = (toolCall.arguments["reason"] as? JsonPrimitive)?.content?.trim()
                    ?: toolCall.arguments["reason"]?.toString()?.replace("\"", "")?.trim()
                    ?: ""
                sendEvent(AgentEvent.ModeChanged(newContext.mode, reason))

                if (currentContext.mode == AgentMode.PLAN && newContext.mode != AgentMode.PLAN) {
                    val choice = planApprovalManager.awaitApproval(reason, currentContext.sessionId)
                    if (choice == PlanApprovalChoice.APPROVE) {
                        currentContext = newContext
                        rawResult = appendPlanModeNotice(rawResult, buildModeSwitchNotice(newContext.mode))
                    } else {
                        currentContext = currentContext.withMode(AgentMode.PLAN)
                        rawResult = ToolResult.Error(
                            appContext.getString(R.string.plan_mode_refinement_requested),
                            "MODE_SWITCH_REJECTED"
                        ).toTransportString()
                        isError = true
                    }
                } else {
                    currentContext = newContext
                    rawResult = appendPlanModeNotice(rawResult, buildModeSwitchNotice(newContext.mode))
                }
            }
            if (!isError && hookSessionId != null) {
                val transform = pluginHookDispatcher.afterToolCall(
                    sessionId = hookSessionId,
                    runId = hookRunId,
                    callId = toolCall.id,
                    toolName = toolCall.name,
                    mode = currentContext.mode.name,
                    scope = hookScope,
                    agentName = hookAgentName,
                    data = { toolResultSuccessData(rawResult) }
                )
                transform.data?.let { rawResult = replaceToolResultData(rawResult, it) }
            }
            batchResults.add(ToolBatchResult(toolCall.id, toolCall.name, rawResult, isError, runResult.attachments, runResult.images))
        }

        batchResults.forEach { result ->
            val startedAt = toolStartedAt.remove(result.id)
            val duration = startedAt?.let { (clock.elapsedRealtimeMs() - it).toInt() } ?: 0
            pluginHookDispatcher.dispatchToolFinished(
                sessionId = hookSessionId,
                runId = hookRunId,
                callId = result.id,
                toolName = result.toolName,
                mode = currentContext.mode.name,
                scope = hookScope,
                agentName = hookAgentName,
                status = if (result.isError) "error" else "success",
                durationMs = duration
            )
        }

        val notifySessionId = currentContext.sessionId
        val notifications = if (notifySessionId != null && batchResults.isNotEmpty()) {
            agentNotificationCenter.peek(notifySessionId)
        } else {
            emptyList()
        }
        if (notifications.isNotEmpty()) {
            val modeChange = notifications.lastOrNull { it.kind == AgentNotificationKind.MODE_CHANGE }
            val newMode = modeChange?.newMode
            if (newMode != null) {
                currentContext = applyExternalModeChange(currentContext, newMode)
            }
            val last = batchResults.last()
            val outgoingNotifications = if (newMode != null) {
                notifications.map { item ->
                    if (item === modeChange) {
                        item.copy(detail = listOfNotNull(
                            item.detail?.takeIf { it.isNotBlank() },
                            buildExternalModeSwitchNotice(newMode).trim()
                        ).joinToString("\n\n"))
                    } else item
                }
            } else notifications
            batchResults[batchResults.lastIndex] = last.copy(
                result = eventInjector.inject(last.result, outgoingNotifications)
            )
        }

        batchResults.forEach { result ->
            val persisted = kotlinx.coroutines.CompletableDeferred<Unit>()
            sendEvent(
                AgentEvent.ToolCallFinished(
                    result.id,
                    result.toolName,
                    result.result,
                    result.isError,
                    attachments = result.attachments,
                    persisted = persisted
                )
            )
            persisted.await()
        }
        if (notifySessionId != null && notifications.isNotEmpty()) {
            agentNotificationCenter.ack(notifySessionId, notifications.map { it.seq })
        }
        return Triple(currentContext, batchResults, planMeta)
    }

    /**
     * 流式响应累计器：把 [AIProvider.completeStream] 的增量按时间窗口节流后推送，并保留最终响应与调用统计。
     *
     * 独立成类是为了不让 [executeEvents] 的协程状态机为每个增量都插入挂起点——那个 `channelFlow` 主体
     * 是本工程最大的协程方法，规模过大会被 ART 长期交给解释器执行。
     *
     * 节流：上游每个 chunk 都携带完整累积文本，逐条推送会让 ViewModel 端每秒重建几十次状态、
     * UI 端反复重启打字机协程。按时间窗口合并，窗口内只保留最新累积文本，到窗口边界才发送，
     * 把下游事件频率压到 ~16/s；打字机渲染本身有 100ms 节流，少发中间态无感知。
     */
    internal class StreamAccumulator(
        private val callStartElapsed: Long,
        private val responseMessageId: String,
        private val materialize: (StringBuilder) -> String = { it.toString() },
        private val emit: suspend (AgentEvent) -> Unit,
        private val clock: WorkflowClock = WorkflowClock.SystemDefault
    ) {
        private companion object {
            const val DELTA_THROTTLE_MS = 60L
        }

        /** 累积正文（节流推送与最终落库都用它）。 */
        val text = StringBuilder()

        /** 累积思考内容。 */
        val reasoning = StringBuilder()

        var finalResponse: AIResponse? = null
        var ttfbElapsed: Long? = null
        var durationElapsed: Long? = null
        private var requestStartElapsed = callStartElapsed
        var retryAttempts = 0

        private var textDirty = false
        private var reasoningDirty = false
        private var lastTextSentAt = 0L
        private var lastReasoningSentAt = 0L

        suspend fun onChunk(chunk: AIStreamChunk) {
            when (chunk) {
                is AIStreamChunk.RequestQueued -> emit(AgentEvent.RequestQueued(chunk.requestsAhead))
                AIStreamChunk.RequestStarted -> {
                    requestStartElapsed = clock.elapsedRealtimeMs()
                    emit(AgentEvent.RequestStarted)
                }
                is AIStreamChunk.TextDelta -> {
                    markTtfb()
                    text.append(chunk.text)
                    textDirty = true
                    val now = clock.elapsedRealtimeMs()
                    if (now - lastTextSentAt >= DELTA_THROTTLE_MS) {
                        flushText()
                        lastTextSentAt = now
                    }
                }
                is AIStreamChunk.ReasoningDelta -> {
                    // 思考内容也算首字（推理模型先吐思考再吐正文）
                    markTtfb()
                    reasoning.append(chunk.text)
                    reasoningDirty = true
                    val now = clock.elapsedRealtimeMs()
                    if (now - lastReasoningSentAt >= DELTA_THROTTLE_MS) {
                        flushReasoning()
                        lastReasoningSentAt = now
                    }
                }
                is AIStreamChunk.Retrying -> {
                    retryAttempts = maxOf(retryAttempts, chunk.attempt)
                    reset()
                    emit(AgentEvent.Retrying(chunk.attempt, chunk.maxRetries, chunk.error))
                }
                is AIStreamChunk.KeySwitched -> {
                    reset()
                    emit(AgentEvent.KeySwitched(chunk.newIndex, chunk.total))
                }
                is AIStreamChunk.Final -> {
                    // 纯工具调用轮没有文本/思考增量，Final 是首个内容事件，兜底记为 TTFB
                    markTtfb()
                    durationElapsed = clock.elapsedRealtimeMs() - requestStartElapsed
                    finalResponse = chunk.response
                }
                is AIStreamChunk.ToolCallDeclared -> {
                    // 工具名先于参数到达：立刻告诉 UI「模型准备调什么」，
                    // 免得长参数流式期间一直停在「正在思考」。
                    markTtfb()
                    emit(AgentEvent.ToolCallPreparing(chunk.name))
                }
            }
        }

        /** 补发窗口内压着的最后一段文本（流结束时调用）。 */
        suspend fun flush() {
            flushText()
            flushReasoning()
        }

        fun generationWindowMillis(totalDurationMillis: Int?): Int? {
            val ttfb = ttfbElapsed ?: return null
            val duration = totalDurationMillis ?: return null
            return (duration - ttfb.toInt()).takeIf { it > 0 }
        }

        private fun markTtfb() {
            if (ttfbElapsed == null) {
                ttfbElapsed = clock.elapsedRealtimeMs() - requestStartElapsed
            }
        }

        /** 重试/换 Key 后重放：丢弃已推送内容，避免新旧文本拼接。 */
        private fun reset() {
            text.setLength(0)
            reasoning.setLength(0)
            textDirty = false
            reasoningDirty = false
            ttfbElapsed = null
            durationElapsed = null
            lastTextSentAt = 0L
            lastReasoningSentAt = 0L
        }

        private suspend fun flushText() {
            if (!textDirty) return
            textDirty = false
            emit(AgentEvent.AssistantDelta(materialize(text), responseMessageId))
        }

        private suspend fun flushReasoning() {
            if (!reasoningDirty) return
            reasoningDirty = false
            emit(AgentEvent.ReasoningDelta(materialize(reasoning), responseMessageId))
        }
    }

    private fun isContextOverflow(error: Throwable): Boolean {
        if (error is StreamApiException && error.code == "context_window_exceeded") return true
        val text = error.message.orEmpty().lowercase()
        return listOf("context_length_exceeded", "context_window_exceeded", "maximum context length",
            "prompt is too long", "input token limit").any { it in text }
    }

    /**
     * 清掉 [fromMessageId] 及其后所有 assistant 消息的 thinking 快照。
     * 定位失败时清理全部（官方允许的变体）；thinking 文本本身保留，只去掉回传用的签名与快照。
     */
    private fun stripThinkingSnapshots(
        messages: List<AgentMessage>,
        fromMessageId: String?
    ): Pair<List<AgentMessage>, List<String>> {
        val start = fromMessageId
            ?.let { id -> messages.indexOfFirst { it.id == id } }
            ?.takeIf { it >= 0 }
            ?: 0
        val changedIds = mutableListOf<String>()
        val stripped = messages.mapIndexed { index, message ->
            if (
                index >= start &&
                message is AgentMessage.AssistantMessage &&
                (message.signature.isNotEmpty() || message.thinkingBlocksJson.isNotEmpty())
            ) {
                changedIds.add(message.id)
                message.copy(signature = "", thinkingBlocksJson = "")
            } else {
                message
            }
        }
        return stripped to changedIds
    }

    private suspend fun runToolSync(tool: AgentTool?, toolCall: ToolCall, context: AgentContext): ToolRunResult {
        val name = toolCall.name
        if (tool == null) {
            return ToolRunResult(ToolResult.Error("工具 $name 不存在", "TOOL_NOT_FOUND").toTransportString(), true)
        }
        return try {
            // 工具实现在此被调用；工作流本身在主线程收集，故统一切到 IO——避免远程模式下工具里的
            // 同步文件/网络 IO 阻塞主线程。依赖主线程的工具（浏览器）在自身实现内已切回 Main。
            withContext(Dispatchers.IO) {
                val result = tool.executeWithContext(toolCall.arguments, context)
                val attachments = if (name == "sendFile" || name == "generateImage") extractAttachments(result) else emptyList()
                val images = if (result is ToolResult.Success) result.images else emptyList()
                val transportResult = if (attachments.isNotEmpty()) stripAttachments(result) else result
                val processed = toolOutputStore.process(name, toolCall.id, transportResult)
                ToolRunResult(processed.toTransportString(), processed is ToolResult.Error, attachments, images)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolRunResult(ToolResult.Error("工具执行失败: ${e.message}", "TOOL_EXECUTION_FAILED").toTransportString(), true)
        }
    }

    private suspend fun runToolDelegate(
        delegation: ToolDelegation,
        runId: String,
        toolCall: ToolCall,
        onEvent: suspend (AgentEvent) -> Unit
    ): ToolRunResult = withContext(Dispatchers.IO) {
        val live = StringBuilder()
        var lastEmitMs = 0L
        val result = pluginHookDispatcher.executeDelegatedTool(
            delegation, runId, toolCall.id, toolCall.name, JsonObject(toolCall.arguments)
        ) { chunk ->
            live.append(chunk).append('\n')
            if (live.length > LIVE_TAIL_CHARS) live.delete(0, live.length - LIVE_TAIL_CHARS)
            val now = clock.nowMs()
            if (now - lastEmitMs >= PROGRESS_INTERVAL_MS) {
                lastEmitMs = now
                onEvent(AgentEvent.ToolCallProgress(toolCall.id, toolCall.name, live.toString()))
            }
        }
        val processed = toolOutputStore.process(toolCall.name, toolCall.id, result)
        ToolRunResult(processed.toTransportString(), processed is ToolResult.Error)
    }

    private suspend fun activeModelSupportsVision(context: AgentContext): Boolean {
        val turn = context.turn
        val config = if (turn?.providerId.isNullOrBlank()) {
            resolveProviderConfig(context.sessionId)
        } else {
            findProviderConfig(turn.providerId!!)?.copy(
                selectedModel = turn.model?.takeIf { it.isNotBlank() } ?: turn.model.orEmpty()
            )
        } ?: return false
        val metadata = modelMetadataService.resolve(config.id, config.type, config.effectiveModel)
        return metadata.supportsVision
    }

    /**
     * 发送前按模型视觉能力处理消息中的图片：
     * - 支持 vision：原样返回。
     * - 不支持：剥离所有图片（仅影响本次发送，不动持久化数据），历史/输入中的图片不会原样发给
     *   非多模态模型导致请求失败；切回多模态模型后图片上下文仍可正常使用。
     */
    private fun sanitizeImagesForModel(
        messages: List<AgentMessage>,
        supportsVision: Boolean
    ): List<AgentMessage> {
        if (supportsVision) return messages
        return messages.map { msg ->
            when (msg) {
                is AgentMessage.UserMessage ->
                    if (msg.images.isEmpty()) msg
                    else msg.copy(images = emptyList(), content = msg.content.ifBlank { "（图片已省略：当前模型不支持图片输入）" })
                is AgentMessage.ToolResultMessage ->
                    if (msg.images.isEmpty()) msg else msg.copy(images = emptyList())
                is AgentMessage.AssistantMessage -> msg
            }
        }
    }

    /**
     * 压缩轮专用 provider 解析。若用户配置了压缩专用模型且 provider 存在、已启用、有 apiKey，
     * 则返回全新的独立 AIProvider 实例；否则返回 null（沿用当前聊天模型）。
     */
    private suspend fun resolveCompactionFallbackProvider(sessionId: String? = null): AIProvider? {
        val providerId = compactionModelSettingsRepository.getCompactionProviderId().trim()
        if (providerId.isEmpty()) return null
        val model = compactionModelSettingsRepository.getCompactionModel().trim()
        if (model.isEmpty()) return null
        val config = aiProviderRepository.getProviderById(providerId) ?: return null
        if (!config.isEnabled || !config.hasUsableApiKey) return null
        return createStandaloneProvider(config.copy(selectedModel = model), sessionId)
    }

    /**
     * 标题生成专用 provider 解析。若用户配置了标题总结专用模型且 provider 存在、已启用、有 apiKey，
     * 则返回全新的独立 AIProvider 实例；否则返回 null（沿用当前聊天模型）。
     */
    private suspend fun resolveTitleFallbackProvider(sessionId: String?): AIProvider? {
        val providerId = titleModelSettingsRepository.getTitleProviderId().trim()
        if (providerId.isEmpty()) return null
        val model = titleModelSettingsRepository.getTitleModel().trim()
        if (model.isEmpty()) return null
        val config = aiProviderRepository.getProviderById(providerId) ?: return null
        if (!config.isEnabled || !config.hasUsableApiKey) return null
        return createStandaloneProvider(config.copy(selectedModel = model), sessionId)
    }

    /**
     * 为新建会话生成标题：默认跟随当前聊天模型，配置了标题总结专用模型则用之。
     * 提示词来自 [SystemPromptProvider] 的 `agent/title-generator.md`。
     * 生成失败或取不到标题时返回 null（调用方保留临时标题）。
     */
    override suspend fun generateTitle(sessionId: String, request: String): String? = runCatching {
        val provider = resolveTitleFallbackProvider(sessionId) ?: getEffectiveProvider(sessionId)
        val prompt = promptProvider.resolvePrompt(TITLE_GENERATOR_FILE)
            .replace(LEADING_COMMENT, "")
        val callStartWall = clock.nowMs()
        val callStartElapsed = clock.elapsedRealtimeMs()
        var callCompleted = false
        var callError: String? = null
        var usage: AIResponse? = null
        val response = try {
            val resp = provider.complete(
                systemPrompt = prompt,
                messages = listOf(AgentMessage.UserMessage(content = request)),
                tools = emptyList()
            )
            usage = resp
            callCompleted = true
            resp
        } catch (e: CancellationException) {
            callError = "cancelled"
            throw e
        } catch (e: Exception) {
            callError = e.message ?: e.javaClass.simpleName
            throw e
        } finally {
            val durationMillis = (clock.elapsedRealtimeMs() - callStartElapsed).toInt()
            runCatching {
                llmCallRecordDao.insert(
                    LlmCallRecordEntity(
                        sessionId = sessionId,
                        providerId = provider.providerId.ifBlank { null },
                        model = provider.model,
                        kind = "title",
                        inputTokens = usage?.inputTokens ?: 0,
                        outputTokens = usage?.outputTokens ?: 0,
                        cachedInputTokens = usage?.cachedInputTokens ?: 0,
                        cacheCreationTokens = usage?.cacheCreationTokens ?: 0,
                        ttfbMillis = null,
                        durationMillis = durationMillis,
                        status = if (callCompleted) "success" else "error",
                        errorMessage = callError,
                        stopReason = usage?.stopReason,
                        createdAt = callStartWall
                    )
                )
            }
        }
        response.content.trim().take(TITLE_MAX_CHARS).ifBlank { null }
    }.onFailure { e ->
        FileLogger.w(TAG, "生成会话标题失败", e)
    }.getOrNull()

    override suspend fun generateCommitMessage(diff: String): String? = runCatching {
        if (diff.isBlank()) return@runCatching null
        val provider = getEffectiveProvider(sessionId = null)
        val prompt = promptProvider.resolvePrompt(COMMIT_GENERATOR_FILE)
            .replace(LEADING_COMMENT, "")
        val truncatedDiff = diff.take(12000)
        val resp = provider.complete(
            systemPrompt = prompt,
            messages = listOf(AgentMessage.UserMessage(content = "git diff:\n```diff\n$truncatedDiff\n```")),
            tools = emptyList()
        )
        val line = resp.content.lines().firstOrNull { it.isNotBlank() }?.trim()
            ?.removeSurrounding("`")
            ?.removePrefix("\"")
            ?.removeSuffix("\"")
            ?.trim()
        line?.take(100)?.ifBlank { null }
    }.onFailure { e ->
        FileLogger.w(TAG, "生成提交信息失败", e)
    }.getOrNull()

    private suspend fun runToolStream(
        tool: StreamingAgentTool, 
        toolCall: ToolCall,
        context: AgentContext,
        onEvent: suspend (AgentEvent) -> Unit
    ): ToolRunResult {
        return try {
            // 同 runToolSync：流式工具也可能在主线程收集上下文里被驱动，统一切 IO。
            withContext(Dispatchers.IO) {
                val live = StringBuilder()
                var lastEmitMs = 0L
                var finalResult: ToolResult? = null
                tool.executeStream(toolCall.arguments, context).collect { ev ->
                    when (ev) {
                        is ToolStreamEvent.Progress -> {
                            live.append(ev.chunk).append('\n')
                            if (live.length > LIVE_TAIL_CHARS) {
                                live.delete(0, live.length - LIVE_TAIL_CHARS)
                            }
                            val now = clock.nowMs()
                            if (now - lastEmitMs >= PROGRESS_INTERVAL_MS) {
                                lastEmitMs = now
                                onEvent(AgentEvent.ToolCallProgress(toolCall.id, toolCall.name, live.toString()))
                            }
                        }
                        is ToolStreamEvent.Completed -> finalResult = ev.result
                    }
                }
                val result = finalResult ?: ToolResult.Error("流式工具未返回结果", "MISSING_STREAM_RESULT")
                val processed = toolOutputStore.process(toolCall.name, toolCall.id, result)
                val images = if (result is ToolResult.Success) result.images else emptyList()
                ToolRunResult(processed.toTransportString(), processed is ToolResult.Error, images = images)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolRunResult(ToolResult.Error("工具执行失败: ${e.message}", "TOOL_EXECUTION_FAILED").toTransportString(), true)
        }
    }

    /**
     * 把模型直出的图片（base64）落盘到 `~/.aicode/generated-images/`，返回带容器路径的 images
     * 与一一对应的 UI 附件（附件只带路径不含 base64，落库不撑爆数据库行）。
     */
    private suspend fun persistModelImages(images: List<AgentImage>): Pair<List<AgentImage>, List<AgentAttachment>> =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val persisted = mutableListOf<AgentImage>()
            val attachments = mutableListOf<AgentAttachment>()
            images.forEach { image ->
                runCatching {
                    val estimatedBytes = image.base64Data.length.toLong() * 3 / 4
                    if (estimatedBytes > MAX_GENERATED_IMAGE_BYTES) return@runCatching
                    val bytes = Base64.decode(image.base64Data, Base64.DEFAULT)
                    if (bytes.isEmpty() || bytes.size > MAX_GENERATED_IMAGE_BYTES) return@runCatching
                    val unique = "${clock.nowMs()}_${UUID.randomUUID().toString().take(8)}"
                    val targetPath = "$GENERATED_IMAGE_DIR/gen_$unique.${extForMime(image.mimeType)}"
                    fileAccess.writeBytes(targetPath, bytes, overwrite = false)
                    val displayPath = fileAccess.toDisplayPath(targetPath)
                    val localFile = fileAccess.copyToLocal(targetPath)
                    persisted.add(image.copy(path = displayPath))
                    attachments.add(
                        AgentAttachment(
                            fileName = targetPath.substringAfterLast('/'),
                            containerPath = displayPath,
                            localPath = localFile.absolutePath,
                            mimeType = image.mimeType,
                            sizeBytes = bytes.size.toLong(),
                            isImage = true
                        )
                    )
                }
            }
            persisted to attachments
        }

    private fun extForMime(mime: String): String = when (mime.lowercase()) {
        "image/jpeg" -> "jpg"
        "image/webp" -> "webp"
        else -> "png"
    }

    private fun applyExternalModeChange(context: AgentContext, newMode: AgentMode): AgentContext {
        val previousMode = context.mode
        return if (newMode == AgentMode.PLAN) {
            context.withMode(
                mode = AgentMode.PLAN,
                modeBeforePlan = if (previousMode != AgentMode.PLAN) previousMode else context.modeBeforePlan
            )
        } else {
            context.withMode(mode = newMode, modeBeforePlan = null)
        }
    }

    private fun checkAndUpdateMode(toolCall: ToolCall, isError: Boolean, currentContext: AgentContext): Pair<AgentContext, Boolean> {
        if (toolCall.name == "planMode" && !isError) {
            val action = (toolCall.arguments["action"] as? JsonPrimitive)?.content?.trim()?.lowercase()
                ?: toolCall.arguments["action"]?.toString()?.replace("\"", "")?.trim()?.lowercase()
            when (action) {
                // 进入 PLAN 时记住当前模式；退出时恢复到它（AUTO→PLAN 的规划往返结束后回到 AUTO 而非 BUILD）。
                "enter" -> if (currentContext.mode != AgentMode.PLAN) {
                    return currentContext.withMode(
                        mode = AgentMode.PLAN,
                        modeBeforePlan = currentContext.mode
                    ) to true
                }
                "exit" -> if (currentContext.mode == AgentMode.PLAN) {
                    return currentContext.withMode(
                        mode = currentContext.modeBeforePlan ?: AgentMode.BUILD,
                        modeBeforePlan = null
                    ) to true
                }
            }
        }
        return currentContext to false
    }

    /**
     * 当前模式提醒：随最新用户消息注入（借鉴 opencode SessionReminders 的思路）。
     * 模式提示词不进 system——一旦切换就要重建 system、打断前缀缓存；
     * 改为消息级提醒：每次用户请求拼在最新用户消息末尾，位置在消息流尾部，前缀保持稳定。
     */
    private fun buildModeReminder(mode: AgentMode): String? = when (mode) {
        AgentMode.PLAN -> promptProvider.resolvePrompt(MODE_REMINDER_PLAN_FILE)
            .replace(LEADING_COMMENT, "")
            .trim()
            .let { "【模式提醒】$it" }
        AgentMode.AUTO -> promptProvider.resolvePrompt(MODE_REMINDER_AUTO_FILE)
            .replace(LEADING_COMMENT, "")
            .trim()
            .let { "【模式提醒】$it" }
        AgentMode.EXPERT -> promptProvider.resolvePrompt(MODE_REMINDER_EXPERT_FILE)
            .replace(LEADING_COMMENT, "")
            .trim()
            .let { "【模式提醒】$it" }
        AgentMode.BUILD -> null
    }

    /**
     * 取本次应注入的模式提醒：仅当模式与上次注入时不同（含首次）才返回文本并记录，否则为 null。
     */
    private fun takeModeReminderIfChanged(sessionId: String?, mode: AgentMode): String? {
        if (sessionId == null) return buildModeReminder(mode)
        if (lastInjectedMode[sessionId] == mode) return null
        lastInjectedMode[sessionId] = mode
        return buildModeReminder(mode)
    }

    /** 工具调用成功后写入 planMode 结果 data 的模式状态通知（当轮即可见）。 */
    private fun buildModeSwitchNotice(mode: AgentMode): String = when (mode) {
        AgentMode.PLAN -> promptProvider.resolvePrompt(MODE_REMINDER_PLAN_FILE)
            .replace(LEADING_COMMENT, "")
            .trim()
        AgentMode.BUILD -> "【模式切换】" + appContext.getString(R.string.plan_mode_approved_build)
        AgentMode.AUTO -> "【模式切换】" + appContext.getString(R.string.plan_mode_approved_auto)
        AgentMode.EXPERT -> "【模式切换】" + appContext.getString(R.string.plan_mode_approved_expert)
    }

    /** 界面手动切换时写入模式通知 detail 的提示，区分计划审批与用户直接切换。 */
    private fun buildExternalModeSwitchNotice(mode: AgentMode): String = when (mode) {
        AgentMode.PLAN -> promptProvider.resolvePrompt(MODE_REMINDER_PLAN_FILE)
            .replace(LEADING_COMMENT, "")
            .trim()
        AgentMode.BUILD -> "【模式切换】" + appContext.getString(R.string.plan_mode_external_build)
        AgentMode.AUTO -> "【模式切换】" + appContext.getString(R.string.plan_mode_external_auto)
        AgentMode.EXPERT -> "【模式切换】" + appContext.getString(R.string.plan_mode_external_expert)
    }

    /**
     * 从 sendFile 工具结果的 `files` 数组提取文件卡片元数据（含宿主本地路径，供 UI 打开文件用）。
     * 任一文件缺关键字段则整体返回空（与 sendFile 的原子语义一致）。
     */
    private fun extractAttachments(result: ToolResult): List<AgentAttachment> {
        val data = (result as? ToolResult.Success)?.data as? JsonObject ?: return emptyList()
        val files = data["files"] as? JsonArray ?: return emptyList()
        val attachments = files.mapNotNull { elem ->
            val obj = elem as? JsonObject ?: return@mapNotNull null
            val path = obj["path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val localPath = obj["local_path"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull ?: path.substringAfterLast('/')
            val mimeType = obj["mime_type"]?.jsonPrimitive?.contentOrNull ?: "application/octet-stream"
            AgentAttachment(
                fileName = name,
                containerPath = path,
                localPath = localPath,
                mimeType = mimeType,
                sizeBytes = obj["size_bytes"]?.jsonPrimitive?.longOrNull ?: 0L,
                isImage = obj["is_image"]?.jsonPrimitive?.booleanOrNull ?: mimeType.startsWith("image/")
            )
        }
        return if (attachments.size == files.size) attachments else emptyList()
    }

    /** 从回传给模型的 sendFile 结果中剥离宿主本地路径（模型只应看到容器路径）。 */
    private fun toolResultSuccessData(raw: String): JsonElement? {
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return null
        if ((obj["status"] as? JsonPrimitive)?.contentOrNull != "success") return null
        return obj["data"]
    }

    private fun replaceToolResultData(raw: String, data: JsonElement): String {
        val obj = runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull() ?: return raw
        return JsonObject(obj.toMutableMap().apply { this["data"] = data }).toString()
    }

    private fun stripAttachments(result: ToolResult): ToolResult {
        val success = result as? ToolResult.Success ?: return result
        val data = success.data as? JsonObject ?: return result
        val strippedFiles = (data["files"] as? JsonArray)?.map { elem ->
            val obj = elem as? JsonObject ?: return@map elem
            JsonObject(obj.toMutableMap().apply { remove("local_path") })
        } ?: return result
        val strippedData = data.toMutableMap().apply {
            this["files"] = JsonArray(strippedFiles)
            this["files_attached"] = JsonPrimitive(true)
        }
        return ToolResult.Success(JsonObject(strippedData))
    }

    private suspend fun requestPermissionIfNeeded(
        tool: AgentTool?,
        callId: String,
        arguments: Map<String, JsonElement>,
        argsPreview: String,
        mode: AgentMode,
        sessionId: String?,
        runId: String,
        scope: String,
        agentName: String?,
        excludedPluginId: String? = null
    ): PermissionCheckResult {
        if (tool == null) {
            return PermissionCheckResult(true)
        }

        // planMode 退出 PLAN 时，后续会有计划审查面板兜底用户决策，
        // 此处权限弹窗冗余，直接放行；进入 PLAN 的方向无后续审查面板，仍走权限弹窗。
        if (tool.name == "planMode" && mode == AgentMode.PLAN) {
            val action = (arguments["action"] as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()
            if (action == "exit") {
                return PermissionCheckResult(true)
            }
        }

        val eval = policyEngine.evaluate(tool, tool.name, arguments, mode, null, runId)
        if (eval.verdict == ToolPermissionPolicyEngine.Verdict.DENY) {
            val reason = eval.denyReason ?: "该工具被项目安全规则策略禁止执行"
            val code = if (mode == AgentMode.PLAN) "PLAN_MODE_REJECTED" else "SYSTEM_DENIED"
            return PermissionCheckResult(false, reason, code)
        }

        if (tool.permissionPolicy == ToolPermissionPolicy.AUTO_APPROVE) {
            return PermissionCheckResult(true)
        }

        return when (eval.verdict) {
            ToolPermissionPolicyEngine.Verdict.ALLOW -> PermissionCheckResult(true)
            ToolPermissionPolicyEngine.Verdict.DENY -> PermissionCheckResult(false)
            ToolPermissionPolicyEngine.Verdict.ASK -> {
                // 模式切换仍由本人确认；高危 ASK（Shizuku、elevate、配置修改、
                // 删除子代理、危险 rm）同样进入代审核链。
                if (tool.name != "planMode") {
                    val review = pluginHookDispatcher.reviewPermission(
                        runId = runId,
                        sessionId = sessionId,
                        mode = mode.name,
                        scope = scope,
                        agentName = agentName,
                        callId = callId,
                        toolName = tool.name,
                        arguments = JsonObject(arguments),
                        excludedPluginId = excludedPluginId
                    )
                    when (review.decision) {
                        PermissionReviewDecision.ALLOW -> return PermissionCheckResult(true)
                        PermissionReviewDecision.DENY -> return PermissionCheckResult(
                            approved = false,
                            denyReason = review.reason ?: "插件代审核拒绝了该工具调用",
                            errorCode = StopReason.PLUGIN_REVIEW_DENIED_CODE
                        )
                        PermissionReviewDecision.PASS -> Unit
                    }
                }
                val base = tool.buildPermissionRequest(callId, arguments, argsPreview)
                val request = base.copy(
                    title = eval.askTitle ?: base.title,
                    rememberablePatterns = eval.rememberablePatterns,
                    rememberDisabledReason = eval.rememberDisabledReason,
                    sessionId = sessionId.orEmpty()
                )
                when (permissionManager.awaitApproval(request)) {
                    PermissionChoice.REJECT -> PermissionCheckResult(
                        approved = false,
                        denyReason = "用户拒绝执行该工具",
                        errorCode = StopReason.USER_REJECTED_CODE
                    )
                    PermissionChoice.ONCE -> {
                        if (tool.name == ToolPermissionPolicyEngine.PHONE_CONTROL_TOOL) {
                            policyEngine.markPhoneControlTaskConfirmed(runId)
                        }
                        PermissionCheckResult(true)
                    }
                    PermissionChoice.ALWAYS -> {
                        if (eval.rememberablePatterns.isNotEmpty()) {
                            policyEngine.remember(tool.name, eval.rememberablePatterns, PermissionScope.PROJECT)
                        }
                        if (tool.name == ToolPermissionPolicyEngine.PHONE_CONTROL_TOOL) {
                            policyEngine.markPhoneControlTaskConfirmed(runId)
                        }
                        PermissionCheckResult(true)
                    }
                }
            }
        }
    }
}

internal fun appendPlanModeNotice(rawToolResult: String, notice: String): String {
    val result = Json.parseToJsonElement(rawToolResult).jsonObject
    val data = result.getValue("data").jsonPrimitive.content
    return JsonObject(result + ("data" to JsonPrimitive("$data\n\n${notice.trim()}"))).toString()
}
