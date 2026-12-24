package com.aicode.feature.agent.domain.audit

/**
 * 一轮 Agent 循环结束后进入下一轮的结构化原因（审计 G2）。
 *
 * 每次进入下一次 LLM 调用时只确定单一原因；[code] 为落库与回放使用的稳定字符串，
 * 不随枚举名重命名而变化。
 */
enum class ContinuationReason(val code: String) {
    /** 工具观察结果待处理：上一批工具结果尚未喂回模型。 */
    TOOL_OBSERVATION_PENDING("tool_observation_pending"),

    /** 能力说明更新：工具清单 / 权限描述发生变化，需要模型重新对齐。 */
    CAPABILITY_UPDATE("capability_update"),

    /** 模型输出被截断（如 max_tokens），需要续段补全。 */
    OUTPUT_TRUNCATED("output_truncated"),

    /** 目标尚未达成，但存在明确的下一步动作。 */
    GOAL_UNMET_NEXT_STEP("goal_unmet_next_step"),

    /** 出现可恢复失败（瞬时错误、可重试异常），本轮继续。 */
    RECOVERABLE_FAILURE("recoverable_failure"),

    /** 协议位置上的纯续段：无上述特定原因，仅按对话流程继续。 */
    PLAIN_CONTINUATION("plain_continuation");

    companion object {
        /** 按持久化 code 反查枚举；未知或 null 返回 null，调用方按降级处理。 */
        fun fromCode(code: String?): ContinuationReason? {
            if (code.isNullOrBlank()) return null
            return entries.firstOrNull { it.code == code }
        }
    }
}
