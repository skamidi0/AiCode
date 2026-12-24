package com.aicode.feature.agent.domain.audit

import com.aicode.feature.agent.domain.model.AgentMessage

/**
 * 四层显式状态包（审计 G1）：目标 / 进展 / 事实 / 能力。
 * 用于审计记录与（可选）上下文附加；不改变既有 system prompt 拼装顺序。
 */
data class GoalLayer(
    val goalText: String? = null,
    val constraints: List<String> = emptyList(),
    val negations: List<String> = emptyList()
)

data class ProgressLayer(
    val completed: List<String> = emptyList(),
    val keyEvidence: List<String> = emptyList(),
    val pendingTodos: List<String> = emptyList()
)

data class FactsLayer(
    val observations: List<String> = emptyList(),
    val rejectionReasons: List<String> = emptyList(),
    val latestExternalState: String? = null
)

data class CapabilityLayer(
    val availableTools: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val notes: String? = null
)

data class AgentStatePackage(
    val goalLayer: GoalLayer = GoalLayer(),
    val progressLayer: ProgressLayer = ProgressLayer(),
    val factsLayer: FactsLayer = FactsLayer(),
    val capabilityLayer: CapabilityLayer = CapabilityLayer()
)

/**
 * 纯数据组装器：从历史消息、当前用户请求与工具清单重建四层状态包。
 *
 * 只做内存内字段归集，不调用 provider / 数据库；历史字段缺失、文本格式异常时
 * 一律降级为空列表 / null，不抛异常。后续工作流在每轮进入 LLM 请求前调用一次。
 */
object AgentStatePackageBuilder {
    private const val MAX_SNIPPET_CHARS = 240
    private const val MAX_OBSERVATIONS = 12

    /** 否定性约束关键词（中英文）；命中即归入 [GoalLayer.negations]。 */
    private val NEGATION_PATTERN = Regex(
        """(不要|不能|不准|禁止|别|无需|避免|never|without|do not|don't|must not|should not)""",
        RegexOption.IGNORE_CASE
    )

    fun build(
        history: List<AgentMessage> = emptyList(),
        userRequest: String? = null,
        availableTools: List<String> = emptyList()
    ): AgentStatePackage {
        val goalLayer = buildGoalLayer(userRequest)
        val (progressLayer, factsLayer) = buildProgressAndFacts(history)
        val capabilityLayer = CapabilityLayer(
            availableTools = availableTools.distinct(),
            permissions = emptyList(),
            notes = null
        )
        return AgentStatePackage(
            goalLayer = goalLayer,
            progressLayer = progressLayer,
            factsLayer = factsLayer,
            capabilityLayer = capabilityLayer
        )
    }

    private fun buildGoalLayer(userRequest: String?): GoalLayer {
        val request = userRequest?.trim().orEmpty()
        if (request.isBlank()) return GoalLayer()

        val lines = request.lines()
            .map { it.trim() }
            .filter { it.isNotBlank() }
        val constraints = mutableListOf<String>()
        val negations = mutableListOf<String>()
        for (line in lines) {
            if (NEGATION_PATTERN.containsMatchIn(line)) {
                negations.add(summarize(line))
            } else {
                constraints.add(summarize(line))
            }
        }
        return GoalLayer(
            goalText = summarize(request),
            constraints = constraints.distinct(),
            negations = negations.distinct()
        )
    }

    private fun buildProgressAndFacts(history: List<AgentMessage>): Pair<ProgressLayer, FactsLayer> {
        val completed = mutableListOf<String>()
        val keyEvidence = mutableListOf<String>()
        val observations = mutableListOf<String>()

        for (message in history) {
            runCatching {
                when (message) {
                    is AgentMessage.ToolResultMessage -> {
                        val snippet = summarize(message.result)
                        if (snippet.isNotBlank()) {
                            observations.add(snippet)
                            completed.add(message.toolName)
                            keyEvidence.add("${message.toolName}: $snippet")
                        }
                    }
                    is AgentMessage.AssistantMessage -> {
                        val text = summarize(message.content)
                        if (text.isNotBlank()) keyEvidence.add(text)
                    }
                    is AgentMessage.UserMessage -> Unit
                }
            }
        }

        val boundedObservations = observations.takeLast(MAX_OBSERVATIONS)
        val factsLayer = FactsLayer(
            observations = boundedObservations,
            rejectionReasons = emptyList(),
            latestExternalState = boundedObservations.lastOrNull()
        )
        val progressLayer = ProgressLayer(
            completed = completed.distinct(),
            keyEvidence = keyEvidence.distinct().takeLast(MAX_OBSERVATIONS),
            pendingTodos = emptyList()
        )
        return progressLayer to factsLayer
    }

    private fun summarize(text: String): String {
        val trimmed = text.replace(Regex("\\s+"), " ").trim()
        return if (trimmed.length <= MAX_SNIPPET_CHARS) trimmed else trimmed.take(MAX_SNIPPET_CHARS)
    }
}
