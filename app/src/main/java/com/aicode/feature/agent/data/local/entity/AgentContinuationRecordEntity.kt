package com.aicode.feature.agent.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 续段记录（审计 G2）：每轮进入下一次 LLM 调用时落一条，按 sessionId + iteration 排序回放。
 * 对应领域模型 `com.aicode.feature.agent.domain.audit` 中的续段原因与终止原因码。
 */
@Entity(
    tableName = "agent_continuation_records",
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["runId"])
    ]
)
data class AgentContinuationRecordEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val runId: String,
    /** 阶段 / 迭代号（从 0 起），同会话内排序依据。 */
    val iteration: Int,
    /** [com.aicode.feature.agent.domain.audit.ContinuationReason.code]。 */
    val reasonCode: String,
    /** 触发本次续段的工具调用或消息身份；无则 null。 */
    val callId: String? = null,
    /** 进入本轮前的状态包摘要文本（审计展示用）。 */
    val latestStateSummary: String? = null,
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    /** 本轮耗时（毫秒）。 */
    val elapsedMillis: Long = 0L,
    /** 预算快照 JSON 文本（时长、token、状态大小、风险计数等）；无则 null。 */
    val budgetSnapshotJson: String? = null,
    /** 终止原因码（如 NO_PROGRESS / BUDGET_EXCEEDED）；纯续段为 null。 */
    val terminalReasonCode: String? = null,
    val createdAt: Long
)
