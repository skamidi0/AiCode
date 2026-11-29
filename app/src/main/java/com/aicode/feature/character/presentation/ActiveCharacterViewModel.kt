package com.aicode.feature.character.presentation

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.character.domain.ActiveCharacterRepository
import com.aicode.feature.character.domain.CharacterCard
import com.aicode.feature.character.domain.CharacterCardRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

/**
 * 聊天顶栏「角色」胶囊的数据源。
 *
 * 角色是**会话级**的：会话显式绑定优先，未绑定才跟随全局默认。
 * 宿主（AIChatPanel）在会话切换时调用 [attachSession]。
 */
@HiltViewModel
class ActiveCharacterViewModel @Inject constructor(
    private val cardRepository: CharacterCardRepository,
    private val activeRepository: ActiveCharacterRepository
) : ViewModel() {

    data class HeaderState(
        val activeId: String? = null,
        val activeName: String? = null,
        val activeAvatar: String? = null,
        /** 当前会话是否显式绑定过角色（抽屉里区分「跟随全局」与「本会话指定」）。 */
        val sessionBound: Boolean = false,
        val cards: List<CharacterCard> = emptyList()
    )

    private val sessionId = MutableStateFlow<String?>(null)

    fun attachSession(id: String?) {
        sessionId.value = id
    }

    val state: StateFlow<HeaderState> = combine(
        cardRepository.revision.map { cardRepository.listAll() },
        activeRepository.activeId,
        activeRepository.sessionRoles,
        sessionId
    ) { cards, globalId, sessionRoles, sid ->
        val bound = sid?.let { sessionRoles[it] }
        val effective = (bound ?: globalId)?.takeIf { it.isNotBlank() }
        val card = cards.firstOrNull { it.id == effective }
        HeaderState(
            activeId = effective,
            activeName = card?.name,
            activeAvatar = card?.avatarUri,
            sessionBound = bound != null,
            cards = cards
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HeaderState())

    /** 切换当前会话的角色；没有会话时退化为改全局默认。 */
    fun selectRole(cardId: String?) {
        val sid = sessionId.value
        if (sid == null) {
            activeRepository.setActive(cardId)
        } else {
            viewModelScope.launch { activeRepository.setSessionRole(sid, cardId) }
        }
    }

    /** 把当前会话的角色选择设为全局默认（新建会话沿用）。 */
    fun promoteToGlobal() {
        activeRepository.setActive(state.value.activeId)
    }
}
