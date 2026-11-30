package com.aicode.feature.vscreen.tool

import android.graphics.Bitmap
import android.util.Base64
import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.vscreen.domain.VScreenRepository
import com.aicode.feature.vscreen.domain.VScreenResult
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import javax.inject.Inject

/**
 * AI 虚拟屏工具：启动后台副屏、启动应用、点击/滑动/按键/输入、截图与停止当前动作。
 *
 * 远程隧道、OCR 模型和 AiCode 已有重复能力不在这里重复实现。
 */
class VScreenTool @Inject constructor(
    private val repository: VScreenRepository
) : AgentTool() {

    override val name = "vscreen"
    override val description =
        "在隔离后台虚拟屏中启动和操作应用，主屏可继续使用。支持 start/launch/tap/swipe/key/text/screenshot/status/stop/release。"

    override val capabilities = setOf(ToolCapability.USER_INTERACTION, ToolCapability.EXTERNAL_TOOL)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "虚拟屏动作：start, launch, tap, swipe, key, text, screenshot, status, stop, release",
            enum = listOf("start", "launch", "tap", "swipe", "key", "text", "screenshot", "status", "stop", "release"),
            required = true
        ),
        "packageName" to ToolParameter("packageName", ParameterType.STRING, "Android 应用包名（launch 动作使用）", false),
        "activity" to ToolParameter("activity", ParameterType.STRING, "可选 Activity 类名；为空时由系统解析启动 Activity", false),
        "x" to ToolParameter("x", ParameterType.INTEGER, "点击起点 X 坐标", false),
        "y" to ToolParameter("y", ParameterType.INTEGER, "点击起点 Y 坐标", false),
        "endX" to ToolParameter("endX", ParameterType.INTEGER, "滑动终点 X 坐标", false),
        "endY" to ToolParameter("endY", ParameterType.INTEGER, "滑动终点 Y 坐标", false),
        "durationMs" to ToolParameter("durationMs", ParameterType.INTEGER, "滑动时长毫秒，默认 300", false),
        "keyCode" to ToolParameter("keyCode", ParameterType.INTEGER, "Android KeyEvent 键码", false),
        "text" to ToolParameter("text", ParameterType.STRING, "要输入的文本", false)
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull ?: return ToolResult.Error("缺少 action", "MISSING_ACTION")
        return try {
            when (action) {
                "start" -> {
                    val result = repository.start()
                    if (result is VScreenResult.Ok) repository.openOverlay()
                    mapResult(result)
                }
                "launch" -> {
                    val pkg = args["packageName"]?.jsonPrimitive?.contentOrNull
                        ?: return ToolResult.Error("缺少 packageName", "MISSING_PACKAGE")
                    val activity = args["activity"]?.jsonPrimitive?.contentOrNull
                    mapResult(repository.launchApp(pkg, activity))
                }
                "tap" -> mapResult(repository.tap(intArg(args, "x", 0), intArg(args, "y", 0)))
                "swipe" -> mapResult(
                    repository.swipe(
                        intArg(args, "x", 0), intArg(args, "y", 0),
                        intArg(args, "endX", 0), intArg(args, "endY", 0),
                        intArg(args, "durationMs", 300)
                    )
                )
                "key" -> mapResult(repository.pressKey(intArg(args, "keyCode", 4)))
                "text" -> mapResult(repository.inputText(args["text"]?.jsonPrimitive?.contentOrNull.orEmpty()))
                "screenshot" -> mapResult(repository.screenshot())
                "status" -> ToolResult.Success(JsonPrimitive(repository.state.value.toString()))
                "stop" -> {
                    repository.stopActions()
                    ToolResult.Success(JsonPrimitive("已终止当前虚拟屏动作"))
                }
                "release" -> {
                    repository.release()
                    ToolResult.Success(JsonPrimitive("虚拟屏已释放"))
                }
                else -> ToolResult.Error("未知动作：$action", "UNKNOWN_ACTION")
            }
        } catch (e: Exception) {
            ToolResult.Error("虚拟屏操作失败：${e.message}", "VSCREEN_EXCEPTION")
        }
    }

    private fun mapResult(result: VScreenResult): ToolResult {
        return when (result) {
            is VScreenResult.Ok -> {
                val image = result.image?.let { encodeImage(it) }
                ToolResult.Success(JsonPrimitive(result.text), image?.let { listOf(it) }.orEmpty())
            }
            is VScreenResult.Fail -> ToolResult.Error(result.message, result.code)
        }
    }

    private fun encodeImage(bitmap: Bitmap): AgentImage {
        val stream = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 80, stream)
        return AgentImage(
            mimeType = "image/png",
            base64Data = Base64.encodeToString(stream.toByteArray(), Base64.NO_WRAP)
        )
    }

    private fun intArg(args: Map<String, JsonElement>, key: String, fallback: Int): Int {
        return args[key]?.jsonPrimitive?.longOrNull?.toInt() ?: fallback
    }
}
