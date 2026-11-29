package com.aicode.feature.team.domain

import kotlinx.serialization.Serializable

/**
 * 一支团队：名称 + 说明 + 成员（引用子代理名称）。
 *
 * 与桌面版 `~/.aicode/teams/<name>.md` 的语义对齐，但手机端为了零解析开销直接以 JSON 落盘：
 * `filesDir/teams/<name>.json`。成员只保存子代理名，展示与实际能力仍由子代理定义决定。
 */
@Serializable
data class TeamDefinition(
    val name: String,
    val description: String = "",
    val memberAgentNames: List<String> = emptyList(),
    val createdAt: Long = 0L
) {
    companion object {
        const val MAX_MEMBERS = 12
        const val MAX_NAME_LENGTH = 40
        const val MAX_DESCRIPTION_LENGTH = 500

        /** 团队名校验：非空、≤40 字符、不含路径分隔符/通配符/控制字符、不是 . 或 .. */
        fun isValidName(raw: String): Boolean {
            val name = raw.trim()
            if (name.isBlank() || name.length > MAX_NAME_LENGTH) return false
            if (name == "." || name == "..") return false
            val illegal = setOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
            return name.none { it in illegal || it.isISOControl() }
        }
    }
}
