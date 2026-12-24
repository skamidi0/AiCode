package com.aicode.feature.agent.domain.audit

/**
 * 单条副作用台账记录（审计 G4）。
 *
 * 纯领域模型，不依赖 Android / Room；实体映射由 data 层完成（见
 * `ToolSideEffectLedgerEntity` 与对应 mapper）。
 *
 * @property id 台账记录主键。
 * @property sessionId 归属会话。
 * @property runId 本次运行（一轮循环）标识。
 * @property callId 触发该副作用的工具调用 id。
 * @property toolName 工具名。
 * @property argsHash 参数哈希：同工具同参数的去重键。
 * @property resourceRefs 本次动作触及的资源引用（路径、命令目标、资源名等）。
 * @property nature 动作性质。
 * @property status 当前台账状态。
 * @property resultPaired 执行结果是否已与调用配对。
 * @property resultSummary 成功摘要或失败 / 拒绝 / 未知原因；无则 null。
 * @property replayOfCallId 若本条是对历史调用的重放，记录原始调用 id；否则 null。
 * @property createdAt 登记时间（epoch 毫秒）。
 * @property finishedAt 结果回填时间；PENDING 状态为 null。
 */
data class SideEffectRecord(
    val id: String,
    val sessionId: String,
    val runId: String,
    val callId: String,
    val toolName: String,
    val argsHash: String,
    val resourceRefs: List<String> = emptyList(),
    val nature: ToolNature,
    val status: SideEffectStatus,
    val resultPaired: Boolean = false,
    val resultSummary: String? = null,
    val replayOfCallId: String? = null,
    val createdAt: Long,
    val finishedAt: Long? = null
)
