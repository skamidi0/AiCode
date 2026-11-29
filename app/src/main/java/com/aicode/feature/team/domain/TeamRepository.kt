package com.aicode.feature.team.domain

import android.content.Context
import com.aicode.core.util.FileLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 团队定义仓库：`filesDir/teams/<name>.json` 为唯一事实来源。
 *
 * 与桌面版的区别只在存储格式（桌面用 markdown，手机用 JSON），团队名/说明/成员语义一致。
 * 每次保存或删除都会自增 [revision]，UI 观察它刷新列表。
 */
@Singleton
class TeamRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    companion object {
        private const val TAG = "TeamRepository"
        private val JSON = Json { prettyPrint = true; ignoreUnknownKeys = true; encodeDefaults = true }
    }

    private val teamsDir: File
        get() = File(context.filesDir, "teams").apply { mkdirs() }

    private val _revision = MutableStateFlow(0L)
    val revision: StateFlow<Long> = _revision.asStateFlow()

    private fun teamFile(name: String): File = File(teamsDir, "${name.trim()}.json")

    fun listAll(): List<TeamDefinition> = runCatching {
        teamsDir.listFiles { f -> f.isFile && f.name.endsWith(".json", ignoreCase = true) }
            ?.mapNotNull { file ->
                runCatching { JSON.decodeFromString<TeamDefinition>(file.readText()) }
                    .onFailure { FileLogger.w(TAG, "解析团队定义失败，已跳过: ${file.name}", it) }
                    .getOrNull()
            }
            ?.filter { it.name.isNotBlank() }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()
    }.getOrElse {
        FileLogger.w(TAG, "扫描团队目录失败", it)
        emptyList()
    }

    fun find(name: String): TeamDefinition? =
        listAll().firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }

    /** 保存团队（新建或覆盖同名）。成功返回 null，失败返回可直接展示的错误文案。 */
    fun save(name: String, description: String, memberAgentNames: List<String>): String? {
        val trimmedName = name.trim()
        if (!TeamDefinition.isValidName(trimmedName)) return "团队名不合法：需 1~40 字符，且不含 / \\ : * ? \" < > |"
        if (description.length > TeamDefinition.MAX_DESCRIPTION_LENGTH) {
            return "团队说明过长（上限 ${TeamDefinition.MAX_DESCRIPTION_LENGTH} 字）"
        }
        val members = memberAgentNames.map { it.trim() }.filter { it.isNotBlank() }.distinct()
        if (members.isEmpty()) return "至少选择一个子代理作为成员"
        if (members.size > TeamDefinition.MAX_MEMBERS) return "成员最多 ${TeamDefinition.MAX_MEMBERS} 个"
        val existing = find(trimmedName)
        return runCatching {
            val definition = TeamDefinition(
                name = trimmedName,
                description = description.trim(),
                memberAgentNames = members,
                createdAt = existing?.createdAt ?: System.currentTimeMillis()
            )
            teamFile(trimmedName).writeText(JSON.encodeToString(TeamDefinition.serializer(), definition))
            _revision.value++
            null
        }.getOrElse {
            FileLogger.w(TAG, "保存团队定义失败: $trimmedName", it)
            "保存失败：${it.message}"
        }
    }

    fun delete(name: String): Boolean = runCatching {
        val file = teamFile(name)
        val deleted = file.exists() && file.delete()
        if (deleted) _revision.value++
        deleted
    }.getOrDefault(false)
}
