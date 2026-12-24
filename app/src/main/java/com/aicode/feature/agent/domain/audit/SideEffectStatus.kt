package com.aicode.feature.agent.domain.audit

/**
 * 副作用台账记录的执行状态（审计 G4）。
 * [code] 为落库稳定字符串；UNKNOWN 表示结果未核对（超时在途、取消未确认），禁止盲目重放。
 */
enum class SideEffectStatus(val code: String) {
    /** 已登记，等待执行结果回填。 */
    PENDING("pending"),

    /** 执行成功，结果已配对；同参数记录可被复用。 */
    SUCCESS("success"),

    /** 执行失败。 */
    FAILED("failed"),

    /** 被用户或策略拒绝执行。 */
    REJECTED("rejected"),

    /** 结果未知：超时后结果未核对、取消在途等；重放前必须先核对外部状态。 */
    UNKNOWN("unknown");

    companion object {
        fun fromCode(code: String?): SideEffectStatus? {
            if (code.isNullOrBlank()) return null
            return entries.firstOrNull { it.code == code }
        }
    }
}
