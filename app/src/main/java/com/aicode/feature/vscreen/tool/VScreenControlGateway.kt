package com.aicode.feature.vscreen.tool

import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.vscreen.domain.VScreenControlLease
import com.aicode.feature.vscreen.domain.VScreenSessionState

/**
 * Phase 2 控制工具访问虚拟屏会话/后端的窄接口。
 *
 * 会话管理与后端骨架由并行任务在 `feature.vscreen.domain` / `feature.vscreen.backend` 产出。
 * 本工具只依赖本接口（构造注入），不反向修改 domain/backend 文件；后续装配层
 * （Hilt module）负责把真实会话管理器 / [com.aicode.feature.vscreen.domain.VScreenSessionController]
 * 桥接到本接口。
 *
 * 约定：
 * - 所有方法都是 suspend，阻塞后端调用统一在后端线程池内完成；
 * - 工具层只做参数校验、租约/代际校验、坐标边界与黑白名单判断；后端不重复这些规则；
 * - 后端返回的业务错误用 [GatewayResult] 携带稳定错误码；参数类错误由工具层直接构造，不走本接口。
 */
interface VScreenControlGateway {

    /**
     * 非挂起的可用性标志，供 [com.aicode.feature.agent.domain.tool.AgentTool.isAvailable]
     * 在每次组装提示词时实时读取。true = 后端已绑定、服务可接受调用；false = 未就绪。
     * 实现应从会话控制器/后端状态流派生，不得阻塞或做 IO。
     */
    val ready: Boolean

    /**
     * 当前会话的只读快照。工具在每次动作前读取一次，据此判断：
     * 开关/后端是否就绪、会话代际是否过期、当前租约归属、副屏逻辑尺寸与最新帧信息。
     * 快照必须是不可变数据，调用方持有期间不会被后端原地改写。
     */
    suspend fun snapshot(): VScreenSessionSnapshot

    /** 创建或恢复虚拟屏会话（对应动作 `create`）。后端返回失败时用 [GatewayResult.Error]。 */
    suspend fun createSession(width: Int, height: Int, density: Int, rotation: Int): GatewayResult

    /** 停止进行中的动作并释放 Display（对应动作 `release`）。 */
    suspend fun releaseSession(): GatewayResult

    /** 取消当前 Agent 进行中的动作（不必然销毁 Display）；对应动作 `stop`。 */
    suspend fun stopSession(): GatewayResult

    /** 列出可在副屏启动的应用及白/黑名单状态（对应动作 `list_apps`）；失败返回 [GatewayResult.Error]。 */
    suspend fun listApps(thirdPartyOnly: Boolean): GatewayResult

    /**
     * 启动应用到副屏并校验落点（对应动作 `open_app`）；成功返回 [GatewayResult.Launch]，
     * 落点校验失败或被拒绝时返回 [GatewayResult.Error]。
     * @param uri 可选：携带 VIEW intent 的数据 URI；为 null 时走默认启动入口。
     */
    suspend fun openApp(packageName: String, uri: String?): GatewayResult

    /** 读取副屏无障碍节点；节点不可用时返回 [GatewayResult.Error]，错误码为 CAPABILITY_UNAVAILABLE。 */
    suspend fun readNodes(): GatewayResult

    /** 定向单点触摸。坐标已经过工具层边界校验与后端坐标映射。 */
    suspend fun tap(x: Int, y: Int): GatewayResult

    /** 定向滑动/拖拽。 */
    suspend fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): GatewayResult

    /** 定向长按。 */
    suspend fun longPress(x: Int, y: Int, durationMs: Int): GatewayResult

    /** 聚焦节点写入文本；[replace] 为 true 时清空既有内容。 */
    suspend fun inputText(text: String, replace: Boolean): GatewayResult

    /** 全局按键（BACK / HOME / RECENT / ENTER / 自定义 keycode）。 */
    suspend fun keyEvent(keycode: String): GatewayResult

    /** 最新一帧信息；后端无帧时返回 null（工具层据此返回能力错误，而非空图片）。 */
    suspend fun latestFrame(): VScreenFrameInfo?

    /** 请求用户接管（Agent 输入暂停）。 */
    suspend fun takeover(): GatewayResult

    /** 用户交还控制权，Agent 恢复操作。 */
    suspend fun handoffMain(reason: String): GatewayResult
}

