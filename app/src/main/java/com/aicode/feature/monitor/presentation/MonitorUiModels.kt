package com.aicode.feature.monitor.presentation

import androidx.compose.runtime.Immutable
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import java.io.File

/**
 * 监控台顶层操控阶段。与 Agent 运行状态、手机控制动作状态聚合得到；
 * 后端没有对应事件时退回 [IDLE] / [WAITING_RESULT]，不伪造正在执行的画面。
 */
enum class MonitorStage {
    /** 空闲：无 Agent 运行、无手机控制动作。 */
    IDLE,

    /** 正在启动目标应用。 */
    LAUNCHING_APP,

    /** 等待目标页面加载完成。 */
    WAITING_PAGE,

    /** 正在执行点击操作。 */
    CLICKING,

    /** 正在向目标界面输入文本。 */
    INPUTTING,

    /** 等待操作结果 / Agent 流式输出中。 */
    WAITING_RESULT,

    /** 本轮任务报错。 */
    ERROR
}

/** 单条动作流记录的执行状态。 */
enum class MonitorEntryStatus {
    PENDING,
    RUNNING,
    SUCCESS,
    FAILED
}

/**
 * 动作流中的一条记录：启动应用、等待加载、点击、输入、等待跳转、校验结果或一次工具调用。
 *
 * 耗时只在观测到起止时间时填充；后端未上报时间戳的记录 [elapsedMs] 为 null，UI 显示「—」，
 * 不估算、不补虚假数字。
 */
@Immutable
data class MonitorFlowEntry(
    val id: String,
    /** 动作类型：open_app / wait_page / click / input / wait_nav / verify / tool。 */
    val kind: String,
    val title: String,
    val detail: String = "",
    val status: MonitorEntryStatus = MonitorEntryStatus.PENDING,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val failureReason: String? = null,
    /** 关联日志标签（工具名 / 操作名），供日志入口定位。 */
    val logTag: String? = null
) {
    val elapsedMs: Long?
        get() = if (finishedAt != null) finishedAt - startedAt else null
}

/** 一次已调用 / 正在调用的工具记录。 */
@Immutable
data class MonitorToolCall(
    val id: String,
    val toolName: String,
    val args: String,
    val isError: Boolean = false,
    val startedAt: Long,
    val finishedAt: Long? = null
) {
    val elapsedMs: Long?
        get() = if (finishedAt != null) finishedAt - startedAt else null
}

/** 目标应用与运行环境（无障碍 / Shell / Root / Hook）的实时快照。 */
@Immutable
data class MonitorEnvState(
    val accessibilityEnabled: Boolean,
    val shizukuState: ShizukuState,
    val rootAvailable: Boolean,
    val hookAvailable: Boolean,
    /** 当前仍在上报 Hook 状态的目标进程数量。 */
    val hookAliveCount: Int,
    val targetPackage: String?,
    val targetAppLabel: String?,
    /** 界面快照（无障碍节点）数量；无快照时为 0。 */
    val snapshotNodeCount: Int,
    val snapshotUpdatedAt: Long
)

/** 内置工具目录的静态条目（二级页展示用，来自 ToolRegistry 元数据）。 */
@Immutable
data class MonitorToolCatalogItem(
    val name: String,
    val description: String,
    val group: String,
    val summary: String
)

/** 监控台聚合后的整体 UI 状态。 */
@Immutable
data class MonitorUiState(
    val stage: MonitorStage = MonitorStage.IDLE,
    val targetPackage: String? = null,
    val targetAppLabel: String? = null,
    val taskTitle: String = "",
    val startedAt: Long? = null,
    val lastActionAt: Long? = null,
    val paused: Boolean = false,
    val errorMessage: String? = null,
    val flow: List<MonitorFlowEntry> = emptyList(),
    val toolCalls: List<MonitorToolCall> = emptyList(),
    val env: MonitorEnvState? = null,
    val logFiles: List<File> = emptyList()
)
