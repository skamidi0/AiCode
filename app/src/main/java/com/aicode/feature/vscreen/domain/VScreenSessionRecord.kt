package com.aicode.feature.vscreen.domain

import com.aicode.feature.vscreen.backend.VScreenBackendType
import com.aicode.feature.vscreen.backend.VScreenCapability

/**
 * 会话状态机持有的不可变快照。
 *
 * 字段对齐报告 §5.1：会话标识与代际、租约、后端类型与能力、顶层应用、任务集合、
 * 帧元信息、错误码与审计入口；悬浮窗外观字段由控制器接口的 resize/move/setExpanded 维护。
 */
data class VScreenSessionRecord(
    val sessionId: String = "",
    val displayId: Int = -1,
    val generation: Long = 0L,
    val state: VScreenSessionState = VScreenSessionState.INACTIVE,
    val lease: VScreenControlLease = VScreenControlLease.NONE,
    val backendType: VScreenBackendType = VScreenBackendType.NONE,
    val capabilities: Set<VScreenCapability> = emptySet(),
    val topPackage: String? = null,
    val topActivity: String? = null,
    val hostedTaskIds: List<Int> = emptyList(),
    val frameVersion: Long = 0L,
    val lastFrameAtMs: Long = 0L,
    val lastActiveAtMs: Long = 0L,
    val rotation: Int = 0,
    val logicalWidth: Int = 0,
    val logicalHeight: Int = 0,
    val frameAvailable: Boolean = false,
    /** 交还控制权后观察快照过期；Agent 必须强制重新读屏，不得沿用旧节点坐标。 */
    val observationStale: Boolean = false,
    val errorCode: VScreenErrorCode? = null,
    val errorDetail: String? = null,
    val expanded: Boolean = false,
    val widthDp: Int = VScreenOverlayAppearance.DEFAULT_PREVIEW_WIDTH_DP,
    val heightDp: Int = VScreenOverlayAppearance.DEFAULT_PREVIEW_HEIGHT_DP,
    val overlayX: Int = -1,
    val overlayY: Int = -1
)
