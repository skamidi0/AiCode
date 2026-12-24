package com.aicode.feature.agent.data.local.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.aicode.feature.agent.data.local.entity.ToolSideEffectLedgerEntity
import kotlinx.coroutines.flow.Flow

/** 副作用台账 DAO（审计 G4）：登记记录、按调用 / 参数哈希查防重放依据、回填终态。 */
@Dao
interface ToolSideEffectLedgerDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(record: ToolSideEffectLedgerEntity)

    /** 批量 upsert（备份恢复使用）；同主键覆盖既有记录。 */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(records: List<ToolSideEffectLedgerEntity>)

    /** 全量读取（备份全量导出使用）。 */
    @Query("SELECT * FROM tool_side_effect_ledger ORDER BY sessionId ASC, createdAt ASC")
    suspend fun getAll(): List<ToolSideEffectLedgerEntity>

    /** 按工具调用 id 查台账行；无记录返回 null。 */
    @Query("SELECT * FROM tool_side_effect_ledger WHERE callId = :callId LIMIT 1")
    suspend fun getByCallId(callId: String): ToolSideEffectLedgerEntity?

    /** 仅查状态 code，供状态判断使用；无记录返回 null。 */
    @Query("SELECT statusCode FROM tool_side_effect_ledger WHERE callId = :callId LIMIT 1")
    suspend fun statusCodeOf(callId: String): String?

    /** 查同工具同参数的最近一条 SUCCESS 记录；无则 null。 */
    @Query(
        """
        SELECT * FROM tool_side_effect_ledger
        WHERE sessionId = :sessionId
          AND toolName = :toolName
          AND argsHash = :argsHash
          AND statusCode = 'success'
        ORDER BY createdAt DESC
        LIMIT 1
        """
    )
    suspend fun findSuccess(sessionId: String, toolName: String, argsHash: String): ToolSideEffectLedgerEntity?

    /** 按会话读取台账，时间正序。 */
    @Query("SELECT * FROM tool_side_effect_ledger WHERE sessionId = :sessionId ORDER BY createdAt ASC")
    suspend fun getBySession(sessionId: String): List<ToolSideEffectLedgerEntity>

    /** 实时流版本，供审计 UI 观察。 */
    @Query("SELECT * FROM tool_side_effect_ledger WHERE sessionId = :sessionId ORDER BY createdAt ASC")
    fun observeBySession(sessionId: String): Flow<List<ToolSideEffectLedgerEntity>>

    /** 回填终态：状态码、结果摘要 / 原因、是否已配对、完成时间。 */
    @Query(
        """
        UPDATE tool_side_effect_ledger
        SET statusCode = :statusCode,
            resultSummary = :summary,
            resultPaired = :resultPaired,
            finishedAt = :finishedAt
        WHERE callId = :callId
        """
    )
    suspend fun updateStatus(
        callId: String,
        statusCode: String,
        summary: String?,
        resultPaired: Boolean,
        finishedAt: Long
    )
}
