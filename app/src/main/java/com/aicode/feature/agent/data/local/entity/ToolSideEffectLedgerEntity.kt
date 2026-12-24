package com.aicode.feature.agent.data.local.entity

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * 副作用台账行（审计 G4）：持久化工具动作的登记、终态与防重放依据。
 * 资源引用列表以 JSON 数组文本存于 [resourceRefsJson]；状态 / 性质存 code 字符串。
 */
@Entity(
    tableName = "tool_side_effect_ledger",
    indices = [
        Index(value = ["sessionId"]),
        Index(value = ["callId"]),
        Index(value = ["toolName", "argsHash"])
    ]
)
data class ToolSideEffectLedgerEntity(
    @PrimaryKey val id: String,
    val sessionId: String,
    val runId: String,
    val callId: String,
    val toolName: String,
    /** 参数哈希：同工具同参数的去重键。 */
    val argsHash: String,
    /** JSON 编码的资源引用列表（List<String>）。 */
    val resourceRefsJson: String,
    /** [com.aicode.feature.agent.domain.audit.ToolNature.code]。 */
    val natureCode: String,
    /** [com.aicode.feature.agent.domain.audit.SideEffectStatus.code]。 */
    val statusCode: String,
    val resultPaired: Boolean = false,
    val resultSummary: String? = null,
    /** 若本条是对历史调用的重放，记录原始调用 id；否则 null。 */
    val replayOfCallId: String? = null,
    val createdAt: Long,
    val finishedAt: Long? = null
)
