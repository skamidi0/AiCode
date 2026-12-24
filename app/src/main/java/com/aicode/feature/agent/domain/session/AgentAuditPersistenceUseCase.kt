package com.aicode.feature.agent.domain.session

import com.aicode.feature.agent.data.local.dao.AgentContinuationDao
import com.aicode.feature.agent.data.local.dao.ToolSideEffectLedgerDao
import com.aicode.feature.agent.data.local.entity.AgentContinuationRecordEntity
import com.aicode.feature.agent.data.local.entity.SideEffectLedgerMapper.toDomain
import com.aicode.feature.agent.data.local.entity.SideEffectLedgerMapper.toEntity
import com.aicode.feature.agent.domain.audit.SideEffectRecord
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 循环审计记录的持久化入口（审计 G2 / G4）。
 *
 * 独立于 [MessagePersistenceUseCase]：后者构造函数已被既有测试以双参数方式直接构造，
 * 为避免改动既有调用点，续段记录与副作用台账的写入由本用例承接；后续工作流子代理
 * 通过本类（或直接注入对应 DAO）落库审计数据。
 */
@Singleton
class AgentAuditPersistenceUseCase @Inject constructor(
    private val continuationDao: AgentContinuationDao,
    private val ledgerDao: ToolSideEffectLedgerDao
) {

    /** 落库一条续段记录（含迭代号、续段原因、预算快照、终止原因）。 */
    suspend fun persistContinuationRecord(record: AgentContinuationRecordEntity) {
        continuationDao.insert(record)
    }

    /** 落库一条副作用台账记录。 */
    suspend fun persistSideEffectRecord(record: SideEffectRecord) {
        ledgerDao.insert(record.toEntity())
    }

    /** 读取某会话全部续段记录（迭代号、时间正序）。 */
    suspend fun getContinuationRecords(sessionId: String): List<AgentContinuationRecordEntity> =
        continuationDao.getBySession(sessionId)

    /** 读取某会话全部副作用台账记录（时间正序，映射为领域模型）。 */
    suspend fun getSideEffectRecords(sessionId: String): List<SideEffectRecord> =
        ledgerDao.getBySession(sessionId).map { it.toDomain() }
}
