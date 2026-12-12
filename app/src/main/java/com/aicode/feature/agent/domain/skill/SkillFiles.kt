package com.aicode.feature.agent.domain.skill

/** 技能目录中的一个文件条目；目录由 [relativePath] 的层级在 UI 侧分组展示。 */
data class SkillFileNode(
    val name: String,
    val relativePath: String,
    val size: Long = 0L,
    val isDirectory: Boolean = false
)
