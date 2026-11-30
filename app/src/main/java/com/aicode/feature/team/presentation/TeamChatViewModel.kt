package com.aicode.feature.team.presentation

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.subagent.AgentDefinition
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.character.domain.ActiveCharacterRepository
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.team.domain.TeamDefinition
import com.aicode.feature.team.domain.TeamMember
import com.aicode.feature.team.domain.TeamRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject

/**
 * 团队群聊：多轮讨论 + 主持人收敛。
 *
 * 每轮成员按顺序发言，一轮结束后由主持人判断「是否已明确到谁做什么、交付什么」；
 * 收敛就输出方案并提前结束，最多跑 [MAX_ROUNDS] 轮。纯对话，不挂工具，
 * 避免一次群聊触发多次写文件等高危动作。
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
        val isError: Boolean = false,
        val round: Int = 0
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
        val running: Boolean = false,
        val rounds: Int = DEFAULT_ROUNDS
    ) {
        val ownerName: String get() = selectedTeam?.ownerName ?: TeamDefinition.DEFAULT_OWNER_NAME
    }

    private data class Speaker(
        val member: TeamMember,
        val prompt: String,
        val providerId: String?,
        val model: String?
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private var runJob: Job? = null

    companion object {
        /** 群聊只保留最近这么多条（内存与落盘一致）。 */
        private const val MAX_LINES = 300
        const val DEFAULT_ROUNDS = 2
        const val MAX_ROUNDS = 4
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

    /** 停止当前讨论（取消协程；已产出的发言保留）。 */
    fun stop() {
        runJob?.cancel()
        runJob = null
        _state.value = _state.value.copy(pending = null, running = false)
        appendLine(ChatLine("系统", "（讨论已停止）"))
        persist()
    }

    fun setRounds(rounds: Int) {
        if (_state.value.running) return
        _state.value = _state.value.copy(rounds = rounds.coerceIn(1, MAX_ROUNDS))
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
        val speakers = team.effectiveMembers().mapNotNull { resolveSpeaker(it) }
        if (speakers.isEmpty()) {
            _state.value = _state.value.copy(
                lines = _state.value.lines + ChatLine("系统", "团队成员都不可用（子代理不存在或未配置模型）。", isError = true)
            )
            return
        }

        val userLine = ChatLine(team.ownerName.ifBlank { "我" }, query, isUser = true)
        _state.value = _state.value.copy(
            lines = _state.value.lines + userLine,
            pending = query,
            running = true
        )

        runJob = viewModelScope.launch {
            try {
                val defaultConfig = resolveProvider(null) ?: run {
                    appendLine(ChatLine("系统", "没有可用的 AI 提供商，请先在「AI 供应商」中添加并启用。", isError = true))
                    return@launch
                }
                for (round in 1.._state.value.rounds) {
                    for (speaker in speakers) {
                        speakOne(team, speaker, query, round, defaultConfig)
                    }
                    val plan = judgeConverged(team, defaultConfig)
                    if (plan != null) {
                        appendLine(ChatLine("主持人", plan, round = round))
                        break
                    }
                }
            } finally {
                runJob = null
                _state.value = _state.value.copy(pending = null, running = false)
                persist()
            }
        }
    }

    /** 让一个成员按当前群聊上下文发言，占位行先插入，收到回复后替换。 */
    private suspend fun speakOne(
        team: TeamDefinition,
        speaker: Speaker,
        task: String,
        round: Int,
        defaultConfig: AIProviderConfig
    ) {
        val placeholder = ChatLine(speaker.member.name, "…思考中", round = round)
        appendLine(placeholder)
        val index = _state.value.lines.lastIndex

        val config = resolveProvider(speaker.providerId, speaker.model) ?: defaultConfig
        val model = speaker.model?.takeIf { it.isNotBlank() } ?: config.selectedModel
        val provider = runCatching {
            providerInstanceFactory.create(config.copy(selectedModel = model), "team-chat")
        }.getOrNull()
        if (provider == null) {
            replaceLine(index, ChatLine(speaker.member.name, "（创建模型实例失败）", isError = true, round = round))
            return
        }
        val systemPrompt = buildSpeakerPrompt(team, speaker)
        val history = _state.value.lines
            .filterIndexed { i, _ -> i != index }
            .takeLast(30)
            .map { line ->
                if (line.isUser) AgentMessage.UserMessage(content = line.content)
                else AgentMessage.AssistantMessage(content = "[${line.speaker}] ${line.content}")
            }
        val reply = runCatching {
            provider.complete(
                systemPrompt = systemPrompt,
                messages = listOf(AgentMessage.UserMessage(content = "【讨论主题】\n$task\n\n请基于上面的群聊记录发言。")) +
                    history
            )
        }
        runCatching { provider.close() }
        val content = reply.getOrNull()?.content?.trim().orEmpty()
            .ifBlank { "（本回合没有回复：${reply.exceptionOrNull()?.message ?: "空内容"}）" }
        replaceLine(
            index = index,
            line = ChatLine(speaker.member.name, content, isError = reply.isFailure, round = round)
        )
    }

    /** 会议主持：判断讨论是否收敛；收敛返回 3~6 行方案，否则 null。 */
    private suspend fun judgeConverged(team: TeamDefinition, defaultConfig: AIProviderConfig): String? {
        val provider = runCatching {
            providerInstanceFactory.create(defaultConfig, "team-judge")
        }.getOrNull() ?: return null
        val transcript = _state.value.lines
            .filterNot { it.isUser || it.isError }
            .takeLast(40)
            .joinToString("\n") { "${it.speaker}：${it.content}" }
        val prompt = buildString {
            append("「${team.name}」的讨论记录：\n")
            append(transcript)
            append("\n\n判断标准：是否已经明确到「谁负责做什么、交付什么」，且没有未决的关键分歧。\n")
            append("如果已收敛：第一行输出 CONVERGED，随后用 3-6 行写出最终方案（谁负责什么、验收标准）。\n")
            append("如果没收敛：只输出一行，以 CONTINUE 开头，跟一句还差什么。")
        }
        val reply = runCatching {
            provider.complete(
                systemPrompt = "你是会议主持。只判断讨论是否已经收敛到可以立刻开工的具体方案，不做别的。",
                messages = listOf(AgentMessage.UserMessage(content = prompt))
            )
        }
        runCatching { provider.close() }
        val text = reply.getOrNull()?.content?.trim().orEmpty()
        if (!text.startsWith("CONVERGED", ignoreCase = true)) return null
        return text.lineSequence().drop(1).joinToString("\n").trim()
            .ifBlank { "（主持人未给出细节，按上面这轮讨论的结论执行）" }
    }

    private fun resolveSpeaker(member: TeamMember): Speaker? {
        if (member.usesAgent) {
            val definition: AgentDefinition = agentDefinitionRepository.findIncludingDisabled(member.agent)
                ?: return null
            return Speaker(
                member = member,
                prompt = definition.prompt,
                providerId = definition.providerId,
                model = definition.model
            )
        }
        if (member.model.isBlank()) return null
        return Speaker(
            member = member,
            prompt = member.prompt.ifBlank { "你是「${member.name}」，就讨论的问题给出你自己的判断。" },
            providerId = member.providerId.takeIf { it.isNotBlank() },
            model = member.model
        )
    }

    private suspend fun resolveProvider(providerId: String?, model: String? = null): AIProviderConfig? {
        val providers = runCatching { aiProviderRepository.getAllProviders().first() }
            .getOrDefault(emptyList())
            .filter { it.isEnabled }
        if (providers.isEmpty()) return null
        val defaultId = defaultModelSettingsRepository.getDefaultProviderId()
        val config = providerId?.let { id -> providers.firstOrNull { it.id == id } }
            ?: providers.firstOrNull { it.id == defaultId }
            ?: providers.first()
        // 模型优先级：成员指定的 > 提供商当前选中 > 提供商默认 > 列表第一个；
        // 全局默认模型没设置时也必须落到一个真实模型，否则请求会因缺 model 参数被 400。
        val globalDefault = defaultModelSettingsRepository.getDefaultModel()
        val selected = listOfNotNull(
            model?.takeIf { it.isNotBlank() },
            globalDefault.takeIf { it.isNotBlank() && (config.models.isEmpty() || it in config.models) },
            config.selectedModel.takeIf { it.isNotBlank() },
            config.defaultModel.takeIf { it.isNotBlank() },
            config.models.firstOrNull { it.isNotBlank() }
        ).firstOrNull() ?: return null
        return config.copy(selectedModel = selected)
    }

    /** 内存/落盘都只保留最近 [MAX_LINES] 条。 */
    private fun appendLine(line: ChatLine) {
        _state.value = _state.value.copy(lines = (_state.value.lines + line).takeLast(MAX_LINES))
    }

    private fun replaceLine(index: Int, line: ChatLine) {
        val lines = _state.value.lines.toMutableList()
        if (index in lines.indices) lines[index] = line
        _state.value = _state.value.copy(lines = lines)
    }

    /**
     * 成员系统提示词：成员自身 prompt + 团队职责/协作约定 + 群聊规则 + 当前角色人设（若有）。
     */
    private fun buildSpeakerPrompt(team: TeamDefinition, speaker: Speaker): String {
        val sb = StringBuilder()
        sb.appendLine(speaker.prompt.trim())
        sb.appendLine()
        sb.appendLine("你是「${team.name}」团队的成员「${speaker.member.name}」，正与其他成员围在同一张桌上讨论。")
        if (team.description.isNotBlank()) sb.appendLine("团队职责：${team.description.trim()}")
        if (speaker.member.isLead) sb.appendLine("你是队长：轮到总结时优先给出可执行方案与分工。")
        if (team.strategy.isNotBlank()) sb.appendLine("团队协作约定：${team.strategy.trim()}")
        sb.appendLine()
        sb.appendLine("## 群聊模式")
        sb.appendLine("规则：只以「${speaker.member.name}」的口吻发言；一次回复不超过 200 字；不要替别人发言；")
        sb.appendLine("可以反对、补充、指出别人漏掉的前提；已有结论就直接给结论，不重复讨论过程；")
        sb.appendLine("只发言不动手，不要输出工具调用或执行命令。")
        activeCharacterRepository.buildPersonaBlock()?.let {
            sb.appendLine()
            sb.append(it)
        }
        return sb.toString().trim()
    }
}
