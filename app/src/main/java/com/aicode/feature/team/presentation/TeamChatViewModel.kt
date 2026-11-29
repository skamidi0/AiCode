package com.aicode.feature.team.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.character.domain.ActiveCharacterRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.team.domain.TeamDefinition
import com.aicode.feature.team.domain.TeamRepository
import android.content.Context
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 团队群聊：把团队里的子代理当成「群成员」，用户每发一条消息，成员按顺序各回一段。
 *
 * 这是纯对话模式——不挂工具、不跑 Agent 循环，避免一次群聊触发多次写文件等高危动作。
 * 每轮一个成员只发一次言；上下文按「用户/成员」标签整体回灌给模型。
 */
@HiltViewModel
class TeamChatViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val teamRepository: TeamRepository,
    private val agentDefinitionRepository: AgentDefinitionRepository,
    private val aiProviderRepository: AIProviderRepository,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val providerInstanceFactory: ProviderInstanceFactory,
    private val activeCharacterRepository: ActiveCharacterRepository
) : ViewModel() {

    @Serializable
    data class ChatLine(
        val speaker: String,
        val content: String,
        val isUser: Boolean = false,
        val isError: Boolean = false
    )

    /** 群聊落盘结构：`filesDir/team_chats/<团队名>.json`。 */
    @Serializable
    private data class Transcript(
        val team: String,
        val lines: List<ChatLine> = emptyList(),
        val updatedAt: Long = 0L
    )

    data class UiState(
        val teams: List<TeamDefinition> = emptyList(),
        val selectedTeam: TeamDefinition? = null,
        val lines: List<ChatLine> = emptyList(),
        val pending: String? = null,
        val running: Boolean = false
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    companion object {
        /** 群聊只保留最近这么多条（内存与落盘一致）。 */
        private const val MAX_LINES = 300
    }

    /**
     * 群聊记录文件名：团队名做非法字符替换。
     * 名字本来含非法字符时（如 "A/B" 与 "A:B" 都会变成 "A_B"），追加短 hash 防撞名；
     * 本来就是合法文件名的团队保持原文件名，兼容历史记录。
     */
    private fun transcriptFile(team: String): File {
        val dir = File(context.filesDir, "team_chats").apply { mkdirs() }
        val safe = team.replace(Regex("""[\\/:*?"<>|]"""), "_")
        val name = if (safe == team) safe
        else "$safe-${team.hashCode().toUInt().toString(16)}"
        return File(dir, "$name.json")
    }

    /** 兼容改造前只按团队名落盘的旧文件。 */
    private fun legacyTranscriptFile(team: String): File {
        val dir = File(context.filesDir, "team_chats")
        val safe = team.replace(Regex("""[\\/:*?"<>|]"""), "_")
        return File(dir, "$safe.json")
    }

    private suspend fun loadTranscript(team: String): List<ChatLine> = withContext(Dispatchers.IO) {
        runCatching {
            val file = transcriptFile(team).takeIf { it.exists() } ?: legacyTranscriptFile(team)
            if (!file.exists()) emptyList()
            else json.decodeFromString(Transcript.serializer(), file.readText()).lines.takeLast(MAX_LINES)
        }.getOrDefault(emptyList())
    }

    private fun persist() {
        val snapshot = _state.value
        val team = snapshot.selectedTeam?.name ?: return
        val lines = snapshot.lines
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                transcriptFile(team).writeText(
                    json.encodeToString(
                        Transcript.serializer(),
                        Transcript(team, lines.takeLast(MAX_LINES), System.currentTimeMillis())
                    )
                )
            }
        }
    }

    init {
        reloadTeams()
        viewModelScope.launch {
            teamRepository.revision.collect { reloadTeams() }
        }
    }

    private fun reloadTeams() {
        val teams = runCatching { teamRepository.listAll() }.getOrDefault(emptyList())
        val selected = _state.value.selectedTeam?.let { sel ->
            teams.firstOrNull { it.name == sel.name }
        } ?: teams.firstOrNull()
        val firstLoad = _state.value.selectedTeam == null && selected != null
        _state.value = _state.value.copy(teams = teams, selectedTeam = selected)
        // 首次进入自动恢复上次群聊记录。
        if (firstLoad && selected != null) {
            viewModelScope.launch {
                _state.value = _state.value.copy(lines = loadTranscript(selected.name))
            }
        }
    }

    fun selectTeam(name: String) {
        if (_state.value.running) return
        val team = _state.value.teams.firstOrNull { it.name == name } ?: return
        _state.value = _state.value.copy(selectedTeam = team, lines = emptyList())
        viewModelScope.launch {
            _state.value = _state.value.copy(lines = loadTranscript(name))
        }
    }

    fun clearLines() {
        if (_state.value.running) return
        _state.value = _state.value.copy(lines = emptyList())
        persist()
    }

    fun send(text: String) {
        val query = text.trim()
        if (query.isEmpty() || _state.value.running) return
        val team = _state.value.selectedTeam
        if (team == null) {
            _state.value = _state.value.copy(
                lines = _state.value.lines + ChatLine("系统", "还没有选择团队，请先新建一个团队。", isError = true)
            )
            return
        }
        val members = team.memberAgentNames.mapNotNull { name ->
            agentDefinitionRepository.listEnabled().firstOrNull { it.definition.name == name }?.definition
        }
        if (members.isEmpty()) {
            _state.value = _state.value.copy(
                lines = _state.value.lines + ChatLine("系统", "团队成员对应的子代理都不存在或已停用。", isError = true)
            )
            return
        }

        val userLine = ChatLine("我", query, isUser = true)
        _state.value = _state.value.copy(
            lines = _state.value.lines + userLine,
            pending = query,
            running = true
        )

        viewModelScope.launch {
            try {
                val config = resolveProvider()
                if (config == null) {
                    appendLine(ChatLine("系统", "没有可用的 AI 提供商，请先在「AI 供应商」中添加并启用。", isError = true))
                    return@launch
                }
                val defaultModel = runCatching { defaultModelSettingsRepository.getDefaultModel() }.getOrNull()
                    .orEmpty().ifBlank { null }

                for (member in members) {
                    appendLine(ChatLine(member.name, "…思考中", isUser = false)) // 占位，被真实回复替换
                    val placeholderIndex = _state.value.lines.lastIndex
                    val systemPrompt = buildMemberSystemPrompt(member.name, member.prompt, team)
                    val transcript = _state.value.lines
                        .filterIndexed { index, _ -> index != placeholderIndex }
                        .takeLast(20)
                        .map { line ->
                            if (line.isUser) {
                                AgentMessage.UserMessage(content = line.content)
                            } else {
                                AgentMessage.AssistantMessage(content = "[${line.speaker}] ${line.content}")
                            }
                        }
                    val model = member.model?.takeIf { it.isNotBlank() } ?: defaultModel ?: config.selectedModel
                    // 每个成员按自己的绑定模型独立建实例：同一提供商换 selectedModel 即可。
                    val memberProvider = runCatching {
                        providerInstanceFactory.create(config.copy(selectedModel = model), null)
                    }.getOrElse { e ->
                        replaceLine(placeholderIndex, ChatLine(member.name, "（创建模型实例失败：${e.message}）", isError = true))
                        continue
                    }
                    val reply = runCatching {
                        memberProvider.complete(
                            systemPrompt = systemPrompt,
                            messages = transcript
                        )
                    }
                    runCatching { memberProvider.close() }
                    val content = reply.getOrNull()?.let { parseText(it) }
                        ?: "（本回合没有回复：${reply.exceptionOrNull()?.message ?: "未知原因"}）"
                    replaceLine(
                        index = placeholderIndex,
                        line = ChatLine(
                            speaker = member.name,
                            content = content,
                            isError = reply.isFailure
                        )
                    )
                }
            } finally {
                _state.value = _state.value.copy(pending = null, running = false)
                persist()
            }
        }
    }

    /** 内存/落盘都只保留最近 [MAX_LINES] 条，避免聊到几千条后每次 persist 都序列化整份文件。 */
    private fun appendLine(line: ChatLine) {
        _state.value = _state.value.copy(lines = (_state.value.lines + line).takeLast(MAX_LINES))
    }

    private fun replaceLine(index: Int, line: ChatLine) {
        val lines = _state.value.lines.toMutableList()
        if (index in lines.indices) lines[index] = line
        _state.value = _state.value.copy(lines = lines)
    }

    /** 取 AIResponse 里的纯文本：不同适配器字段可能为空，优先 content，其次思考块。 */
    private fun parseText(response: com.aicode.feature.agent.domain.provider.AIResponse): String {
        val text = runCatching { response.content }.getOrNull().orEmpty()
        return text.ifBlank { "（模型返回了空内容）" }
    }

    /**
     * 成员系统提示词：成员自身 prompt + 群聊规则 + 当前启用角色的人设（若有，视为群主设定）。
     */
    private fun buildMemberSystemPrompt(name: String, prompt: String, team: TeamDefinition): String {
        val sb = StringBuilder()
        sb.appendLine(prompt.trim())
        sb.appendLine()
        sb.appendLine("## 群聊模式")
        sb.appendLine("你正在一个多人聊天室里，身份是「$name」。其他成员和用户都能看到全部发言。")
        sb.appendLine("规则：只以「$name」的口吻发言；一次回复不超过 200 字；不要替别人发言，不要复述别人的话；")
        sb.appendLine("需要配合时直接说出你的判断或下一步动作，不要输出工具调用或代码块以外的旁白。")
        if (team.description.isNotBlank()) {
            sb.appendLine("团队目标：${team.description.trim()}")
        }
        activeCharacterRepository.buildPersonaBlock()?.let {
            sb.appendLine()
            sb.append(it)
        }
        return sb.toString().trim()
    }

    private suspend fun resolveProvider(): AIProviderConfig? {
        val providers = runCatching { aiProviderRepository.getAllProviders().first() }
            .getOrDefault(emptyList())
        val enabled = providers.filter { it.isEnabled }
        if (enabled.isEmpty()) return null
        val defaultId = runCatching { defaultModelSettingsRepository.getDefaultProviderId() }.getOrNull()
        return enabled.firstOrNull { it.id == defaultId } ?: enabled.first()
    }
}
