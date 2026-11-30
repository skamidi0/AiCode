package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.model.AgentMessage
import com.aicode.feature.agent.domain.provider.ProviderInstanceFactory
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.settings.data.remote.ModelApiService
import com.aicode.feature.settings.data.repository.DefaultModelSettingsRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.team.domain.TeamDefinition
import com.aicode.feature.team.domain.TeamForm
import com.aicode.feature.team.domain.TeamMember
import com.aicode.feature.team.domain.TeamRepository
import com.aicode.feature.team.domain.TeamSaveError
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/** 团队页可选成员：名称 + 一句说明（来自已启用的子代理定义）。 */
data class TeamAgentOption(
    val name: String,
    val description: String
)

/** 团队页可选模型：提供商 + 模型名。 */
data class TeamModelOption(
    val providerId: String,
    val providerName: String,
    val model: String
)

/** 新建/编辑团队的保存结果。 */
sealed interface TeamSaveResult {
    data object Saved : TeamSaveResult
    data class Failed(val message: String) : TeamSaveResult
}

/** 设置页「团队」分区的状态与操作。 */
@HiltViewModel
class TeamsViewModel @Inject constructor(
    private val teamRepository: TeamRepository,
    private val agentDefinitionRepository: AgentDefinitionRepository,
    private val aiProviderRepository: AIProviderRepository,
    private val defaultModelSettingsRepository: DefaultModelSettingsRepository,
    private val providerInstanceFactory: ProviderInstanceFactory,
    private val modelApiService: ModelApiService
) : ViewModel() {

    private val _teams = MutableStateFlow<List<TeamDefinition>>(emptyList())
    val teams: StateFlow<List<TeamDefinition>> = _teams.asStateFlow()

    private val _agentOptions = MutableStateFlow<List<TeamAgentOption>>(emptyList())
    val agentOptions: StateFlow<List<TeamAgentOption>> = _agentOptions.asStateFlow()

    private val _modelOptions = MutableStateFlow<List<TeamModelOption>>(emptyList())
    val modelOptions: StateFlow<List<TeamModelOption>> = _modelOptions.asStateFlow()

    private val _modelsLoading = MutableStateFlow(false)
    val modelsLoading: StateFlow<Boolean> = _modelsLoading.asStateFlow()

    private val _modelFetchMessage = MutableStateFlow("")
    val modelFetchMessage: StateFlow<String> = _modelFetchMessage.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            _teams.value = withContext(Dispatchers.IO) { teamRepository.listAll() }
        }
        viewModelScope.launch {
            _agentOptions.value = withContext(Dispatchers.IO) {
                agentDefinitionRepository.listEnabled().map {
                    TeamAgentOption(
                        name = it.definition.name,
                        description = it.definition.description
                    )
                }.sortedBy { it.name.lowercase() }
            }
        }
        viewModelScope.launch {
            val providers = runCatching { aiProviderRepository.getAllProviders().first() }
                .getOrDefault(emptyList())
                .filter { it.isEnabled }
            _modelOptions.value = providers.flatMap { p ->
                p.models.map { m -> TeamModelOption(p.id, p.name, m) }
            }.distinctBy { Triple(it.providerId, it.model, it.providerName) }
        }
    }

    fun findTeam(name: String): TeamDefinition? = teamRepository.find(name)

    /** 保存团队；[originalName] 非空表示编辑（支持改名）。 */
    fun saveTeam(form: TeamForm, originalName: String?, onResult: (TeamSaveResult) -> Unit) {
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) { teamRepository.save(form, originalName) }
            _teams.value = withContext(Dispatchers.IO) { teamRepository.listAll() }
            onResult(
                if (error == null) TeamSaveResult.Saved else TeamSaveResult.Failed(error.toMessage())
            )
        }
    }

    /** 从各家提供商实时拉取模型列表并写回仓库；失败不覆盖已有列表。 */
    fun fetchModels() {
        if (_modelsLoading.value) return
        viewModelScope.launch {
            _modelsLoading.value = true
            _modelFetchMessage.value = ""
            var updated = 0
            var failed = 0
            val providers = runCatching { aiProviderRepository.getAllProviders().first() }
                .getOrDefault(emptyList()).filter { it.isEnabled }
            providers.forEach { provider ->
                val key = provider.firstUsableApiKey
                if (key.isBlank()) {
                    failed++
                    return@forEach
                }
                val result = modelApiService.fetchModels(
                    provider.effectiveBaseUrl(key),
                    key,
                    provider.type,
                    provider.useFullUrl,
                    provider.customHeaders
                )
                result.onSuccess { fetched ->
                    val models = fetched.models.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                    if (models.isNotEmpty()) {
                        runCatching { aiProviderRepository.updateModels(provider.id, models) }
                    }
                    updated++
                }.onFailure { failed++ }
            }
            refresh()
            _modelsLoading.value = false
            _modelFetchMessage.value = buildString {
                append("已更新 $updated 个提供商的模型")
                if (failed > 0) append("，$failed 个拉取失败")
            }
        }
    }

    fun createTeam(form: TeamForm, onResult: (TeamSaveResult) -> Unit) =
        saveTeam(form, null, onResult)

    /**
     * 「让 AI 排人分工」：根据团队说明从已启用子代理里挑人，并给每人一个队内角色名与职责。
     * 失败时返回错误文案，由调用方原样展示；不静默用兜底名单顶替。
     */
    fun autoCompose(description: String, onResult: (members: List<TeamMember>?, error: String?) -> Unit) {
        viewModelScope.launch {
            val agents = _agentOptions.value
            if (agents.isEmpty()) {
                onResult(null, "没有可用的子代理，先到「子代理」页启用或新建")
                return@launch
            }
            if (description.isBlank()) {
                onResult(null, "先写一段团队说明，AI 才知道要排哪些角色")
                return@launch
            }
            val provider = runCatching { resolveDefaultProvider() }.getOrNull()
            if (provider == null) {
                onResult(null, "没有可用的 AI 提供商，或提供商下没有可选模型；请先在「AI 供应商」里选择模型")
                return@launch
            }
            val providerInstance = runCatching { providerInstanceFactory.create(provider, "team-autocompose") }.getOrNull()
            if (providerInstance == null) {
                onResult(null, "创建模型实例失败")
                return@launch
            }
            val system = "你是团队编队助手。只输出 JSON 数组，不要解释、不要代码块。"
            val user = buildString {
                append("团队目标：").append(description.trim()).append("\n\n")
                append("可选子代理（format: 名称 — 说明）：\n")
                agents.forEach { append("- ").append(it.name).append(" — ").append(it.description).append('\n') }
                append("\n请从上面挑选 2~6 个最合适的子代理组成团队，给每个成员起一个队内角色名（中文，8 字以内），")
                append("并写一句该成员在本团队里的职责。")
                append("\n输出格式：[{\"name\":\"角色名\",\"agent\":\"子代理名称\",\"prompt\":\"职责\"}]")
            }
            val reply = runCatching {
                providerInstance.complete(
                    systemPrompt = system,
                    messages = listOf(AgentMessage.UserMessage(content = user))
                ).content
            }
            runCatching { providerInstance.close() }
            val text = reply.getOrNull()
            if (reply.isFailure || text.isNullOrBlank()) {
                onResult(null, "AI 编队失败：${reply.exceptionOrNull()?.message ?: "模型没有返回内容"}")
                return@launch
            }
            val members = runCatching { parseComposedMembers(text, agents) }.getOrNull()
            if (members.isNullOrEmpty()) {
                onResult(null, "AI 返回的编队格式无法解析，换个模型或手动添加成员")
            } else {
                onResult(members, null)
            }
        }
    }

    fun deleteTeam(name: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { teamRepository.delete(name) }
            _teams.value = withContext(Dispatchers.IO) { teamRepository.listAll() }
        }
    }

    private fun parseComposedMembers(text: String, agents: List<TeamAgentOption>): List<TeamMember> {
        val start = text.indexOf('[')
        val end = text.lastIndexOf(']')
        if (start < 0 || end <= start) return emptyList()
        val array = Json.parseToJsonElement(text.substring(start, end + 1)).jsonArray
        val byName = agents.associateBy { it.name.lowercase() }
        return array.mapIndexedNotNull { index, element ->
            val obj = element.jsonObject
            val agent = obj["agent"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val matched = byName[agent.lowercase()]
                ?: agents.firstOrNull { it.name.contains(agent, true) || agent.contains(it.name, true) }
                ?: return@mapIndexedNotNull null
            val name = obj["name"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { matched.name }.take(TeamDefinition.MAX_NAME_LENGTH)
            TeamMember(
                name = name,
                agent = matched.name,
                prompt = obj["prompt"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
                isLead = index == 0
            )
        }.take(TeamDefinition.MAX_MEMBERS)
    }

    private suspend fun resolveDefaultProvider(): AIProviderConfig? {
        val providers = aiProviderRepository.getAllProviders().first().filter { it.isEnabled }
        if (providers.isEmpty()) return null
        val defaultId = defaultModelSettingsRepository.getDefaultProviderId()
        val config = providers.firstOrNull { it.id == defaultId } ?: providers.first()
        val preferred = defaultModelSettingsRepository.getDefaultModel()
        // 没设全局默认模型时不能直接把空 model 发出去（服务端会 400）：
        // 依次回退到提供商当前选中模型、默认模型、模型列表第一个。
        val model = listOfNotNull(
            preferred.takeIf { it.isNotBlank() && (config.models.isEmpty() || it in config.models) },
            config.selectedModel.takeIf { it.isNotBlank() },
            config.defaultModel.takeIf { it.isNotBlank() },
            config.models.firstOrNull { it.isNotBlank() }
        ).firstOrNull() ?: return null
        return config.copy(selectedModel = model)
    }

    private fun TeamSaveError.toMessage(): String = when (this) {
        TeamSaveError.INVALID_NAME -> "名称或说明不合法：名称 1~40 字符、说明 ≤500 字、协作方式 ≤1200 字"
        TeamSaveError.NAME_CONFLICT -> "已存在同名团队"
        TeamSaveError.MEMBER_LIMIT -> "成员最多 ${TeamDefinition.MAX_MEMBERS} 个"
        TeamSaveError.NO_MEMBERS -> "至少添加一个成员"
        TeamSaveError.IO_FAILED -> "写文件失败，检查存储空间"
    }
}
