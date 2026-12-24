package com.aicode.feature.agent.domain.audit

/**
 * Agent 运行终止原因码（审计 G3 / G7）。
 *
 * 既有 `USER_REJECTED` 等原因码定义在工作流内部，此处不重复声明；本对象只集中登记
 * 循环守卫与预算护栏引入的新终止码，供持久化与 UI 文案映射共用。
 */
object StopReason {
    /** 达到单次运行允许的最大轮次（MAX_WORKFLOW_TURNS）。 */
    const val MAX_TURNS_CODE = "MAX_TURNS"

    /** 连续多轮没有新事实 / 新动作 / 新证据，空转守卫终止。 */
    const val NO_PROGRESS_CODE = "NO_PROGRESS"

    /** 时间、token、状态大小或待决不可逆副作用风险任一超限，预算护栏终止。 */
    const val BUDGET_EXCEEDED_CODE = "BUDGET_EXCEEDED"
}
