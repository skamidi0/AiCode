package com.aicode.feature.agent.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 聊天 Agent 的悬浮窗状态。数据源复用现有实时通知和审批通知 collector，
 * 悬浮窗只拿到标题、状态标签和审批摘要，不复制消息正文或大段工具结果。
 */
@Singleton
class AgentOverlayStatus @Inject constructor() {

    data class DetailEntry(
        val id: String,
        val kind: String,
        val title: String,
        val detail: String
    )

    data class RunningView(
        val sessionId: String,
        val title: String,
        val label: String,
        val recentTools: List<String> = emptyList(),
        val entries: List<DetailEntry> = emptyList()
    )

    data class PendingView(
        val sessionId: String,
        val title: String,
        val label: String,
        val kind: String,
        val requestId: String?
    )

    data class State(
        val running: List<RunningView> = emptyList(),
        val pending: List<PendingView> = emptyList(),
        val active: Boolean = false,
        val currentAction: String? = null,
        val updatedAt: Long = 0L
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun updateRunning(running: List<RunningView>) {
        _state.value = _state.value.copy(
            running = running,
            active = running.isNotEmpty(),
            currentAction = running.firstOrNull()?.label,
            updatedAt = System.currentTimeMillis()
        )
    }

    fun updatePending(pending: List<PendingView>) {
        _state.value = _state.value.copy(
            pending = pending,
            updatedAt = System.currentTimeMillis()
        )
    }
}
