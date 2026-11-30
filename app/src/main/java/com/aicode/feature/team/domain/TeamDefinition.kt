package com.aicode.feature.team.domain

import kotlinx.serialization.Serializable

/**
 * 团队成员：一个可被队内其他成员 @ 的角色（对齐 VantaCode-Desktop 的 TeamMember）。
 *
 * - [agent] 非空：作为子代理执行，模型/工具沿用该子代理定义；
 * - 否则：按 [providerId] + [model] 直接呼叫某个模型，[prompt] 作为人设。
 */
@Serializable
data class TeamMember(
    val name: String,
    val avatar: String = "",
    val agent: String = "",
    val providerId: String = "",
    val model: String = "",
    val prompt: String = "",
    val isLead: Boolean = false
) {
    val usesAgent: Boolean get() = agent.isNotBlank()

    /** 列表展示副标题。 */
    val subtitle: String
        get() = when {
            usesAgent -> "子代理 · $agent"
            model.isNotBlank() -> "模型 · $model"
            else -> "未配置模型"
        }
}

/**
 * 一支团队：名称 + 说明 + 成员 + 协作约定。
 *
 * 手机端仍以 JSON 落盘（`filesDir/teams/<name>.json`），字段语义与桌面版 `.md` 定义一致；
 * [memberAgentNames] 是旧版字段，只为兼容历史文件与旧群聊逻辑保留。
 */
@Serializable
data class TeamDefinition(
    val name: String,
    val description: String = "",
    val ownerName: String = DEFAULT_OWNER_NAME,
    val ownerAvatar: String = "",
    val members: List<TeamMember> = emptyList(),
    val strategy: String = "",
    val memberAgentNames: List<String> = emptyList(),
    val createdAt: Long = 0L
) {
    /** 实际可发言成员：新字段为空时回退旧字段。 */
    fun effectiveMembers(): List<TeamMember> {
        if (members.isNotEmpty()) return members
        return memberAgentNames.map { TeamMember(name = it, agent = it) }
    }

    companion object {
        const val DEFAULT_OWNER_NAME = "我"
        const val MAX_MEMBERS = 12
        const val MAX_NAME_LENGTH = 40
        const val MAX_DESCRIPTION_LENGTH = 500
        const val MAX_STRATEGY_LENGTH = 1200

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

/** 团队编辑表单（设置页提交用）。 */
data class TeamForm(
    val name: String,
    val description: String = "",
    val ownerName: String = TeamDefinition.DEFAULT_OWNER_NAME,
    val ownerAvatar: String = "",
    val members: List<TeamMember> = emptyList(),
    val strategy: String = ""
)

/** 保存团队的业务错误。 */
enum class TeamSaveError {
    /** 名称为空、过长、含非法字符。 */
    INVALID_NAME,

    /** 已存在同名团队（大小写不敏感）。 */
    NAME_CONFLICT,

    /** 成员数超过 [TeamDefinition.MAX_MEMBERS]。 */
    MEMBER_LIMIT,

    /** 过滤后没有任何可发言的成员。 */
    NO_MEMBERS,

    /** 写文件失败。 */
    IO_FAILED
}
