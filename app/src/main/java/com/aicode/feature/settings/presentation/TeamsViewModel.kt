package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.subagent.AgentDefinitionRepository
import com.aicode.feature.team.domain.TeamDefinition
import com.aicode.feature.team.domain.TeamRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 团队页可选成员：名称 + 一句说明（来自已启用的子代理定义）。 */
data class TeamAgentOption(
    val name: String,
    val description: String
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
    private val agentDefinitionRepository: AgentDefinitionRepository
) : ViewModel() {

    private val _teams = MutableStateFlow<List<TeamDefinition>>(emptyList())
    val teams: StateFlow<List<TeamDefinition>> = _teams.asStateFlow()

    private val _agentOptions = MutableStateFlow<List<TeamAgentOption>>(emptyList())
    val agentOptions: StateFlow<List<TeamAgentOption>> = _agentOptions.asStateFlow()

    init {
        refresh()
    }

    fun refresh() {
        viewModelScope.launch {
            val teams = withContext(Dispatchers.IO) { teamRepository.listAll() }
            _teams.value = teams
        }
        viewModelScope.launch {
            val options = withContext(Dispatchers.IO) {
                agentDefinitionRepository.listEnabled().map {
                    TeamAgentOption(
                        name = it.definition.name,
                        description = it.definition.description
                    )
                }.sortedBy { it.name.lowercase() }
            }
            _agentOptions.value = options
        }
    }

    fun createTeam(name: String, description: String, memberNames: List<String>, onResult: (TeamSaveResult) -> Unit) {
        viewModelScope.launch {
            val error = withContext(Dispatchers.IO) {
                teamRepository.save(name, description, memberNames)
            }
            _teams.value = withContext(Dispatchers.IO) { teamRepository.listAll() }
            onResult(if (error == null) TeamSaveResult.Saved else TeamSaveResult.Failed(error))
        }
    }

    fun deleteTeam(name: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { teamRepository.delete(name) }
            _teams.value = withContext(Dispatchers.IO) { teamRepository.listAll() }
        }
    }
}
