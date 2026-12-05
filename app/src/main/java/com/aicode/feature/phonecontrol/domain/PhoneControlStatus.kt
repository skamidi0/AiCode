package com.aicode.feature.phonecontrol.domain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 无障碍手机控制的实时状态，供悬浮球和面板展示当前操作。
 * 只保存短标签和最近步骤，不复制屏幕文本、工具参数或大段结果。
 */
@Singleton
class PhoneControlStatus @Inject constructor() {
    data class State(
        val active: Boolean = false,
        val currentAction: String? = null,
        val recentSteps: List<String> = emptyList(),
        val finished: Boolean = false,
        val resultSummary: String? = null,
        val success: Boolean? = null,
        val updatedAt: Long = 0L
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun begin(action: String) {
        val previous = _state.value
        _state.value = previous.copy(
            active = true,
            currentAction = action,
            recentSteps = (listOf(action) + previous.recentSteps).take(MAX_STEPS),
            finished = false,
            resultSummary = null,
            success = null,
            updatedAt = System.currentTimeMillis()
        )
    }

    fun end() {
        val previous = _state.value
        _state.value = previous.copy(
            active = false,
            currentAction = null,
            finished = true,
            resultSummary = previous.currentAction ?: previous.recentSteps.firstOrNull(),
            updatedAt = System.currentTimeMillis()
        )
    }

    fun finish(summary: String?, success: Boolean?) {
        val previous = _state.value
        _state.value = previous.copy(
            active = false,
            currentAction = null,
            finished = true,
            resultSummary = summary ?: previous.currentAction ?: previous.recentSteps.firstOrNull(),
            success = success,
            updatedAt = System.currentTimeMillis()
        )
    }

    fun clear() {
        _state.value = State()
    }

    private companion object {
        const val MAX_STEPS = 8
    }
}
