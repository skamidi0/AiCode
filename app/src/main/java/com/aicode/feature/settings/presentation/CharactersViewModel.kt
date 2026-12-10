package com.aicode.feature.settings.presentation

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.character.domain.ActiveCharacterRepository
import com.aicode.feature.character.domain.CharacterCard
import com.aicode.feature.character.domain.CharacterCardCodec
import com.aicode.feature.character.domain.CharacterCardRepository
import com.aicode.feature.settings.domain.model.AIProviderConfig
import com.aicode.feature.settings.domain.repository.AIProviderRepository
import com.aicode.feature.agent.domain.memory.MemoryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import javax.inject.Inject

/** 设置页「角色卡」分区的状态与操作。 */
@HiltViewModel
class CharactersViewModel @Inject constructor(
    private val repository: CharacterCardRepository,
    private val activeRepository: ActiveCharacterRepository,
    private val providerRepository: AIProviderRepository,
    private val memoryRepository: MemoryRepository
) : ViewModel() {

    /** 可绑定模型：提供商 + 该提供商下的模型名。 */
    data class ModelOption(val providerId: String, val providerName: String, val model: String)

    private val _cards = MutableStateFlow<List<CharacterCard>>(emptyList())
    val cards: StateFlow<List<CharacterCard>> = _cards.asStateFlow()

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    val activeId: StateFlow<String?> = activeRepository.activeId

    private val _modelOptions = MutableStateFlow<List<ModelOption>>(emptyList())
    val modelOptions: StateFlow<List<ModelOption>> = _modelOptions.asStateFlow()

    /** 可绑定的记忆空间：全局 memory 名称（项目级在会话里按 projectRoot 再解析）。 */
    private val _memoryOptions = MutableStateFlow<List<String>>(emptyList())
    val memoryOptions: StateFlow<List<String>> = _memoryOptions.asStateFlow()

    init {
        refresh()
        refreshMemories()
        viewModelScope.launch {
            providerRepository.getAllProviders().collect { providers ->
                _modelOptions.value = providers
                    .filter { it.isEnabled }
                    .flatMap { cfg -> modelNames(cfg).map { ModelOption(cfg.id, cfg.name, it) } }
            }
        }
    }

    /** 刷新记忆候选（记忆增删后调用）。 */
    fun refreshMemories() {
        viewModelScope.launch {
            _memoryOptions.value = withContext(Dispatchers.IO) {
                runCatching { memoryRepository.listMemories(null).map { it.name }.distinct().sorted() }
                    .getOrDefault(emptyList())
            }
        }
    }

    /** 绑定记忆空间；null 表示不绑定。 */
    fun bindMemory(cardId: String, name: String?) {
        viewModelScope.launch {
            val card = _cards.value.firstOrNull { it.id == cardId } ?: return@launch
            val ok = withContext(Dispatchers.IO) {
                repository.save(card.copy(memorySpace = name, updatedAt = System.currentTimeMillis()))
            }
            refresh()
            if (!ok) _message.value = "保存记忆绑定失败"
        }
    }

    /** 选头像：复制到本地副本后写入 avatarUri。 */
    fun setAvatar(cardId: String, uri: android.net.Uri) {
        viewModelScope.launch {
            val card = _cards.value.firstOrNull { it.id == cardId } ?: return@launch
            val path = withContext(Dispatchers.IO) { repository.saveAvatar(cardId, uri) }
            if (path == null) {
                _message.value = "读取头像失败"
                return@launch
            }
            com.aicode.feature.character.presentation.invalidateAvatarCache(path)
            val ok = withContext(Dispatchers.IO) {
                repository.save(card.copy(avatarUri = path, updatedAt = System.currentTimeMillis()))
            }
            refresh()
            if (!ok) _message.value = "保存头像失败"
        }
    }

    private fun modelNames(config: AIProviderConfig): List<String> {
        val list = config.models.ifEmpty { listOf(config.defaultModel) }
        return list.filter { it.isNotBlank() }.distinct()
    }

    /** 启用 / 停用某张角色卡（全局同时只启用一张）。 */
    fun setActive(id: String?) {
        activeRepository.setActive(id)
        _message.value = if (id == null) "已退出角色扮演" else "已启用该角色卡，下次对话起生效"
    }

    fun refresh() {
        viewModelScope.launch {
            _cards.value = withContext(Dispatchers.IO) { repository.listAll() }
        }
    }

    /** 新建或更新（[existingId] 非空表示更新）。 */
    fun saveCard(
        existingId: String?,
        name: String,
        description: String,
        personality: String,
        scenario: String,
        firstMessage: String,
        exampleDialogue: String,
        identityPrompt: String = "",
        tags: String = "",
        onDone: () -> Unit
    ) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val previous = existingId?.let { id -> _cards.value.firstOrNull { it.id == id } }
            val card = CharacterCard(
                id = existingId ?: CharacterCardCodec.newId(),
                name = name.trim().take(CharacterCard.MAX_NAME_LENGTH),
                description = description,
                personality = personality,
                scenario = scenario,
                firstMessage = firstMessage,
                exampleDialogue = exampleDialogue,
                creatorNotes = previous?.creatorNotes.orEmpty(),
                avatarUri = previous?.avatarUri,
                providerId = previous?.providerId,
                model = previous?.model,
                memorySpace = previous?.memorySpace,
                identityPrompt = identityPrompt,
                tags = tags,
                createdAt = previous?.createdAt ?: now,
                updatedAt = now
            )
            val ok = withContext(Dispatchers.IO) { repository.save(card) }
            refresh()
            if (ok) onDone() else _message.value = "保存角色卡失败"
        }
    }

    /** 绑定模型（providerId/model 传 null 表示跟随会话默认）。 */
    fun bindModel(cardId: String, providerId: String?, model: String?) {
        viewModelScope.launch {
            val card = _cards.value.firstOrNull { it.id == cardId } ?: return@launch
            val updated = card.copy(
                providerId = providerId,
                model = model,
                updatedAt = System.currentTimeMillis()
            )
            val ok = withContext(Dispatchers.IO) { repository.save(updated) }
            refresh()
            if (!ok) _message.value = "保存绑定失败"
        }
    }

    fun delete(id: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) {
                repository.delete(id)
                repository.deleteAvatar(id)
                // 清掉所有指向这张卡的会话绑定，否则那些会话的人设会静默失效。
                activeRepository.clearSessionBindings(id)
            }
            refresh()
        }
    }

    fun importFromUri(uri: Uri) {
        importFromUris(listOf(uri))
    }

    /** 批量导入角色卡；逐个读取校验，结束后统一刷新列表并汇总提示。 */
    fun importFromUris(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            val outcomes = withContext(Dispatchers.IO) {
                uris.flatMap { repository.importArchiveUri(it) }
            }
            refresh()
            val errors = outcomes.mapNotNull { it.error }
            val cards = outcomes.mapNotNull { it.card }
            _message.value = when {
                errors.isNotEmpty() -> errors.first()
                cards.size == 1 -> {
                    val card = cards.first()
                    val bodyLength = card.identityPrompt.length
                    val descLength = card.description.length
                    if (bodyLength + descLength == 0) {
                        "已导入「${card.name}」，但这个文件里没有正文/简介，请检查格式"
                    } else {
                        "已导入「${card.name}」（正文 $bodyLength 字，简介 $descLength 字）"
                    }
                }
                cards.isNotEmpty() -> "已导入 ${cards.size} 张角色卡"
                else -> "导入失败"
            }
        }
    }

    fun exportArchive(card: CharacterCard, format: String, onReady: (File) -> Unit) {
        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) { repository.exportToArchive(card, format) }
            if (file != null) onReady(file) else _message.value = "导出角色卡失败"
        }
    }

    fun clearMessage() {
        _message.value = null
    }
}
