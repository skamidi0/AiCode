package com.aicode.feature.agent.domain.tool.phone

import android.content.Context
import android.content.pm.ApplicationInfo
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.phonecontrol.data.PhoneControlSettings
import com.aicode.feature.phonecontrol.data.PhoneControlSettingsRepository
import com.aicode.feature.phonecontrol.domain.PhoneAccessibilityService
import com.aicode.feature.phonecontrol.domain.PhoneControlStatus
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * 通过无障碍服务读取当前屏幕并模拟点击、滑动、输入。
 * 工具 schema 只在手机控制开关开启且无障碍服务已绑定时进入可用清单。
 */
class PhoneControlTool @Inject constructor(
    @ApplicationContext private val context: Context,
    private val status: PhoneControlStatus,
    private val settingsRepository: PhoneControlSettingsRepository
) : AgentTool() {

    override val name = "PhoneControl"
    override val description =
        "通过无障碍服务控制宿主手机：read_screen 读取可交互元素；click_element 按元素 id 点击；" +
            "click_text 按文本或描述点击；open_app 打开应用；tap 点击坐标；swipe 滑动；long_press 长按；" +
            "input_text 输入文字；key_event 执行返回/Home/最近任务等全局按键；list_apps 列出应用。" +
            "所有点击、滑动、输入和打开应用都需要用户逐次确认。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val isAvailable: Boolean
        get() = settingsRepository.snapshot.phoneControlEnabled && PhoneAccessibilityService.isRunning

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作类型：open_app / read_screen / click_element / click_text / tap / swipe / long_press / input_text / key_event / list_apps",
            required = true,
            enum = listOf(
                ACTION_OPEN_APP, ACTION_READ_SCREEN, ACTION_CLICK_ELEMENT, ACTION_CLICK_TEXT,
                ACTION_TAP, ACTION_SWIPE, ACTION_LONG_PRESS, ACTION_INPUT_TEXT, ACTION_KEY_EVENT, ACTION_LIST_APPS
            )
        ),
        "element_id" to ToolParameter(name = "element_id", type = ParameterType.INTEGER, description = "click_element 的元素 id", required = false),
        "package_name" to ToolParameter(name = "package_name", type = ParameterType.STRING, description = "open_app 的应用包名", required = false),
        "x" to ToolParameter(name = "x", type = ParameterType.INTEGER, description = "tap/long_press 起点 x；swipe 起点 x", required = false),
        "y" to ToolParameter(name = "y", type = ParameterType.INTEGER, description = "tap/long_press 起点 y；swipe 起点 y", required = false),
        "x2" to ToolParameter(name = "x2", type = ParameterType.INTEGER, description = "swipe 终点 x", required = false),
        "y2" to ToolParameter(name = "y2", type = ParameterType.INTEGER, description = "swipe 终点 y", required = false),
        "duration" to ToolParameter(name = "duration", type = ParameterType.INTEGER, description = "swipe 时长毫秒，默认 300", required = false),
        "text" to ToolParameter(name = "text", type = ParameterType.STRING, description = "input_text 文本，或 click_text 可见文本", required = false),
        "content_description" to ToolParameter(name = "content_description", type = ParameterType.STRING, description = "click_text 的控件描述", required = false),
        "keycode" to ToolParameter(name = "keycode", type = ParameterType.STRING, description = "BACK / HOME / RECENT / NOTIFICATIONS / QUICK_SETTINGS", required = false),
        "third_party_only" to ToolParameter(name = "third_party_only", type = ParameterType.BOOLEAN, description = "list_apps 是否只列第三方应用，默认 true", required = false)
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: "未知操作"
        val summary = when (action) {
            ACTION_OPEN_APP -> "打开应用：${args["package_name"]?.jsonPrimitive?.contentOrNull ?: "未指定"}"
            ACTION_READ_SCREEN -> "读取当前屏幕可交互元素"
            ACTION_CLICK_ELEMENT -> "点击元素：${args["element_id"]?.jsonPrimitive?.intOrNull ?: "?"}"
            ACTION_CLICK_TEXT -> "点击文本：${args["text"]?.jsonPrimitive?.contentOrNull ?: args["content_description"]?.jsonPrimitive?.contentOrNull ?: "未指定"}"
            ACTION_TAP -> "点击坐标：(${args["x"]?.jsonPrimitive?.intOrNull ?: "?"}, ${args["y"]?.jsonPrimitive?.intOrNull ?: "?"})"
            ACTION_SWIPE -> "滑动：(${args["x"]?.jsonPrimitive?.intOrNull ?: "?"}, ${args["y"]?.jsonPrimitive?.intOrNull ?: "?"})"
            ACTION_LONG_PRESS -> "长按：(${args["x"]?.jsonPrimitive?.intOrNull ?: "?"}, ${args["y"]?.jsonPrimitive?.intOrNull ?: "?"})"
            ACTION_INPUT_TEXT -> "输入文字"
            ACTION_KEY_EVENT -> "按键：${args["keycode"]?.jsonPrimitive?.contentOrNull ?: "未指定"}"
            else -> action
        }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认控制手机",
            summary = summary,
            details = "手机控制属于高风险操作，每次写操作都需要手动确认。\n$summary",
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：action")
        val service = PhoneAccessibilityService.current() ?: return a11yError()

        return try {
            when (action) {
                ACTION_OPEN_APP -> openApp(service, args)
                ACTION_READ_SCREEN -> readScreen(service)
                ACTION_CLICK_ELEMENT -> clickElement(service, args)
                ACTION_CLICK_TEXT -> clickText(service, args)
                ACTION_TAP -> tap(service, args)
                ACTION_SWIPE -> swipe(service, args)
                ACTION_LONG_PRESS -> longPress(service, args)
                ACTION_INPUT_TEXT -> inputText(service, args)
                ACTION_KEY_EVENT -> keyEvent(service, args)
                ACTION_LIST_APPS -> listApps(args)
                else -> ToolResult.Error("未知操作：$action")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "PhoneControl $action 失败", e)
            ToolResult.Error("执行无障碍控制操作失败：${e.message}")
        }
    }

    private fun blockedForeground(): ToolResult? {
        val pkg = PhoneAccessibilityService.foregroundPackage ?: return null
        return if (pkg in PhoneControlSettings.DEFAULT_DENY_PACKAGES) {
            ToolResult.Error("当前应用在禁止操作名单内：$pkg", code = "PACKAGE_DENIED")
        } else {
            null
        }
    }

    private suspend fun openApp(service: PhoneAccessibilityService, args: Map<String, JsonElement>): ToolResult {
        val pkg = args["package_name"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：package_name")
        if (!PACKAGE_NAME_REGEX.matches(pkg)) return ToolResult.Error("非法包名：$pkg")
        if (pkg in PhoneControlSettings.DEFAULT_DENY_PACKAGES) {
            return ToolResult.Error("目标应用在禁止操作名单内：$pkg", code = "PACKAGE_DENIED")
        }
        status.begin("打开应用 $pkg")
        val ok = service.openApp(pkg)
        if (ok) awaitForeground(pkg)
        status.end()
        return if (ok) ToolResult.Success(JsonPrimitive("已打开应用 $pkg"))
        else ToolResult.Error("打开应用失败：未找到 $pkg 的启动入口")
    }

    private suspend fun readScreen(service: PhoneAccessibilityService): ToolResult {
        blockedForeground()?.let { return it }
        status.begin("读取当前屏幕")
        val elements = service.readScreenElements()
        status.end()
        if (elements.isEmpty()) return ToolResult.Success(JsonPrimitive("当前屏幕无可交互元素"))
        val text = elements.joinToString("\n") { "[${it.id}] ${it.role} ${it.label}".trimEnd() }
        return ToolResult.Success(JsonPrimitive("当前屏幕内容：\n$text"))
    }

    private suspend fun clickElement(service: PhoneAccessibilityService, args: Map<String, JsonElement>): ToolResult {
        blockedForeground()?.let { return it }
        val id = args["element_id"]?.jsonPrimitive?.intOrNull
            ?: return ToolResult.Error("缺少必需参数：element_id")
        status.begin("点击元素 [$id]")
        val ok = service.clickElement(id)
        status.end()
        return if (ok) ToolResult.Success(JsonPrimitive("已点击元素 [$id]"))
        else ToolResult.Error("点击失败：元素 [$id] 不存在或不可点击")
    }

    private suspend fun clickText(service: PhoneAccessibilityService, args: Map<String, JsonElement>): ToolResult {
        blockedForeground()?.let { return it }
        val text = args["text"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        val desc = args["content_description"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
        if (text == null && desc == null) return ToolResult.Error("缺少 text 或 content_description")
        val query = text ?: desc.orEmpty()
        status.begin("点击「$query」")
        val ok = service.clickByText(text, desc)
        status.end()
        return if (ok) ToolResult.Success(JsonPrimitive("已点击「$query」"))
        else ToolResult.Error("点击失败：界面上没找到「$query」，可先 read_screen")
    }

    private suspend fun tap(service: PhoneAccessibilityService, args: Map<String, JsonElement>): ToolResult {
        blockedForeground()?.let { return it }
        val x = args["x"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少 x")
        val y = args["y"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少 y")
        status.begin("点击 ($x, $y)")
        val ok = service.tap(x.toFloat(), y.toFloat())
        status.end()
        return if (ok) ToolResult.Success(JsonPrimitive("已点击 ($x, $y)"))
        else ToolResult.Error("点击失败：无障碍手势被取消")
    }

    private suspend fun swipe(service: PhoneAccessibilityService, args: Map<String, JsonElement>): ToolResult {
        blockedForeground()?.let { return it }
        val x1 = args["x"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少起点 x")
        val y1 = args["y"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少起点 y")
        val x2 = args["x2"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少终点 x2")
        val y2 = args["y2"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少终点 y2")
        val duration = args["duration"]?.jsonPrimitive?.intOrNull ?: 300
        status.begin("滑动 ($x1,$y1) → ($x2,$y2)")
        val ok = service.swipe(x1.toFloat(), y1.toFloat(), x2.toFloat(), y2.toFloat(), duration.toLong())
        status.end()
        return if (ok) ToolResult.Success(JsonPrimitive("已滑动 ($x1,$y1) → ($x2,$y2)，时长 ${duration}ms"))
        else ToolResult.Error("滑动失败：无障碍手势被取消")
    }

    private suspend fun longPress(service: PhoneAccessibilityService, args: Map<String, JsonElement>): ToolResult {
        blockedForeground()?.let { return it }
        val x = args["x"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少 x")
        val y = args["y"]?.jsonPrimitive?.intOrNull ?: return ToolResult.Error("缺少 y")
        status.begin("长按 ($x, $y)")
        val ok = service.longPress(x.toFloat(), y.toFloat())
        status.end()
        return if (ok) ToolResult.Success(JsonPrimitive("已长按 ($x, $y)"))
        else ToolResult.Error("长按失败：无障碍手势被取消")
    }

    private suspend fun inputText(service: PhoneAccessibilityService, args: Map<String, JsonElement>): ToolResult {
        blockedForeground()?.let { return it }
        val text = args["text"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：text")
        if (!SAFE_TEXT_REGEX.matches(text)) return ToolResult.Error("输入文本包含不允许的字符（;&|`$\\）")
        status.begin("输入文字")
        val ok = service.typeText(text)
        status.end()
        return if (ok) ToolResult.Success(JsonPrimitive("已输入文字：$text"))
        else ToolResult.Error("输入失败：未找到可输入的焦点")
    }

    private suspend fun keyEvent(service: PhoneAccessibilityService, args: Map<String, JsonElement>): ToolResult {
        val keycode = args["keycode"]?.jsonPrimitive?.contentOrNull?.uppercase()
            ?: return ToolResult.Error("缺少必需参数：keycode")
        val action = GLOBAL_ACTIONS[keycode] ?: return ToolResult.Error("不支持的按键：$keycode")
        status.begin("按键 $keycode")
        val ok = service.performGlobal(action)
        status.end()
        return if (ok) ToolResult.Success(JsonPrimitive("已执行按键：$keycode"))
        else ToolResult.Error("按键执行失败：$keycode")
    }

    private suspend fun listApps(args: Map<String, JsonElement>): ToolResult {
        val thirdParty = args["third_party_only"]?.jsonPrimitive?.contentOrNull
            ?.equals("true", ignoreCase = true) ?: true
        val pm = context.packageManager
        val apps = pm.getInstalledApplications(0)
            .filter { !thirdParty || (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { pm.getApplicationLabel(it).toString() to it.packageName }
            .sortedBy { it.first.lowercase() }
        val text = apps.joinToString("\n") { "${it.first} (${it.second})" }
        return ToolResult.Success(JsonPrimitive("已安装应用（${apps.size} 个）：\n$text"))
    }

    private suspend fun awaitForeground(targetPackage: String) {
        val deadline = System.currentTimeMillis() + OPEN_APP_WAIT_MS
        while (System.currentTimeMillis() < deadline) {
            if (PhoneAccessibilityService.foregroundPackage == targetPackage) return
            delay(FOREGROUND_POLL_MS)
        }
    }

    private fun a11yError(): ToolResult =
        ToolResult.Error("无障碍服务未开启，请先在设置中开启手机控制无障碍服务", code = "A11Y_NOT_READY")

    private companion object {
        const val TAG = "PhoneControlTool"
        const val ACTION_OPEN_APP = "open_app"
        const val ACTION_READ_SCREEN = "read_screen"
        const val ACTION_CLICK_ELEMENT = "click_element"
        const val ACTION_CLICK_TEXT = "click_text"
        const val ACTION_TAP = "tap"
        const val ACTION_SWIPE = "swipe"
        const val ACTION_LONG_PRESS = "long_press"
        const val ACTION_INPUT_TEXT = "input_text"
        const val ACTION_KEY_EVENT = "key_event"
        const val ACTION_LIST_APPS = "list_apps"

        val PACKAGE_NAME_REGEX = Regex("[a-zA-Z0-9._]+")
        val SAFE_TEXT_REGEX = Regex("[^;&|`$\\\\]+")
        val GLOBAL_ACTIONS = mapOf(
            "BACK" to AccessibilityServiceGlobalAction.BACK,
            "HOME" to AccessibilityServiceGlobalAction.HOME,
            "RECENT" to AccessibilityServiceGlobalAction.RECENTS,
            "NOTIFICATIONS" to AccessibilityServiceGlobalAction.NOTIFICATIONS,
            "QUICK_SETTINGS" to AccessibilityServiceGlobalAction.QUICK_SETTINGS
        )
        const val OPEN_APP_WAIT_MS = 2_000L
        const val FOREGROUND_POLL_MS = 50L
    }
}

private object AccessibilityServiceGlobalAction {
    const val BACK = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
    const val HOME = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
    const val RECENTS = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
    const val NOTIFICATIONS = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS
    const val QUICK_SETTINGS = android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS
}
