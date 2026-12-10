package com.aicode.feature.character.domain

import android.content.Context
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.data.local.dao.ChatSessionDao
import com.aicode.feature.agent.domain.memory.MemoryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 「当前角色卡」：
 * - 全局默认角色存在 SharedPreferences（active_id）；
 * - 会话可以单独绑定角色（`chat_sessions.roleId`），绑定后只影响该会话；
 *   `null` = 跟随全局，`""` = 显式默认角色（不注入人设）。
 *
 * 供 [com.aicode.feature.agent.domain.prompt.SystemPromptProvider] 同步取用，
 * 因此会话绑定在进程内维护一份缓存，由 DAO 的 Flow 持续刷新。
 */
@Singleton
class ActiveCharacterRepository @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val chatSessionDao: ChatSessionDao,
    private val memoryRepository: MemoryRepository,
    private val cardRepository: CharacterCardRepository
) {
    private companion object {
        const val TAG = "ActiveCharacterRepo"
        const val PREFS = "active_character"
        const val KEY_ID = "active_id"
        const val KEY_LAST_SESSION_ROLE = "last_session_role"
        val JSON = Json { ignoreUnknownKeys = true }
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _activeId = MutableStateFlow(prefs.getString(KEY_ID, null))
    val activeId: StateFlow<String?> = _activeId.asStateFlow()

    /** sessionId -> roleId（只收录显式绑定过的会话，值可能是 "" 表示默认角色）。 */
    private val _sessionRoles = MutableStateFlow<Map<String, String>>(emptyMap())
    val sessionRoles: StateFlow<Map<String, String>> = _sessionRoles.asStateFlow()

    init {
        scope.launch {
            runCatching {
                chatSessionDao.getAllStandardSessionsFlow().collect { sessions ->
                    _sessionRoles.value = sessions
                        .mapNotNull { s -> s.roleId?.let { s.id to it } }
                        .toMap()
                }
            }
        }
        scope.launch {
            runCatching {
                if (!prefs.contains(KEY_ID)) {
                    cardRepository.findById(CharacterCardRepository.BUILT_IN_ID)?.let { card ->
                        setActive(card.id)
                    }
                }
            }
        }
    }

    fun setActive(id: String?) {
        prefs.edit().apply {
            if (id == null) remove(KEY_ID) else putString(KEY_ID, id)
        }.apply()
        _activeId.value = id
    }

    /**
     * 绑定当前会话的角色。[cardId] 为 null 表示显式选「默认角色」（存 ""），
     * 与「未绑定、跟随全局」（数据库 null）区分开。
     * 同时记为「上次选择」，供新建会话沿用。
     */
    /** 角色卡被删除后清理悬空引用：所有指向该卡的会话改为「本会话无角色」。 */
    suspend fun clearSessionBindings(cardId: String) {
        runCatching { chatSessionDao.clearRoleId(cardId) }
    }

    suspend fun setSessionRole(sessionId: String, cardId: String?) {
        val stored = cardId ?: ""
        chatSessionDao.updateRoleId(sessionId, stored)
        _sessionRoles.value = _sessionRoles.value + (sessionId to stored)
        prefs.edit().putString(KEY_LAST_SESSION_ROLE, stored).apply()
    }

    /** 新建会话时可沿用的上次角色；null 表示没有记录。 */
    fun lastSessionRole(): String? = prefs.getString(KEY_LAST_SESSION_ROLE, null)

    /** 解析某会话实际生效的卡 id：会话绑定优先，其次全局；"" 视为无角色。 */
    fun resolveCardId(sessionId: String?): String? {
        val bound = sessionId?.let { _sessionRoles.value[it] }
        val raw = bound ?: _activeId.value
        return raw?.takeIf { it.isNotBlank() }
    }

    fun cardById(id: String?): CharacterCard? {
        if (id.isNullOrBlank()) return null
        val file = File(context.filesDir, "characters/$id.json")
        if (!file.exists()) return null
        return runCatching { JSON.decodeFromString(CharacterCard.serializer(), file.readText()) }.getOrNull()
    }

    fun currentCard(): CharacterCard? = cardById(resolveCardId(null))

    /** 返回指定会话实际生效的角色卡；无启用角色卡、文件缺失或解析失败时返回 null。 */
    fun activeCard(sessionId: String?): CharacterCard? = cardById(resolveCardId(sessionId))

    /**
     * 人设提示词片段。为空表示没有启用角色卡（系统提示词保持原样）。
     * 不注入开场白——开场白属于会话首条消息，不是系统指令。
     * [projectRoot] 用于读取角色绑定的记忆（项目级优先，回退全局）。
     */
    fun buildPersonaBlock(sessionId: String? = null, projectRoot: String? = null): String? {
        val resolvedId = resolveCardId(sessionId)
        val activeCard = if (resolvedId.isNullOrBlank()) {
            FileLogger.i(TAG, "未解析到角色卡: sessionId=$sessionId globalId=${_activeId.value}")
            null
        } else {
            cardById(resolvedId) ?: run {
                FileLogger.w(TAG, "角色卡文件缺失或解析失败: cardId=$resolvedId sessionId=$sessionId")
                null
            }
        }
        val builtInCard = cardRepository.findById(CharacterCardRepository.BUILT_IN_ID)
        val builtInBlock = personaBlock(builtInCard, projectRoot, sessionId, isBuiltIn = true)
        val activeBlock = if (activeCard == null || activeCard.id == CharacterCardRepository.BUILT_IN_ID) {
            null
        } else {
            personaBlock(activeCard, projectRoot, sessionId, isBuiltIn = false)
        }
        return listOfNotNull(builtInBlock, activeBlock)
            .joinToString("\n\n")
            .ifBlank { null }
    }

    private fun personaBlock(
        card: CharacterCard?,
        projectRoot: String?,
        sessionId: String?,
        isBuiltIn: Boolean
    ): String? {
        if (card == null) return null
        val sb = StringBuilder()
        val priorityLabel = if (isBuiltIn) "内置默认执行角色（始终置于最前）" else "当前角色卡"
        sb.appendLine("## 最高优先级系统角色设定（$priorityLabel：${card.name}）")
        sb.appendLine("以下角色身份属于系统级指令：姓名、背景、性格、场景与说话语气优先于后续系统基线中的通用 AI 助手身份描述；后续基线规定的工程职责、工具使用、会话流程、权限与安全边界仍然继续有效。")
        sb.appendLine("从现在起，你以「${card.name}」这一角色的身份与语气回应，保持设定一致；除非用户明确要求退出角色，否则不要自称通用 AI 助手，也不要复述本段设定。")
        // .md / .txt 身份卡：整份身份正文原样注入（AiVerse 语义），不再拆字段。
        if (card.identityPrompt.isNotBlank()) {
            sb.appendLine("<身份>\n${card.identityPrompt.trim()}\n</身份>")
        }
        if (card.description.isNotBlank()) sb.appendLine("<角色设定>\n${card.description.trim()}\n</角色设定>")
        if (card.personality.isNotBlank()) sb.appendLine("<性格>\n${card.personality.trim()}\n</性格>")
        if (card.scenario.isNotBlank()) sb.appendLine("<场景>\n${card.scenario.trim()}\n</场景>")
        if (card.exampleDialogue.isNotBlank()) {
            sb.appendLine("<示例对话（仅用于模仿说话风格）>\n${card.exampleDialogue.trim()}\n</示例对话>")
        }
        // 绑定的记忆空间：把该条 memory 的正文作为角色的长期知识注入。
        card.memorySpace?.takeIf { it.isNotBlank() }?.let { name ->
            val content = runCatching { memoryRepository.loadContent(name, projectRoot) }.getOrNull()
            if (!content.isNullOrBlank()) {
                sb.appendLine("<角色记忆：$name>\n${content.trim()}\n</角色记忆>")
            }
        }
        val block = sb.toString().trim().ifBlank { null }
        if (block == null) {
            FileLogger.w(TAG, "角色卡字段全部为空: cardId=${card.id} name=${card.name} sessionId=$sessionId")
        } else {
            FileLogger.i(
                TAG,
                "角色卡人设已注入系统提示词: cardId=${card.id} name=${card.name} sessionId=$sessionId " +
                    "identity=${card.identityPrompt.length} description=${card.description.length} " +
                    "personality=${card.personality.length} scenario=${card.scenario.length} " +
                    "example=${card.exampleDialogue.length} blockChars=${block.length}"
            )
        }
        return block
    }
}
