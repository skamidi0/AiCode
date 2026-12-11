package com.aicode.feature.agent.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 悬浮窗对话总线：把当前会话的思考块、普通消息和工具调用折叠块快照转发给 Agent 审批悬浮窗。
 *
 * 面板只保留最近一条思考、最近一条工具调用和最近一条普通会话消息，顺序为思考 → 工具 → 会话；
 * 单条正文截断到 [MAX_TEXT] 字；不携带图片 base64，也不复制工具结果大段正文。
 * 总线只做快照转发，不持有渲染展开状态。
 */
@Singleton
class OverlayChatBus @Inject constructor() {

    data class OverlayChatLine(
        val id: String,
        val kind: String,
        val role: String,
        val title: String?,
        val text: String,
        val createdAt: Long
    )

    private val _state = MutableStateFlow<List<OverlayChatLine>>(emptyList())
    val state: StateFlow<List<OverlayChatLine>> = _state.asStateFlow()

    /**
     * 由 ViewModel 在消息快照更新时调用；每次基于最新快照重建列表，
     * 流式增量重复推送不会造成重复气泡。
     */
    fun submit(lines: List<OverlayChatLine>) {
        val cleaned = lines.mapNotNull { line ->
            val text = line.text.trim()
            val title = line.title?.trim().orEmpty()
            if (text.isEmpty() && title.isEmpty()) return@mapNotNull null
            line.copy(title = title.ifEmpty { null }, text = truncate(text))
        }
        val latestThinking = cleaned.lastOrNull { it.kind == KIND_THINKING }
        val latestTool = cleaned.lastOrNull { it.kind == KIND_TOOL }
        // 审批/对话浮窗优先展示最近一条助手回复；用户消息只作为历史上下文，不能顶替 AI 的实时消息。
        val latestAssistant = cleaned.lastOrNull { it.kind == KIND_MESSAGE && it.role == ROLE_ASSISTANT }
        val latestMessage = latestAssistant
            ?: cleaned.lastOrNull { it.kind != KIND_THINKING && it.kind != KIND_TOOL }
        _state.value = listOfNotNull(latestThinking, latestTool, latestMessage)
    }

    private fun truncate(text: String): String =
        if (text.length <= MAX_TEXT) text else text.take(MAX_TEXT) + "…"

    companion object {
        const val MAX_TEXT = 500

        const val KIND_THINKING = "THINKING"
        const val KIND_MESSAGE = "MESSAGE"
        const val KIND_TOOL = "TOOL"
        const val ROLE_ASSISTANT = "助手"
        const val ROLE_USER = "用户"
    }
}
