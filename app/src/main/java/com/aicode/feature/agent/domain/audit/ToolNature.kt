package com.aicode.feature.agent.domain.audit

/**
 * 工具动作对外部资源的影响性质（审计 G4）。
 *
 * IRREVERSIBLE 指不可逆动作：命令执行写操作、删除、安装/卸载、对外发送请求等；
 * 工具能力无法判定时由调用方保守按 [WRITE] 处理。
 */
enum class ToolNature(val code: String) {
    /** 只读：不修改任何外部资源。 */
    READ("read"),

    /** 可回退的写入：文件编辑、写入等。 */
    WRITE("write"),

    /** 不可逆：删除、安装/卸载、对外发送等，重复提交风险高。 */
    IRREVERSIBLE("irreversible");

    companion object {
        fun fromCode(code: String?): ToolNature? {
            if (code.isNullOrBlank()) return null
            return entries.firstOrNull { it.code == code }
        }
    }
}
