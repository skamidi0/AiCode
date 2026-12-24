package com.aicode.feature.agent.data.local.ledger

import com.aicode.feature.agent.data.local.dao.ToolSideEffectLedgerDao
import com.aicode.feature.agent.data.local.entity.SideEffectLedgerMapper.toDomain
import com.aicode.feature.agent.data.local.entity.SideEffectLedgerMapper.toEntity
import com.aicode.feature.agent.domain.audit.SideEffectLedger
import com.aicode.feature.agent.domain.audit.SideEffectRecord
import com.aicode.feature.agent.domain.audit.SideEffectStatus
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 基于 Room 的副作用台账实现（审计 G4）。
 *
 * 领域接口 [SideEffectLedger] 保持无 Android 依赖；本类位于 data 层，注入台账 DAO。
 * 内存级缓存由后续运行态按需要叠加，本实现只负责持久化落库与查询。
 */
@Singleton
class RoomSideEffectLedger @Inject constructor(
    private val dao: ToolSideEffectLedgerDao
) : SideEffectLedger {

    override suspend fun begin(record: SideEffectRecord) {
        dao.insert(record.toEntity())
    }

    override suspend fun markSuccess(callId: String, resultSummary: String) {
        dao.updateStatus(
            callId = callId,
            statusCode = SideEffectStatus.SUCCESS.code,
            summary = resultSummary,
            resultPaired = true,
            finishedAt = System.currentTimeMillis()
        )
    }

    override suspend fun markFailed(callId: String, reason: String) {
        dao.updateStatus(
            callId = callId,
            statusCode = SideEffectStatus.FAILED.code,
            summary = reason,
            resultPaired = false,
            finishedAt = System.currentTimeMillis()
        )
    }

    override suspend fun markRejected(callId: String, reason: String) {
        dao.updateStatus(
            callId = callId,
            statusCode = SideEffectStatus.REJECTED.code,
            summary = reason,
            resultPaired = false,
            finishedAt = System.currentTimeMillis()
        )
    }

    override suspend fun markUnknown(callId: String, reason: String) {
        dao.updateStatus(
            callId = callId,
            statusCode = SideEffectStatus.UNKNOWN.code,
            summary = reason,
            resultPaired = false,
            finishedAt = System.currentTimeMillis()
        )
    }

    override suspend fun findCompleted(
        sessionId: String,
        toolName: String,
        argsHash: String
    ): SideEffectRecord? = dao.findSuccess(sessionId, toolName, argsHash)?.toDomain()

    override suspend fun statusOf(callId: String): SideEffectStatus? =
        SideEffectStatus.fromCode(dao.statusCodeOf(callId))
}
