package com.aicode.feature.agent.domain.audit

/**
 * 副作用台账接口（审计 G4）。
 *
 * 领域层只声明契约，不引入 Android / Room；Room 实现位于 data 层。
 * 状态迁移：[begin] 登记 PENDING → markSuccess / markFailed / markRejected / markUnknown
 * 回填终态。[decideReplay] 为纯函数，不触碰存储。
 */
interface SideEffectLedger {

    /** 登记一条待执行副作用（PENDING）。 */
    suspend fun begin(record: SideEffectRecord)

    /** 回填成功状态与结果摘要。 */
    suspend fun markSuccess(callId: String, resultSummary: String)

    /** 回填失败状态与原因。 */
    suspend fun markFailed(callId: String, reason: String)

    /** 回填被拒绝状态与原因。 */
    suspend fun markRejected(callId: String, reason: String)

    /** 回填结果未知状态与原因；UNKNOWN 记录禁止盲目重放。 */
    suspend fun markUnknown(callId: String, reason: String)

    /** 按会话 + 工具名 + 参数哈希查找已有成功记录；无则 null。 */
    suspend fun findCompleted(sessionId: String, toolName: String, argsHash: String): SideEffectRecord?

    /** 查询某调用当前台账状态；无记录返回 null。 */
    suspend fun statusOf(callId: String): SideEffectStatus?

    /**
     * 重放决策（纯函数）：
     * - existing 为 SUCCESS → [ReplayDecision.SKIP_DUPLICATE]；
     * - existing 为 UNKNOWN → [ReplayDecision.BLOCK_UNKNOWN]；
     * - 其余（无记录、FAILED、REJECTED、PENDING）→ [ReplayDecision.ALLOW]。
     */
    fun decideReplay(record: SideEffectRecord, existing: SideEffectRecord?): ReplayDecision {
        return when (existing?.status) {
            SideEffectStatus.SUCCESS -> ReplayDecision.SKIP_DUPLICATE
            SideEffectStatus.UNKNOWN -> ReplayDecision.BLOCK_UNKNOWN
            else -> ReplayDecision.ALLOW
        }
    }
}
