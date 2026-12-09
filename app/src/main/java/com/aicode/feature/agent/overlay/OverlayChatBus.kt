package com.aicode.feature.agent.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 悬浮窗对话总线：把当前会话的用户 / 助手消息快照转发给 Agent 审批悬浮窗的对话标签页。
 *
 * 只保留最近 [MAX_LINES] 条；单条文本截断到 [MAX_TEXT] 字；不携带图片 base64，
 * 也不复制工具结果大段正文（TOOL 消息不进入对话列表）。总线只做快照转发，不持有渲染状态。
 */
@Singleton
class OverlayChatBus @Inject constructor() {

    data class OverlayChatLine(
        val role: String,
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
                val text = line.text.trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                line.copy(text = truncate(text))
            }
            .takeLast(MAX_LINES)
    }

    private fun truncate(text: String): String =
        if (text.length <= MAX_TEXT) text else text.take(MAX_TEXT) + "…"

    companion object {
        const val MAX_LINES = 30
        const val MAX_TEXT = 500
    }
}
