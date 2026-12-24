package com.aicode.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.aicode.feature.agent.data.local.entity.AgentContinuationRecordEntity
import kotlinx.coroutines.flow.Flow

/** 续段记录 DAO（审计 G2）：按会话 / 运行回放循环每一轮的续段原因与预算快照。 */
@Dao
interface AgentContinuationDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: AgentContinuationRecordEntity)

    /** 批量 upsert（备份恢复使用）；同主键覆盖既有记录。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(records: List<AgentContinuationRecordEntity>)

    /** 全量读取（备份全量导出使用）。 */
    @Query("SELECT * FROM agent_continuation_records ORDER BY sessionId ASC, iteration ASC, createdAt ASC")
    suspend fun getAll(): List<AgentContinuationRecordEntity>

    /** 按迭代号、时间正序读取某会话全部续段记录。 */
    @Query("SELECT * FROM agent_continuation_records WHERE sessionId = :sessionId ORDER BY iteration ASC, createdAt ASC")
    suspend fun getBySession(sessionId: String): List<AgentContinuationRecordEntity>

    /** 实时流版本，供审计 UI 观察。 */
    @Query("SELECT * FROM agent_continuation_records WHERE sessionId = :sessionId ORDER BY iteration ASC, createdAt ASC")
    fun observeBySession(sessionId: String): Flow<List<AgentContinuationRecordEntity>>

    /** 读取某一次运行（runId）在指定会话内的续段记录。 */
    @Query("SELECT * FROM agent_continuation_records WHERE sessionId = :sessionId AND runId = :runId ORDER BY iteration ASC, createdAt ASC")
    suspend fun getByRun(sessionId: String, runId: String): List<AgentContinuationRecordEntity>
}
