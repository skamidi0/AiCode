package com.aicode.feature.vscreen.domain

import kotlinx.coroutines.flow.StateFlow

/**
 * 虚拟屏会话与悬浮窗的对外控制契约。
 *
 * 悬浮窗必须保留参考项目已验证的交互：用户可接管 Agent 操作、可随时停止任务、可展开/收起、
 * 可调整预览尺寸、可拖动并记忆位置。具体服务实现会在后端会话管理器接入后实现本接口。
 */
interface VScreenSessionController {
    val sessionState: StateFlow<VScreenSessionState>
    val overlayState: StateFlow<VScreenOverlayState>

    /** 按当前后端偏好创建虚拟显示并启动 Agent 会话。 */
    fun start()

    /** 停止当前会话、释放虚拟显示并移除预览悬浮窗。 */
    fun stop()

    /** 把副屏输入控制权交给用户；Agent 输入暂停，用户可直接操作预览画面。 */
    fun takeover()

    /** 用户交还控制权，Agent 恢复操作。 */
    fun releaseTakeover()

    /** 展开预览面板或收起为悬浮球。 */
    fun setExpanded(expanded: Boolean)

    /** 双指捏合、拖动角点或边缘调整预览悬浮窗尺寸；范围由 [VScreenOverlayAppearance] 约束。 */
    fun resize(widthDp: Int, heightDp: Int)

    /** 拖动悬浮窗并记忆位置；坐标必须钳制在刘海/状态栏以下和屏幕左右边界内。 */
    fun move(x: Int, y: Int)
}

/** 虚拟屏预览悬浮窗的实时 UI 状态。 */
data class VScreenOverlayState(
    val visible: Boolean = false,
    val expanded: Boolean = false,
    val widthDp: Int = VScreenOverlayAppearance.DEFAULT_PREVIEW_WIDTH_DP,
    val heightDp: Int = VScreenOverlayAppearance.DEFAULT_PREVIEW_HEIGHT_DP,
    val opacity: Float = VScreenOverlayAppearance.DEFAULT_OPACITY,
    val overlayX: Int = -1,
    val overlayY: Int = -1,
    val lease: VScreenControlLease = VScreenControlLease.NONE,
    val sessionState: VScreenSessionState = VScreenSessionState.INACTIVE,
    val frameAvailable: Boolean = false,
    val canTakeover: Boolean = false,
    val canStop: Boolean = false,
    val canResize: Boolean = true
) {
    val canReleaseTakeover: Boolean
        get() = lease == VScreenControlLease.USER
}
