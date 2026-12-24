package com.aicode.feature.agent.data.local.entity

import com.aicode.feature.agent.domain.audit.SideEffectRecord
import com.aicode.feature.agent.domain.audit.SideEffectStatus
import com.aicode.feature.agent.domain.audit.ToolNature
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 副作用台账领域模型与 Room 实体之间的映射（审计 G4）。
 * 资源引用列表以 JSON 数组文本存储；code 字符串反查失败时保守降级为 WRITE / UNKNOWN。
 */
object SideEffectLedgerMapper {
    private val json = Json { ignoreUnknownKeys = true }

    fun SideEffectRecord.toEntity(): ToolSideEffectLedgerEntity = ToolSideEffectLedgerEntity(
        id = id,
        sessionId = sessionId,
        runId = runId,
        callId = callId,
        toolName = toolName,
        argsHash = argsHash,
        resourceRefsJson = json.encodeToString(resourceRefs),
        natureCode = nature.code,
        statusCode = status.code,
        resultPaired = resultPaired,
        resultSummary = resultSummary,
        replayOfCallId = replayOfCallId,
        createdAt = createdAt,
        finishedAt = finishedAt
    )

    fun ToolSideEffectLedgerEntity.toDomain(): SideEffectRecord {
        val refs = runCatching { json.decodeFromString<List<String>>(resourceRefsJson) }
            .getOrDefault(emptyList())
        return SideEffectRecord(
            id = id,
            sessionId = sessionId,
            runId = runId,
            callId = callId,
            toolName = toolName,
            argsHash = argsHash,
            resourceRefs = refs,
            nature = ToolNature.fromCode(natureCode) ?: ToolNature.WRITE,
            status = SideEffectStatus.fromCode(statusCode) ?: SideEffectStatus.UNKNOWN,
            resultPaired = resultPaired,
            resultSummary = resultSummary,
            replayOfCallId = replayOfCallId,
            createdAt = createdAt,
            finishedAt = finishedAt
        )
    }
}
