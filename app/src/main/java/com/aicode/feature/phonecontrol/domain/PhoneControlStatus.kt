package com.aicode.feature.phonecontrol.domain

import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 手机控制的实时状态：由 Agent 审批悬浮窗订阅展示当前操作与最近步骤。
 *
 * 由 [PhoneControlTool] 每次执行读屏/点击/打开应用时上报。
 */
@Singleton
class PhoneControlStatus @Inject constructor() {
    data class State(
        /** 是否有操作正在进行。 */
        val active: Boolean = false,
        /** 当前操作描述（如「正在读屏」），无则 null。 */
        val currentAction: String? = null,
        /** 最近几步操作（倒序，最新在前）。 */
        val recentSteps: List<String> = emptyList(),
        /** 最近一次操作是否已结束（悬浮条据此进入可展开的结果态）。 */
        val finished: Boolean = false,
        /** 最近一次操作的结果摘要，无则 null。 */
        val resultSummary: String? = null,
        /** 最近一次操作是否成功；null 表示未知/未上报。 */
        val success: Boolean? = null,
        /** 本轮手机操控会话是否持续进行中（工具调用之间保持 true，直到释放控制）。 */
        val controlling: Boolean = false,
        /** 用户已接管手机，AI 暂不继续注入新手势。 */
        val takeover: Boolean = false,
        /** 本轮操控已被用户手动停止，后续手机操作不应继续执行。 */
        val stopped: Boolean = false
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val maxSteps = 8

    /**
     * 开始执行一个操作：记录步骤、更新当前操作。
     * 进行中状态由 Agent 审批悬浮窗订阅展示。
     */
    fun begin(action: String) {
        val prev = _state.value
        _state.value = prev.copy(
            active = true,
            controlling = true,
            takeover = false,
            currentAction = action,
            recentSteps = (listOf(action) + prev.recentSteps).take(maxSteps),
            finished = false,
            resultSummary = null,
            success = null
        )
    }

    /** 当前操作完成（保留最近步骤与结果摘要，供点开查看；悬浮控件退出进行中态）。 */
    fun end() {
        val prev = _state.value
        _state.value = prev.copy(
            active = false,
            controlling = false,
            currentAction = null,
            finished = true,
            resultSummary = prev.currentAction ?: prev.recentSteps.firstOrNull(),
            success = prev.success
        )
    }

    /**
     * 以明确的结果结束本轮操作：置完成态并结束 active，供 Agent 悬浮窗展示结果摘要。
     * [success] 为 null 表示未上报成败（按普通完成处理）。
     */
    fun finish(summary: String?, success: Boolean?) {
        val prev = _state.value
        _state.value = prev.copy(
            active = false,
            controlling = false,
            currentAction = null,
            finished = true,
            resultSummary = summary ?: prev.currentAction ?: prev.recentSteps.firstOrNull(),
            success = success
        )
    }

    /** 用户点击「接管」：暂停 AI 注入，把操作交还给用户。 */
    fun takeOver() {
        val prev = _state.value
        _state.value = prev.copy(
            active = false,
            takeover = true,
            currentAction = null,
            finished = true,
            resultSummary = "用户已接管手机"
        )
    }

    /** 用户把控制权交回 AI；交回后不保留旧的操控进行中态，等待新的手机操作开始。 */
    fun returnControlToAi() {
        val prev = _state.value
        _state.value = prev.copy(takeover = false, controlling = false)
    }

    /** 停止本轮手机操控：结束 AI 操作并隐藏操控悬浮件。 */
    fun stopControl() {
        _state.value = State(
            finished = true,
            resultSummary = "已停止手机操控",
            success = false,
            stopped = true
        )
    }

    fun isTakeover(): Boolean = _state.value.takeover

    fun isStopped(): Boolean = _state.value.stopped

    /** 清空本轮手机控制状态。 */
    fun clear() {
        _state.value = State()
    }
}
