package com.aicode.feature.vscreen.tool

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.vscreen.data.VScreenSettingsRepository
import com.aicode.feature.vscreen.domain.VScreenControlLease
import com.aicode.feature.vscreen.domain.VScreenProtectedPackages
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * Phase 2 虚拟屏（副屏）Agent 控制工具。
 *
 * 职责：封装会话状态读取、应用启动与落点校验、定向输入、租约隔离、接管/交还与停止。
 * 本工具只做结构化参数校验与安全前置判断，不拼接 Shell 命令，也不新增 MCP / CLI / HTTP 入口；
 * 具体会话管理与后端注入由 [VScreenControlGateway] 桥接（后续装配层接 Hilt）。
 *
 * ## 动作 ↔ 权限 ↔ 租约
 * - 只读/状态：status、screenshot、read_nodes、list_apps、wait —— 不受用户租约拦截；
 * - 会话/界面控制：create、release、stop、takeover、handoff_main —— 状态类动作，按契约放行；
 * - 定向输入（用户持有租约时拒绝）：open_app、tap、swipe、long_press、input_text、key_event。
 *
 * ## 接线说明（后续任务，本文件不改 AgentModule / ToolRegistry）
 * 在 `com.aicode.di.AgentModule.provideToolRegistry(...)` 中：
 *  1. 增加构造参数 `vscreenControlTool: VScreenControlTool`；
 *  2. 注册表追加 `register("VScreenControl", vscreenControlTool)`；
 *  3. 由 Hilt module 提供 `VScreenControlGateway` 的实现，桥接到真实会话控制器/后端。
 */
