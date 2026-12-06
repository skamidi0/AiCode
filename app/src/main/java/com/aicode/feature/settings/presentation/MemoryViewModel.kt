package com.aicode.feature.settings.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.memory.Memory
import com.aicode.feature.agent.domain.memory.MemoryRepository
import com.aicode.feature.agent.domain.memory.MemoryScope
import com.aicode.feature.settings.data.repository.MemoryToggleRepository
import com.aicode.feature.workspace.data.repository.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

/** 记忆页状态：全局与项目两层分开列，方便设置页分组展示。 */
data class MemoryUiState(
    val global: List<Memory> = emptyList(),
    val project: List<Memory> = emptyList(),
    val projectPath: String = "",
    val loading: Boolean = true
) {
    val hasWorkspace: Boolean get() = projectPath.isNotBlank()
    val projectName: String get() = projectPath.trimEnd('/').substringAfterLast('/')
}

/**
 * 记忆设置页：只管理磁盘上的全局/项目记忆文件。
 * 记忆内容不进入系统提示词或会话历史；AI 仅通过 `memory` 工具按需 list/read。
 */
@HiltViewModel
class MemoryViewModel @Inject constructor(
    private val repository: MemoryRepository,
    private val workspaceRepository: WorkspaceRepository,
    private val memoryToggleRepository: MemoryToggleRepository
) : ViewModel() {

    private val _state = MutableStateFlow(MemoryUiState())
    val state: StateFlow<MemoryUiState> = _state.asStateFlow()

    private val _memoryEnabled = MutableStateFlow(true)
    val memoryEnabled: StateFlow<Boolean> = _memoryEnabled.asStateFlow()

    init {
        viewModelScope.launch {
            memoryToggleRepository.enabledFlow.collect { enabled ->
                _memoryEnabled.value = enabled
            }
        }
        refresh()
    }

    fun setMemoryEnabled(enabled: Boolean) {
        _memoryEnabled.value = enabled
        viewModelScope.launch { memoryToggleRepository.setEnabled(enabled) }
    }

    fun refresh() {
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            val loaded = withContext(Dispatchers.IO) {
                MemoryUiState(
                    global = repository.listGlobalMemories(),
                    project = repository.listProjectMemories(projectRoot),
                    projectPath = projectRoot,
                    loading = false
                )
            }
            _state.value = loaded
        }
    }

    fun save(
        name: String,
        description: String,
        content: String,
        scope: MemoryScope,
        onResult: (Boolean) -> Unit
    ) {
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            val ok = withContext(Dispatchers.IO) {
                repository.saveMemory(name, description, content, scope, projectRoot)
            }
            refresh()
            onResult(ok)
        }
    }

    fun delete(memory: Memory, onResult: (Boolean) -> Unit) {
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            val ok = withContext(Dispatchers.IO) {
                repository.deleteMemory(memory.name, memory.scope, projectRoot)
            }
            refresh()
            onResult(ok)
        }
    }

    fun deleteMemories(memories: List<Memory>, onResult: (Boolean) -> Unit) {
        if (memories.isEmpty()) {
            onResult(true)
            return
        }
        viewModelScope.launch {
            val projectRoot = workspaceRepository.currentPath()
            val ok = withContext(Dispatchers.IO) {
                memories.all { repository.deleteMemory(it.name, it.scope, projectRoot) }
            }
            refresh()
            onResult(ok)
        }
    }
}
