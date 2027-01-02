package com.aicode.feature.agent.domain.audit

/**
 * Agent 运行终止原因码（审计 G3 / G7 / §4-1）。
 *
 * 集中登记所有工作流终止路径使用的原因码，供会话表（`lastStopReasonCode`）、
 * 续段记录（`terminalReasonCode`）与 UI 文案映射共用；详情文本不落原始堆栈。
 */
object StopReason {
    /** 自然完成：模型不再调用工具，运行成功结束。 */
    const val COMPLETED_CODE = "COMPLETED"

    /** 达到单次运行允许的最大轮次（MAX_WORKFLOW_TURNS）。 */
    const val MAX_TURNS_CODE = "MAX_TURNS"

    /** 连续多轮没有新事实 / 新动作 / 新证据，空转守卫终止。 */
    const val NO_PROGRESS_CODE = "NO_PROGRESS"

    /** 时间、累计 token 或待决不可逆副作用风险任一超限，硬预算护栏终止。 */
    const val BUDGET_EXCEEDED_CODE = "BUDGET_EXCEEDED"

    /** 历史实验终止码；状态字符已降级为软压缩/审计信号，当前工作流不再使用。保留以兼容历史审计数据。 */
    const val BUDGET_STATE_HARD_LIMIT_CODE = "BUDGET_STATE_HARD_LIMIT"

    /** 历史实验信息码；状态字符压缩由通用 CompactionStarted/CompactionFinished 事件承载。保留以兼容历史审计数据。 */
    const val BUDGET_STATE_AUTO_COMPACTED_CODE = "BUDGET_STATE_AUTO_COMPACTED"

    /** 用户在权限弹窗拒绝了本轮工具调用，整批取消。 */
    const val USER_REJECTED_CODE = "USER_REJECTED"

    /** 插件前置钩子（beforeToolCall）拒绝了工具调用。 */
    const val PLUGIN_HOOK_DENIED_CODE = "PLUGIN_HOOK_DENIED"

    /** 插件代审核（reviewPermission）拒绝了工具调用。 */
    const val PLUGIN_REVIEW_DENIED_CODE = "PLUGIN_REVIEW_DENIED"

    /** LLM fatal：调用抛异常且不可恢复。 */
    const val LLM_ERROR_CODE = "LLM_ERROR"

    /** 模型自身 aborted（拒答 / 上下文超限等服务端终止）。 */
    const val MODEL_ABORTED_CODE = "MODEL_ABORTED"

    /** 权限被策略 / 系统拒绝（非用户拒绝）。 */
    const val PERMISSION_DENIED_CODE = "PERMISSION_DENIED"
}
