package com.aicode.feature.agent.domain.audit

/**
 * 台账对一次待执行副作用的重放决策（审计 G4）。
 */
enum class ReplayDecision {
    /** 允许执行：无同参数成功记录，也没有结果未知的在途记录。 */
    ALLOW,

    /** 跳过重复：同工具同参数已有 SUCCESS 记录，复用既有结果，不再执行。 */
    SKIP_DUPLICATE,

    /** 拦截未知：存在 UNKNOWN 记录，结果未核对，禁止盲目重放，需先查台账 / 外部状态。 */
    BLOCK_UNKNOWN
}
