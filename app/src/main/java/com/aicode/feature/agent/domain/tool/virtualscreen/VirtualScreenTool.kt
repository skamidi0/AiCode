package com.aicode.feature.agent.domain.tool.virtualscreen

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.BoundedOutput
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.root.domain.RootSettingsRepository
import com.aicode.feature.root.domain.RootShell
import com.aicode.feature.virtualscreen.domain.VirtualScreenController
import com.aicode.feature.virtualscreen.domain.VirtualScreenSettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * AI 虚拟屏工具：把应用启动、安装卸载、点击滑动、按键、截图和数据列举路由到独立虚拟屏悬浮窗。
 *
 * 画面/焦点与主屏隔离；系统设置、安装卸载等设备副作用仍然真实发生。特权命令优先走 Shizuku，
 * 其次按设置走 Root。
 */
class VirtualScreenTool @Inject constructor(
    private val controller: VirtualScreenController,
    private val settingsRepository: VirtualScreenSettingsRepository,
    private val shizukuManager: ShizukuManager,
    private val rootSettingsRepository: RootSettingsRepository
) : AgentTool() {
    private companion object {
        const val TAG = "VirtualScreenTool"
        const val DEFAULT_TIMEOUT_SECONDS = 120L
        const val MAX_TIMEOUT_SECONDS = 300L
    }

    override val name = "VirtualScreen"

    override val description =
        "在独立虚拟屏悬浮窗中执行 AI 手机操作：启动应用、安装/卸载 APK、点击、滑动、按键、截图和列举应用数据。" +
            "主屏可继续使用；实际系统副作用（安装、卸载、改设置）仍然真实生效。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS, ToolCapability.EXTERNAL_TOOL)
    override val isAvailable: Boolean get() = settingsRepository.current().enabled

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作：status, start, close, show, hide, minimize, set_size, list_apps, launch_app, install_apk, uninstall_app, tap, swipe, long_press, press_key, home, back, recents, text, screenshot, extract_data",
            required = true,
            enum = listOf(
                "status", "start", "close", "show", "hide", "minimize", "set_size", "list_apps",
                "launch_app", "install_apk", "uninstall_app", "tap", "swipe", "long_press",
                "press_key", "home", "back", "recents", "text", "screenshot", "extract_data"
            )
        ),
        "package" to ToolParameter("package", ParameterType.STRING, "Android 包名", required = false),
        "component" to ToolParameter("component", ParameterType.STRING, "可选：完整 Activity 组件名，如 com.example/.MainActivity", required = false),
        "path" to ToolParameter("path", ParameterType.STRING, "APK 文件本地路径", required = false),
        "x" to ToolParameter("x", ParameterType.INTEGER, "横坐标", required = false),
        "y" to ToolParameter("y", ParameterType.INTEGER, "纵坐标", required = false),
        "x2" to ToolParameter("x2", ParameterType.INTEGER, "滑动终点横坐标", required = false),
        "y2" to ToolParameter("y2", ParameterType.INTEGER, "滑动终点纵坐标", required = false),
        "durationMs" to ToolParameter("durationMs", ParameterType.INTEGER, "滑动时长毫秒", required = false),
        "keyCode" to ToolParameter("keyCode", ParameterType.INTEGER, "Android KeyEvent 数字键码", required = false),
        "text" to ToolParameter("text", ParameterType.STRING, "输入到虚拟屏的文本", required = false),
        "width" to ToolParameter("width", ParameterType.INTEGER, "悬浮窗宽度 dp", required = false),
        "height" to ToolParameter("height", ParameterType.INTEGER, "悬浮窗高度 dp", required = false),
        "channel" to ToolParameter("channel", ParameterType.STRING, "可选：shizuku 或 root；缺省时按设置自动选择", required = false, enum = listOf("shizuku", "root"))
    )

    override fun buildPermissionRequest(callId: String, args: Map<String, JsonElement>, argsPreview: String): PendingToolPermission {
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "virtual screen"
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认虚拟屏操作",
            summary = action,
            details = "AI 将在虚拟屏中执行手机操作；主屏可继续使用，但安装卸载等系统副作用真实生效。\n$argsPreview",
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val settings = settingsRepository.current()
        if (!settings.enabled) return ToolResult.Error("虚拟屏未开启：请先在设置页打开虚拟屏总开关", "VS_DISABLED")

        val action = args.string("action") ?: return ToolResult.Error("缺少必需参数：action")
        val requestedChannel = args.string("channel")
        controller.clearStop()

        return when (action) {
            "status" -> statusResult()
            "start" -> {
                controller.setEnabled(true)
                success("虚拟屏已启动，displayId=${controller.state.displayId}")
            }
            "close" -> {
                controller.releaseDisplay()
                controller.hideOverlay()
                success("虚拟屏已关闭并释放悬浮窗")
            }
            "show" -> { controller.showOverlay(); success("悬浮窗已显示") }
            "hide" -> { controller.hideOverlay(); success("悬浮窗已隐藏") }
            "minimize" -> { controller.setMinimized(true); success("悬浮窗已最小化") }
            "set_size" -> {
                val width = args.int("width") ?: settings.widthDp
                val height = args.int("height") ?: settings.heightDp
                controller.setSize(width, height)
                success("悬浮窗尺寸：${width} × ${height} dp")
            }
            "list_apps" -> runShellAction(action, "列出已安装第三方应用", "pm list packages -3", requestedChannel)
            "launch_app" -> {
                val pkg = args.string("package")
                    ?: return ToolResult.Error("缺少 package 参数")
                val component = args.string("component")
                val displayId = ensureDisplayId()
                val command = if (!component.isNullOrBlank()) {
                    "am start --display $displayId -n ${shellEscape(component)}"
                } else {
                    "am start --display $displayId -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p ${shellEscape(pkg)}"
                }
                runShellAction(action, "启动 $pkg 到虚拟屏", command, requestedChannel)
            }
            "install_apk" -> {
                val path = args.string("path") ?: return ToolResult.Error("缺少 path 参数")
                val displayId = ensureDisplayId()
                runShellAction(action, "安装 APK：$path", "pm install -r --user 0 ${shellEscape(path)}", requestedChannel)
            }
            "uninstall_app" -> {
                val pkg = args.string("package") ?: return ToolResult.Error("缺少 package 参数")
                runShellAction(action, "卸载 $pkg", "pm uninstall --user 0 ${shellEscape(pkg)}", requestedChannel)
            }
            "tap" -> {
                val x = args.int("x") ?: return ToolResult.Error("缺少 x 参数")
                val y = args.int("y") ?: return ToolResult.Error("缺少 y 参数")
                val displayId = ensureDisplayId()
                runShellAction(action, "点击 ($x, $y)", "input -d $displayId tap $x $y", requestedChannel)
            }
            "swipe" -> {
                val x1 = args.int("x") ?: return ToolResult.Error("缺少 x 参数")
                val y1 = args.int("y") ?: return ToolResult.Error("缺少 y 参数")
                val x2 = args.int("x2") ?: return ToolResult.Error("缺少 x2 参数")
                val y2 = args.int("y2") ?: return ToolResult.Error("缺少 y2 参数")
                val duration = args.long("durationMs")?.coerceIn(1L, 10_000L) ?: 300L
                val displayId = ensureDisplayId()
                runShellAction(action, "滑动 ($x1,$y1) → ($x2,$y2)", "input -d $displayId swipe $x1 $y1 $x2 $y2 $duration", requestedChannel)
            }
            "long_press" -> {
                val x = args.int("x") ?: return ToolResult.Error("缺少 x 参数")
                val y = args.int("y") ?: return ToolResult.Error("缺少 y 参数")
                val displayId = ensureDisplayId()
                runShellAction(action, "长按 ($x, $y)", "input -d $displayId swipe $x $y $x $y 600", requestedChannel)
            }
            "press_key" -> {
                val keyCode = args.int("keyCode") ?: return ToolResult.Error("缺少 keyCode 参数")
                val displayId = ensureDisplayId()
                runShellAction(action, "按键 $keyCode", "input -d $displayId keyevent $keyCode", requestedChannel)
            }
            "home" -> {
                val displayId = ensureDisplayId()
                runShellAction(action, "回到虚拟屏主页", "input -d $displayId keyevent KEYCODE_HOME", requestedChannel)
            }
            "back" -> {
                val displayId = ensureDisplayId()
                runShellAction(action, "返回上一页", "input -d $displayId keyevent KEYCODE_BACK", requestedChannel)
            }
            "recents" -> {
                val displayId = ensureDisplayId()
                runShellAction(action, "打开最近任务", "input -d $displayId keyevent KEYCODE_APP_SWITCH", requestedChannel)
            }
            "text" -> {
                val text = args.string("text") ?: return ToolResult.Error("缺少 text 参数")
                val displayId = ensureDisplayId()
                runShellAction(action, "输入文本：$text", "input -d $displayId text ${shellEscape(text)}", requestedChannel)
            }
            "screenshot" -> {
                val snapshot = controller.saveMirrorSnapshot("aicode-vscreen-${System.currentTimeMillis()}.png")
                if (snapshot != null) {
                    controller.reportAction("截图完成", snapshot)
                    success("虚拟屏镜像截图：$snapshot")
                } else {
                    val displayId = ensureDisplayId()
                    val path = "/data/local/tmp/aicode-vscreen-${System.currentTimeMillis()}.png"
                    runShellAction(action, "截取虚拟屏画面", "screencap -p -d $displayId ${shellEscape(path)}", requestedChannel)
                }
            }
            "extract_data" -> {
                val pkg = args.string("package") ?: return ToolResult.Error("缺少 package 参数")
                runShellAction(action, "列举 $pkg 应用数据目录", "ls -R /data/data/${shellEscape(pkg)}", requestedChannel)
            }
            else -> ToolResult.Error("未知 action：$action", "UNKNOWN_ACTION")
        }
    }

    private suspend fun runShellAction(
        action: String,
        label: String,
        command: String,
        requestedChannel: String?
    ): ToolResult {
        if (controller.state.stopRequested) return ToolResult.Error("用户已终止本次 AI 操作", "STOPPED")
        controller.reportAction(label, command)

        val channel = resolveChannel(requestedChannel) ?: return ToolResult.Error(
            "没有可用的执行通道：请在设置页开启 Shizuku 或 Root 通道，并确认对应权限就绪",
            "NO_CHANNEL"
        )

        return try {
            FileLogger.d(TAG, "virtual screen shell: $command")
            val timeoutMs = DEFAULT_TIMEOUT_SECONDS * 1000L
            val rawOutput: String
            val exitCode: Int
            when (channel) {
                is Channel.Shizuku -> {
                    val raw = shizukuManager.runCommand(command, timeoutMs)
                    rawOutput = raw.output
                    exitCode = raw.exitCode
                }
                is Channel.Root -> {
                    val raw = RootShell.run(command, timeoutMs)
                    rawOutput = raw.output
                    exitCode = raw.exitCode
                }
            }
            val output = BoundedOutput().apply { append(rawOutput) }.build()
            controller.reportAction("$label 完成", "exit=$exitCode\n$output")
            if (exitCode != 0) ToolResult.Error("命令退出码 $exitCode：$output", "SHELL_EXIT")
            else success(output)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "virtual screen action failed: $action", e)
            ToolResult.Error("虚拟屏操作失败：${e.message}")
        }
    }

    private suspend fun resolveChannel(requested: String?): Channel? {
        val settings = settingsRepository.current()

        if (requested == "shizuku") {
            return if (shizukuManager.state.value == com.aicode.feature.agent.domain.shizuku.ShizukuState.READY) Channel.Shizuku
            else null
        }
        if (requested == "root") {
            val rootStatus = RootShell.lastKnownStatus() ?: RootShell.detect()
            return if (rootSettingsRepository.current().enabled && rootStatus.ready) Channel.Root else null
        }
        if (settings.shizukuChannel && shizukuManager.state.value == com.aicode.feature.agent.domain.shizuku.ShizukuState.READY) {
            return Channel.Shizuku
        }
        if (settings.rootChannel) {
            val rootStatus = RootShell.lastKnownStatus() ?: RootShell.detect()
            if (rootSettingsRepository.current().enabled && rootStatus.ready) return Channel.Root
        }
        return null
    }

    private fun ensureDisplayId(): Int {
        controller.ensureDisplay()
        return controller.state.displayId
    }

    private fun statusResult(): ToolResult {
        val state = controller.state
        val data: JsonObject = buildJsonObject {
            put("enabled", state.enabled)
            put("displayId", state.displayId)
            put("minimized", state.minimized)
            put("edgeHidden", state.edgeHidden)
            put("lastAction", state.lastAction)
            put("shizukuChannel", state.shizukuChannel)
            put("rootChannel", state.rootChannel)
        }
        return ToolResult.Success(data)
    }

    private fun success(message: String) = ToolResult.Success(JsonPrimitive(message))

    private fun Map<String, JsonElement>.string(key: String) = this[key]?.jsonPrimitive?.contentOrNull

    private fun Map<String, JsonElement>.int(key: String) = this[key]?.jsonPrimitive?.intOrNull

    private fun Map<String, JsonElement>.long(key: String) = this[key]?.jsonPrimitive?.longOrNull

    private fun shellEscape(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"

    private sealed interface Channel {
        data object Shizuku : Channel
        data object Root : Channel
    }
}
