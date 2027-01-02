package com.aicode.feature.agent.domain.workflow

import com.aicode.feature.agent.domain.audit.SideEffectHasher
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.tool.ToolCall

/**
 * 无进展空转守卫的纯函数辅助（审计 G3 / §4-5）。
 *
 * 从 [StatefulAgentWorkflow] 抽离，无 Android / Room 依赖，可直接构造消息列表与
 * ToolCall 列表单测：结果指纹、动作签名、streak 递增 / 清零、达到阈值判定。
 * 生产判定口径与既有实现保持一致，不改变阈值数值或状态机转移。
 */
object ProgressGuard {

    /** 最近若干条工具结果文本指纹；结果文本内容变化视为产生新事实。 */
    fun factFingerprint(messages: List<AgentMessage>): String {
        val results = messages.filterIsInstance<AgentMessage.ToolResultMessage>()
        // 同一轮工具调用的结果追加进历史时，消息条数会增加，但重复的相同观察不应被当成新事实。
        // 保留最近 4 条并折叠连续重复项；不同内容/不同工具名仍会改变指纹。
        val recent = results.takeLast(4).map { it.toolName + ":" + it.result.take(500) }
        val deduped = recent.fold(emptyList<String>()) { acc, entry ->
            if (acc.lastOrNull() == entry) acc else acc + entry
        }
        return deduped.joinToString("|")
    }

    /** 本轮工具动作签名：工具名 + 参数哈希排序；动作或参数变化视为产生新动作。 */
    fun actionSignature(toolCalls: List<ToolCall>): String =
        toolCalls.sortedBy { it.name }.joinToString("|") {
            it.name + ":" + SideEffectHasher.argsHash(it.name, it.arguments)
        }

    /**
     * 比对历史指纹 / 动作签名 / 证据强度；有进展清零 streak，否则 streak +1。
     *
     * @param previousMessages 上一轮状态中的历史消息
     * @param currentMessages 本轮合并工具结果后的历史消息
     * @param toolCalls 本轮模型产出的工具调用（纯观察轮为空列表）
     * @param previousFactFingerprint 上一轮结果指纹
     * @param previousActionSignature 上一轮动作签名
     * @param previousStreak 上一轮连续无进展轮次
     * @return 新的指纹、动作签名与 streak；`streak` 为 0 表示本轮产生进展。
     */
    fun evaluateProgress(
        previousMessages: List<AgentMessage>,
        currentMessages: List<AgentMessage>,
        toolCalls: List<ToolCall>,
        previousFactFingerprint: String?,
        previousActionSignature: String?,
        previousStreak: Int
    ): ProgressState {
        val fact = factFingerprint(currentMessages)
        val action = actionSignature(toolCalls)
        val previousResults = previousMessages.filterIsInstance<AgentMessage.ToolResultMessage>()
        val currentResults = currentMessages.filterIsInstance<AgentMessage.ToolResultMessage>()
        val previousLastLen = previousResults.lastOrNull()?.result?.length ?: 0
        val currentLastLen = currentResults.lastOrNull()?.result?.length ?: 0
        // 新增一条与上一轮完全相同的观察只是重复投递，不构成新证据；内容/长度/工具动作变化
        // 已分别由 factFingerprint、currentLastLen 和 actionSignature 覆盖。
        val evidenceGrew = currentLastLen > previousLastLen
        val hasNew = fact != previousFactFingerprint || action != previousActionSignature || evidenceGrew
        return if (hasNew) {
            ProgressState(factFingerprint = fact, actionSignature = action, noProgressStreak = 0)
        } else {
            ProgressState(factFingerprint = fact, actionSignature = action, noProgressStreak = previousStreak + 1)
        }
    }

    /** streak 达到阈值即判定空转终止；阈值由调用方传入，生产沿用既有 MAX_NO_PROGRESS_TURNS。 */
    fun noProgressFinished(streak: Int, maxNoProgressTurns: Int): Boolean =
        streak >= maxNoProgressTurns

    /** 进度判定结果（对应工作流状态中的指纹、签名与 streak 字段）。 */
    data class ProgressState(
        val factFingerprint: String?,
        val actionSignature: String?,
        val noProgressStreak: Int
    )
}
