package com.aicode.feature.agent.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 悬浮窗对话总线：把当前会话的消息快照转发给 Agent 审批悬浮窗的对话标签页。
 *
 * 行类型 [KIND_USER] / [KIND_ASSISTANT] 为普通消息行；[KIND_THINKING] 思考折叠块、
 * [KIND_TOOL] 工具折叠块。只保留最近 [MAX_LINES] 条；单条正文截断到 [MAX_TEXT] 字；
 * 不携带图片 base64，也不复制工具结果大段正文。总线只做快照转发，不持有渲染展开状态。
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
        _state.value = lines
            .mapNotNull { line ->
                val text = line.text.trim()
                val title = line.title?.trim().orEmpty()
                if (text.isEmpty() && title.isEmpty()) return@mapNotNull null
                line.copy(title = title.ifEmpty { null }, text = truncate(text))
            }
            .takeLast(MAX_LINES)
    }

    private fun truncate(text: String): String =
        if (text.length <= MAX_TEXT) text else text.take(MAX_TEXT) + "…"

    companion object {
        const val MAX_LINES = 30
        const val MAX_TEXT = 500

        const val KIND_USER = "USER"
        const val KIND_ASSISTANT = "ASSISTANT"
        const val KIND_THINKING = "THINKING"
        const val KIND_TOOL = "TOOL"
    }
}