/** 会话快照：工具层校验所需的最小状态集合。 */
data class VScreenSessionSnapshot(
    /** 功能开关（镜像自 `VScreenSettings.enabled`）；false 时工具不可用。 */
    val enabled: Boolean,
    /** 后端是否已绑定并可接受调用；false 时返回 SESSION_NOT_READY。 */
    val backendReady: Boolean,
    /** 会话生命周期状态。 */
    val sessionState: VScreenSessionState,
    /** 当前输入租约归属。 */
    val lease: VScreenControlLease,
    /**
     * 会话代际号。每次新建会话自增；工具动作携带/比对快照代际，后端发现旧代际请求即判过期。
     * 会话未建立时为 0。
     */
    val generation: Long,
    /** 副屏逻辑宽度（px，输入坐标系）；未建立会话时为 0。 */
    val logicalWidth: Int,
    /** 副屏逻辑高度（px，输入坐标系）；未建立会话时为 0。 */
    val logicalHeight: Int,
    /** 最新帧是否可用；仅用于状态返回，截图内容走 [VScreenControlGateway.latestFrame]。 */
    val frameAvailable: Boolean,
    /**
     * 后端标记本快照对应的观察代际已经过期（会话被重建/切换/释放）。true 时工具拒绝
     * 后续动作并返回 GENERATION_STALE；由实现层比对观察代际与当前会话代际得出。
     */
    val staleGeneration: Boolean = false,
    /** 当前顶层包名（可空）。 */
    val topPackage: String? = null,
    /** 后端探测是否可用（与会话是否已运行分开上报，便于区分授权缺失与会话未建立）。 */
    val backendAvailable: Boolean = false,
    /** 后端诊断键值（开关、suReady、shellReady、标志请求等），供状态展示与真机排查。 */
    val backendDiagnostics: Map<String, String> = emptyMap()
)

/** 最新帧元信息；图片本体由后端封装为 [AgentImage]。 */
data class VScreenFrameInfo(
    val width: Int,
    val height: Int,
    val rotation: Int,
    /** 帧序号，每次新帧自增；工具在结果中原样回传给模型，便于其判断快照新旧。 */
    val frameVersion: Long,
    /** 帧采集时间戳（SystemClock.elapsedRealtime 或后端单调时钟，毫秒）。 */
    val capturedAtMs: Long,
    val image: AgentImage?
)

/**
 * 后端业务结果。成功路径携带结构化 [data]；失败路径携带稳定错误标识 [code] 与人类可读 [message]。
 * 结构化载荷使用 JSON 元素，避免在接口层依赖具体序列化模型。
 */
sealed class GatewayResult {

    data class Success(val data: kotlinx.serialization.json.JsonElement) : GatewayResult()

    data class Error(val message: String, val code: String) : GatewayResult()

    /** 应用目录项。 */
    data class AppEntry(
        val packageName: String,
        val label: String,
        val thirdParty: Boolean,
        /** true = 在禁止操作名单；true 且 [protected] = true 表示受保护包。 */
        val denied: Boolean,
        val protected: Boolean
    )

    /** `list_apps` 结果。 */
    data class AppList(val apps: List<AppEntry>) : GatewayResult()

    /** `open_app` 落点校验结果。 */
    data class Launch(
        val packageName: String,
        val launchedOnSecondary: Boolean,
        val topActivity: String?
    ) : GatewayResult()

    /** `read_nodes` 节点项。 */
    data class NodeEntry(
        val nodeId: String,
        val role: String,
        val label: String,
        val bounds: IntArray?
    )

    /** `read_nodes` 结果。 */
    data class NodeList(val nodes: List<NodeEntry>) : GatewayResult()
}
