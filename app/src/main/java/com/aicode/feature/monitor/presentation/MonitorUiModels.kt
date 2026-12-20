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

/**
 * 目标应用与运行环境（无障碍 / Shell / Root / Hook）的实时快照。
 *
 * Root 与 Hook 区分「检测中 / 可用 / 待确认 / 不可用」三态，[rootDetail]、[hookDetail]
 * 携带具体原因；不用未初始化或旧缓存状态直接填「不可用」。
 */
@Immutable
data class MonitorEnvState(
    val accessibilityEnabled: Boolean,
    val shizukuState: ShizukuState,
    /** Root 是否已完成探测。 */
    val rootChecked: Boolean,
    /** Root（su 返回 uid=0）实际可用。 */
    val rootAvailable: Boolean,
    /** Root 不可用 / 待确认时的具体原因（su 未授权、未发现 su 等）。 */
    val rootDetail: String = "",
    /** Hook 通道状态：alive / unknown / none。 */
    val hookState: String,
    /** Hook 通道说明或未连通原因。 */
    val hookDetail: String = "",
    /** 当前仍在上报 Hook 状态的目标进程数量。 */
    val hookAliveCount: Int,
    val targetPackage: String?,
    val targetAppLabel: String?,
    /** 界面快照（无障碍节点）数量；仅作环境参考，预览区不展示节点文本树。 */
    val snapshotNodeCount: Int,
    val snapshotUpdatedAt: Long
)

/** 被操控画面的截图快照；无可用截图时 [file] 为 null，UI 显示「暂无画面」。 */
@Immutable
data class MonitorSnapshot(
    val file: File? = null,
    val updatedAt: Long = 0L,
    /** 截图来源：browser（内置浏览器 WebView）/ native（目标应用）/ 空表示无截图。 */
    val source: String = ""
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
    val snapshot: MonitorSnapshot = MonitorSnapshot(),
    val logFiles: List<File> = emptyList()
)