class VScreenControlTool @Inject constructor(
    private val gateway: VScreenControlGateway,
    private val settingsRepository: VScreenSettingsRepository
) : AgentTool() {

    override val name = "VScreenControl"

    override val description =
        "控制设备虚拟副屏：status 查看会话/后端/帧状态；create 创建会话；release 释放 Display；" +
            "list_apps 列出可启动应用；open_app 启动应用到副屏；screenshot 返回最新帧；" +
            "read_nodes 读取副屏节点；tap 点击；swipe 滑动；long_press 长按；input_text 输入文字；" +
            "key_event 全局按键；wait 等待界面稳定；stop 取消当前动作；takeover 请求用户接管；" +
            "handoff_main 将支付/密码/二维码等场景移交主屏。定向输入与启动应用在用户接管期间不可用。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXTERNAL_TOOL, ToolCapability.USER_INTERACTION)

    override val isAvailable: Boolean
        get() = settingsRepository.snapshot.enabled

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作类型：status / create / release / list_apps / open_app / screenshot / " +
                "read_nodes / tap / swipe / long_press / input_text / key_event / wait / stop / " +
                "takeover / handoff_main",
            required = true,
            enum = ACTIONS
        ),
        "width" to ToolParameter("width", ParameterType.INTEGER, "create：副屏逻辑宽度 px，可选", required = false),
        "height" to ToolParameter("height", ParameterType.INTEGER, "create：副屏逻辑高度 px，可选", required = false),
        "density" to ToolParameter("density", ParameterType.INTEGER, "create：副屏密度 dpi，可选", required = false),
        "rotation" to ToolParameter("rotation", ParameterType.INTEGER, "create：副屏旋转角度 0/90/180/270，可选", required = false),
        "third_party_only" to ToolParameter("third_party_only", ParameterType.BOOLEAN, "list_apps 是否只列第三方应用，默认 true", required = false),
        "package_name" to ToolParameter("package_name", ParameterType.STRING, "open_app 的应用包名", required = false),
        "uri" to ToolParameter("uri", ParameterType.STRING, "open_app 可选数据 URI（VIEW intent）", required = false),
        "x" to ToolParameter("x", ParameterType.INTEGER, "tap/long_press 起点 x；swipe 起点 x，基于副屏逻辑坐标", required = false),
        "y" to ToolParameter("y", ParameterType.INTEGER, "tap/long_press 起点 y；swipe 起点 y", required = false),
        "x2" to ToolParameter("x2", ParameterType.INTEGER, "swipe 终点 x", required = false),
        "y2" to ToolParameter("y2", ParameterType.INTEGER, "swipe 终点 y", required = false),
        "duration" to ToolParameter("duration", ParameterType.INTEGER, "swipe/long_press 时长毫秒；wait 等待毫秒", required = false),
        "text" to ToolParameter("text", ParameterType.STRING, "input_text 文本", required = false),
        "replace" to ToolParameter("replace", ParameterType.BOOLEAN, "input_text 是否清空既有内容，默认 false", required = false),
        "keycode" to ToolParameter("keycode", ParameterType.STRING, "key_event：BACK / HOME / RECENT / ENTER / 自定义 keycode", required = false),
        "reason" to ToolParameter("reason", ParameterType.STRING, "handoff_main 移交主屏的原因", required = false)
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "未知操作"
        val summary = when (action) {
            ACTION_STATUS -> "查看虚拟屏会话状态"
            ACTION_CREATE -> "创建虚拟屏会话"
            ACTION_RELEASE -> "释放虚拟屏 Display"
            ACTION_LIST_APPS -> "列出副屏可启动应用"
            ACTION_OPEN_APP -> "打开应用：${args["package_name"]?.jsonPrimitive?.contentOrNull ?: "未指定"}"
            ACTION_SCREENSHOT -> "截取副屏最新帧"
            ACTION_READ_NODES -> "读取副屏界面节点"
            ACTION_TAP -> "副屏点击：(${args["x"]?.jsonPrimitive?.intOrNull ?: "?"}, ${args["y"]?.jsonPrimitive?.intOrNull ?: "?"})"
            ACTION_SWIPE -> "副屏滑动：(${args["x"]?.jsonPrimitive?.intOrNull ?: "?"}, ${args["y"]?.jsonPrimitive?.intOrNull ?: "?"}) → (${args["x2"]?.jsonPrimitive?.intOrNull ?: "?"}, ${args["y2"]?.jsonPrimitive?.intOrNull ?: "?"})"
            ACTION_LONG_PRESS -> "副屏长按：(${args["x"]?.jsonPrimitive?.intOrNull ?: "?"}, ${args["y"]?.jsonPrimitive?.intOrNull ?: "?"})"
            ACTION_INPUT_TEXT -> "副屏输入文字：${args["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: "未指定"}"
            ACTION_KEY_EVENT -> "副屏按键：${args["keycode"]?.jsonPrimitive?.contentOrNull ?: "未指定"}"
            ACTION_WAIT -> "等待界面稳定：${args["duration"]?.jsonPrimitive?.intOrNull ?: "默认"}ms"
            ACTION_STOP -> "取消当前虚拟屏 Agent 动作"
            ACTION_TAKEOVER -> "请求用户接管副屏操作"
            ACTION_HANDOFF_MAIN -> "移交主屏：${args["reason"]?.jsonPrimitive?.contentOrNull ?: "未指定原因"}"
            else -> action
        }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认控制虚拟屏",
            summary = summary,
            details = "虚拟屏定向操作属于高风险动作，每次写操作都需要手动确认。\n$summary",
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：action", code = CODE_PARAM_MISSING)

        return try {
            when (action) {
                ACTION_STATUS -> handleStatus()
                ACTION_CREATE -> handleCreate(args)
                ACTION_RELEASE -> handleRelease()
                ACTION_LIST_APPS -> handleListApps(args)
                ACTION_OPEN_APP -> handleOpenApp(args)
                ACTION_SCREENSHOT -> handleScreenshot()
                ACTION_READ_NODES -> handleReadNodes()
                ACTION_TAP -> handleTap(args)
                ACTION_SWIPE -> handleSwipe(args)
                ACTION_LONG_PRESS -> handleLongPress(args)
                ACTION_INPUT_TEXT -> handleInputText(args)
                ACTION_KEY_EVENT -> handleKeyEvent(args)
                ACTION_WAIT -> handleWait(args)
                ACTION_STOP -> handleStop()
                ACTION_TAKEOVER -> handleTakeover()
                ACTION_HANDOFF_MAIN -> handleHandoffMain(args)
                else -> ToolResult.Error("未知操作：$action", code = CODE_UNKNOWN_ACTION)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "VScreenControl $action 失败", e)
            ToolResult.Error("执行虚拟屏控制操作失败：${e.message}", code = CODE_INTERNAL_ERROR)
        }
    }

    // ── 前置校验 ──────────────────────────────────────────────────────────────

    /**
     * 读取会话快照并做通用前置校验。
     * @param requiresSession 动作是否必须建立在已运行会话之上（输入/读取/启动类为 true）。
     * @return 成功返回快照；失败已构造为 [ToolResult.Error]。
     */
    private suspend fun resolveSnapshot(requiresSession: Boolean): Pair<VScreenSessionSnapshot?, ToolResult?> {
        val snap = gateway.snapshot()
        if (!settingsRepository.snapshot.enabled) {
            return null to ToolResult.Error("虚拟屏功能未开启，请先在设置中打开虚拟屏开关", code = CODE_CAPABILITY_UNAVAILABLE)
        }
        if (!snap.backendReady) {
            val reason = if (!snap.backendAvailable) {
                "后端未就绪：Root/Shizuku 授权或总开关未满足（详见 status 的 backendDiagnostics）"
            } else {
                "虚拟屏会话尚未运行，无法执行该操作"
            }
            return null to ToolResult.Error(reason, code = CODE_SESSION_NOT_READY)
        }
        if (snap.staleGeneration) {
            return null to ToolResult.Error("当前会话快照已过期（会话代际已变更），请先 status 重新读取", code = CODE_GENERATION_STALE)
        }
        if (requiresSession && snap.sessionState != com.aicode.feature.vscreen.domain.VScreenSessionState.RUNNING &&
            snap.sessionState != com.aicode.feature.vscreen.domain.VScreenSessionState.TAKEOVER
        ) {
            return null to ToolResult.Error("虚拟屏会话未处于运行状态（当前：${snap.sessionState}）", code = CODE_SESSION_NOT_READY)
        }
        return snap to null
    }

    /** 用户持有租约时，Agent 的定向输入动作不得下发。 */
    private fun leaseBlocked(snap: VScreenSessionSnapshot): ToolResult? {
        return if (snap.lease == VScreenControlLease.USER) {
            ToolResult.Error("副屏输入控制权由用户持有（接管中），Agent 输入动作已暂停；请等待用户交还", code = CODE_LEASE_HELD_BY_USER)
        } else {
            null
        }
    }

    /** 坐标必须落在副屏逻辑尺寸内；尺寸未建立或坐标越界返回对应错误。 */
    private fun checkCoordinate(snap: VScreenSessionSnapshot, x: Int, y: Int, label: String): ToolResult? {
        if (snap.logicalWidth <= 0 || snap.logicalHeight <= 0) {
            return ToolResult.Error("副屏逻辑尺寸尚未建立，无法判断 $label 坐标", code = CODE_SESSION_NOT_READY)
        }
        if (x < 0 || y < 0 || x >= snap.logicalWidth || y >= snap.logicalHeight) {
            return ToolResult.Error(
                "$label 坐标 ($x, $y) 超出副屏逻辑尺寸 ${snap.logicalWidth}×${snap.logicalHeight}",
                code = CODE_COORDINATE_OUT_OF_RANGE
            )
        }
        return null
    }

    private fun gatewayToToolResult(result: GatewayResult): ToolResult = when (result) {
        is GatewayResult.Success -> ToolResult.Success(result.data)
        is GatewayResult.Error -> ToolResult.Error(result.message, code = result.code)
        is GatewayResult.AppList -> ToolResult.Success(appListJson(result))
        is GatewayResult.Launch -> ToolResult.Success(launchJson(result))
        is GatewayResult.NodeList -> ToolResult.Success(nodeListJson(result))
    }

    // ── 动作实现 ──────────────────────────────────────────────────────────────

    private suspend fun handleStatus(): ToolResult {
        val snap = gateway.snapshot()
        val data = buildJsonObject {
            put("enabled", settingsRepository.snapshot.enabled)
            put("backendReady", snap.backendReady)
            put("backendAvailable", snap.backendAvailable)
            put("sessionState", snap.sessionState.name)
            put("lease", snap.lease.name)
            put("generation", snap.generation)
            put("staleGeneration", snap.staleGeneration)
            put("logicalWidth", snap.logicalWidth)
            put("logicalHeight", snap.logicalHeight)
            put("frameAvailable", snap.frameAvailable)
            if (snap.backendDiagnostics.isNotEmpty()) {
                put("backendDiagnostics", buildJsonObject {
                    snap.backendDiagnostics.forEach { (key, value) -> put(key, value) }
                })
            }
            snap.topPackage?.let { put("topPackage", it) }
        }
        return ToolResult.Success(data)
    }

    private suspend fun handleCreate(args: Map<String, JsonElement>): ToolResult {
        val width = args["width"]?.jsonPrimitive?.intOrNull ?: DEFAULT_DISPLAY_WIDTH
        val height = args["height"]?.jsonPrimitive?.intOrNull ?: DEFAULT_DISPLAY_HEIGHT
        val density = args["density"]?.jsonPrimitive?.intOrNull ?: DEFAULT_DISPLAY_DENSITY
        val rotation = args["rotation"]?.jsonPrimitive?.intOrNull ?: 0
        if (width <= 0 || height <= 0) {
            return ToolResult.Error("create 的 width/height 必须为正数", code = CODE_PARAM_INVALID)
        }
        if (rotation !in ALLOWED_ROTATIONS) {
            return ToolResult.Error("rotation 必须为 0/90/180/270", code = CODE_PARAM_INVALID)
        }
        val result = gateway.createSession(width, height, density, rotation)
        return gatewayToToolResult(result)
    }

    private suspend fun handleRelease(): ToolResult {
        val result = gateway.releaseSession()
        return gatewayToToolResult(result)
    }

    private suspend fun handleStop(): ToolResult {
        val result = gateway.stopSession()
        return gatewayToToolResult(result)
    }

    private suspend fun handleListApps(args: Map<String, JsonElement>): ToolResult {
        val thirdParty = args["third_party_only"]?.jsonPrimitive?.booleanOrNull ?: true
        val result = gateway.listApps(thirdParty)
        return gatewayToToolResult(result)
    }

    private suspend fun handleOpenApp(args: Map<String, JsonElement>): ToolResult {
        val (snap, snapError) = resolveSnapshot(requiresSession = true)
        if (snapError != null) return snapError
        val pkg = args["package_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return ToolResult.Error("缺少必需参数：package_name", code = CODE_PARAM_MISSING)
        if (!PACKAGE_NAME_REGEX.matches(pkg)) {
            return ToolResult.Error("非法包名：$pkg", code = CODE_PARAM_INVALID)
        }
        if (VScreenProtectedPackages.isProtected(pkg) || settingsRepository.isPackageDenied(pkg)) {
            return ToolResult.Error("目标应用受保护或在禁止操作名单内：$pkg", code = CODE_PACKAGE_DENIED)
        }
        val leaseBlocked = leaseBlocked(snap!!)
        if (leaseBlocked != null) return leaseBlocked

        val uri = args["uri"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val result = gateway.openApp(pkg, uri)
        return gatewayToToolResult(result)
    }

    private suspend fun handleScreenshot(): ToolResult {
        val snapError = resolveSnapshot(requiresSession = true).second
        if (snapError != null) return snapError
        val frame = gateway.latestFrame()
            ?: return ToolResult.Error("副屏当前没有可用帧（画面尚未渲染或帧捕获未就绪）", code = CODE_CAPABILITY_UNAVAILABLE)

        val data = buildJsonObject {
            put("width", frame.width)
            put("height", frame.height)
            put("rotation", frame.rotation)
            put("frameVersion", frame.frameVersion)
            put("capturedAtMs", frame.capturedAtMs)
        }
        val images: List<AgentImage> = listOfNotNull(frame.image)
        return ToolResult.Success(data, images = images)
    }

    private suspend fun handleReadNodes(): ToolResult {
        val snapError = resolveSnapshot(requiresSession = true).second
        if (snapError != null) return snapError
        val result = gateway.readNodes()
        return gatewayToToolResult(result)
    }

    private suspend fun handleTap(args: Map<String, JsonElement>): ToolResult {
        val (snap, snapError) = resolveSnapshot(requiresSession = true)
        if (snapError != null) return snapError!!
        val leaseBlocked = leaseBlocked(snap!!)
        if (leaseBlocked != null) return leaseBlocked

        val x = args["x"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少必需参数：x", code = CODE_PARAM_MISSING)
        val y = args["y"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少必需参数：y", code = CODE_PARAM_MISSING)
        checkCoordinate(snap, x, y, "tap")?.let { return it }

        return gatewayToToolResult(gateway.tap(x, y))
    }

    private suspend fun handleSwipe(args: Map<String, JsonElement>): ToolResult {
        val (snap, snapError) = resolveSnapshot(requiresSession = true)
        if (snapError != null) return snapError!!
        val leaseBlocked = leaseBlocked(snap!!)
        if (leaseBlocked != null) return leaseBlocked

        val x1 = args["x"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少必需参数：x", code = CODE_PARAM_MISSING)
        val y1 = args["y"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少必需参数：y", code = CODE_PARAM_MISSING)
        val x2 = args["x2"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少必需参数：x2", code = CODE_PARAM_MISSING)
        val y2 = args["y2"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少必需参数：y2", code = CODE_PARAM_MISSING)
        checkCoordinate(snap, x1, y1, "swipe 起点")?.let { return it }
        checkCoordinate(snap, x2, y2, "swipe 终点")?.let { return it }
        val duration = args["duration"]?.jsonPrimitive?.intOrNull ?: DEFAULT_SWIPE_MS
        if (duration <= 0) return ToolResult.Error("duration 必须为正数毫秒", code = CODE_PARAM_INVALID)

        return gatewayToToolResult(gateway.swipe(x1, y1, x2, y2, duration))
    }

    private suspend fun handleLongPress(args: Map<String, JsonElement>): ToolResult {
        val (snap, snapError) = resolveSnapshot(requiresSession = true)
        if (snapError != null) return snapError!!
        val leaseBlocked = leaseBlocked(snap!!)
        if (leaseBlocked != null) return leaseBlocked

        val x = args["x"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少必需参数：x", code = CODE_PARAM_MISSING)
        val y = args["y"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少必需参数：y", code = CODE_PARAM_MISSING)
        checkCoordinate(snap, x, y, "long_press")?.let { return it }
        val duration = args["duration"]?.jsonPrimitive?.intOrNull ?: DEFAULT_LONG_PRESS_MS
        if (duration <= 0) return ToolResult.Error("duration 必须为正数毫秒", code = CODE_PARAM_INVALID)

        return gatewayToToolResult(gateway.longPress(x, y, duration))
    }

    private suspend fun handleInputText(args: Map<String, JsonElement>): ToolResult {
        val (snap, snapError) = resolveSnapshot(requiresSession = true)
        if (snapError != null) return snapError!!
        val leaseBlocked = leaseBlocked(snap!!)
        if (leaseBlocked != null) return leaseBlocked

        val text = args["text"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：text", code = CODE_PARAM_MISSING)
        if (text.isEmpty()) return ToolResult.Error("text 不能为空", code = CODE_PARAM_INVALID)
        val replace = args["replace"]?.jsonPrimitive?.booleanOrNull ?: false

        return gatewayToToolResult(gateway.inputText(text, replace))
    }

    private suspend fun handleKeyEvent(args: Map<String, JsonElement>): ToolResult {
        val (snap, snapError) = resolveSnapshot(requiresSession = true)
        if (snapError != null) return snapError!!
        val leaseBlocked = leaseBlocked(snap!!)
        if (leaseBlocked != null) return leaseBlocked

        val keycode = args["keycode"]?.jsonPrimitive?.contentOrNull?.uppercase()
            ?: return ToolResult.Error("缺少必需参数：keycode", code = CODE_PARAM_MISSING)
        if (!KEYCODES.contains(keycode) && keycode.toIntOrNull() == null) {
            return ToolResult.Error("不支持的按键：$keycode", code = CODE_PARAM_INVALID)
        }
        return gatewayToToolResult(gateway.keyEvent(keycode))
    }

    private suspend fun handleWait(args: Map<String, JsonElement>): ToolResult {
        val ms = args["duration"]?.jsonPrimitive?.intOrNull ?: DEFAULT_WAIT_MS
        if (ms < 0) return ToolResult.Error("等待时长不能为负数", code = CODE_PARAM_INVALID)
        val capped = ms.coerceAtMost(MAX_WAIT_MS)
        if (capped > 0) delay(capped.toLong())
        return ToolResult.Success(
            buildJsonObject {
                put("waitedMs", capped)
                if (ms > MAX_WAIT_MS) put("truncated", true)
            }
        )
    }

    private suspend fun handleTakeover(): ToolResult {
        return gatewayToToolResult(gateway.takeover())
    }

    private suspend fun handleHandoffMain(args: Map<String, JsonElement>): ToolResult {
        val reason = args["reason"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
            ?: return ToolResult.Error("缺少必需参数：reason", code = CODE_PARAM_MISSING)
        return gatewayToToolResult(gateway.handoffMain(reason))
    }

    // ── 结构化载荷 ────────────────────────────────────────────────────────────

    private fun appListJson(result: GatewayResult.AppList): JsonElement = buildJsonObject {
        put("count", result.apps.size)
        put("apps", buildJsonArray {
            result.apps.forEach { entry ->
                add(buildJsonObject {
                    put("packageName", entry.packageName)
                    put("label", entry.label)
                    put("thirdParty", entry.thirdParty)
                    put("denied", entry.denied)
                    put("protected", entry.protected)
                })
            }
        })
    }

    private fun launchJson(result: GatewayResult.Launch): JsonElement = buildJsonObject {
        put("packageName", result.packageName)
        put("launchedOnSecondary", result.launchedOnSecondary)
        result.topActivity?.let { put("topActivity", it) }
    }

    private fun nodeListJson(result: GatewayResult.NodeList): JsonElement = buildJsonObject {
        put("count", result.nodes.size)
        put("nodes", buildJsonArray {
            result.nodes.forEach { node ->
                add(buildJsonObject {
                    put("nodeId", node.nodeId)
                    put("role", node.role)
                    put("label", node.label)
                    node.bounds?.let { bounds ->
                        put("bounds", JsonArray(bounds.map { JsonPrimitive(it) }))
                    }
                })
            }
        })
    }

    private companion object {
        const val TAG = "VScreenControlTool"

        const val ACTION_STATUS = "status"
        const val ACTION_CREATE = "create"
        const val ACTION_RELEASE = "release"
        const val ACTION_LIST_APPS = "list_apps"
        const val ACTION_OPEN_APP = "open_app"
        const val ACTION_SCREENSHOT = "screenshot"
        const val ACTION_READ_NODES = "read_nodes"
        const val ACTION_TAP = "tap"
        const val ACTION_SWIPE = "swipe"
        const val ACTION_LONG_PRESS = "long_press"
        const val ACTION_INPUT_TEXT = "input_text"
        const val ACTION_KEY_EVENT = "key_event"
        const val ACTION_WAIT = "wait"
        const val ACTION_STOP = "stop"
        const val ACTION_TAKEOVER = "takeover"
        const val ACTION_HANDOFF_MAIN = "handoff_main"

        val ACTIONS = listOf(
            ACTION_STATUS, ACTION_CREATE, ACTION_RELEASE, ACTION_LIST_APPS, ACTION_OPEN_APP,
            ACTION_SCREENSHOT, ACTION_READ_NODES, ACTION_TAP, ACTION_SWIPE, ACTION_LONG_PRESS,
            ACTION_INPUT_TEXT, ACTION_KEY_EVENT, ACTION_WAIT, ACTION_STOP, ACTION_TAKEOVER, ACTION_HANDOFF_MAIN
        )

        // 稳定错误标识（与集成报告 §5.2 / §5.3 / §8.1 对齐；后端可复用同一组 code）。
        const val CODE_UNSUPPORTED_RESIZE = "UNSUPPORTED_RESIZE"
        const val CODE_LAUNCHED_ON_MAIN_DISPLAY = "LAUNCHED_ON_MAIN_DISPLAY"
        const val CODE_DISPLAY_REJECTED = "DISPLAY_REJECTED"
        const val CODE_SESSION_NOT_READY = "SESSION_NOT_READY"
        const val CODE_LEASE_HELD_BY_USER = "LEASE_HELD_BY_USER"
        const val CODE_GENERATION_STALE = "GENERATION_STALE"
        const val CODE_PACKAGE_DENIED = "PACKAGE_DENIED"
        const val CODE_COORDINATE_OUT_OF_RANGE = "COORDINATE_OUT_OF_RANGE"
        const val CODE_CAPABILITY_UNAVAILABLE = "CAPABILITY_UNAVAILABLE"

        // 工具层参数/分发类错误码（报告未定义，保持稳定且不与后端码冲突）。
        const val CODE_PARAM_MISSING = "PARAMETER_MISSING"
        const val CODE_PARAM_INVALID = "PARAMETER_INVALID"
        const val CODE_UNKNOWN_ACTION = "UNKNOWN_ACTION"
        const val CODE_INTERNAL_ERROR = "VSCREEN_INTERNAL_ERROR"

        val ALLOWED_ROTATIONS = listOf(0, 90, 180, 270)
        val KEYCODES = setOf("BACK", "HOME", "RECENT", "ENTER", "MENU", "NOTIFICATIONS", "QUICK_SETTINGS")
        val PACKAGE_NAME_REGEX = Regex("[a-zA-Z0-9._]+")

        const val DEFAULT_DISPLAY_WIDTH = 1080
        const val DEFAULT_DISPLAY_HEIGHT = 1920
        const val DEFAULT_DISPLAY_DENSITY = 320
        const val DEFAULT_SWIPE_MS = 300
        const val DEFAULT_LONG_PRESS_MS = 500
        const val DEFAULT_WAIT_MS = 300
        const val MAX_WAIT_MS = 5_000
    }
}
