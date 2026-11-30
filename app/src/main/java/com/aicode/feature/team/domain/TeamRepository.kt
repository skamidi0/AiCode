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

    /** 保存团队（新建或编辑）。[originalName] 为编辑前的名称，新建传 null；改名会写新文件并删旧文件。 */
    fun save(form: TeamForm, originalName: String? = null): TeamSaveError? {
        val trimmedName = form.name.trim()
        if (!TeamDefinition.isValidName(trimmedName)) return TeamSaveError.INVALID_NAME
        if (form.description.length > TeamDefinition.MAX_DESCRIPTION_LENGTH) return TeamSaveError.INVALID_NAME
        if (form.strategy.length > TeamDefinition.MAX_STRATEGY_LENGTH) return TeamSaveError.INVALID_NAME
        val sameName = originalName != null && originalName.equals(trimmedName, ignoreCase = true)
        if (!sameName && find(trimmedName) != null) return TeamSaveError.NAME_CONFLICT

        val members = form.members
            .map { it.copy(name = it.name.trim(), prompt = it.prompt.trim(), agent = it.agent.trim(), model = it.model.trim()) }
            .filter { it.name.isNotBlank() }
            .distinctBy { it.name.lowercase() }
        if (members.isEmpty()) return TeamSaveError.NO_MEMBERS
        if (members.size > TeamDefinition.MAX_MEMBERS) return TeamSaveError.MEMBER_LIMIT

        return runCatching {
            val definition = TeamDefinition(
                name = trimmedName,
                description = form.description.trim(),
                ownerName = form.ownerName.trim().ifBlank { TeamDefinition.DEFAULT_OWNER_NAME },
                ownerAvatar = form.ownerAvatar.trim(),
                members = members,
                strategy = form.strategy.trim(),
                memberAgentNames = members.mapNotNull { it.agent.takeIf { a -> a.isNotBlank() } },
                createdAt = find(originalName.orEmpty())?.createdAt ?: System.currentTimeMillis()
            )
            teamFile(trimmedName).writeText(JSON.encodeToString(TeamDefinition.serializer(), definition))
            if (!sameName && originalName != null && !originalName.equals(trimmedName, ignoreCase = true)) {
                teamFile(originalName).delete()
            }
            _revision.value++
            null
        }.getOrElse {
            FileLogger.w(TAG, "保存团队定义失败: $trimmedName", it)
            TeamSaveError.IO_FAILED
        }
    }

    fun delete(name: String): Boolean = runCatching {
        val file = teamFile(name)
        val deleted = file.exists() && file.delete()
        if (deleted) _revision.value++
        deleted
    }.getOrDefault(false)
}
