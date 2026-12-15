package com.aicode.feature.agent.domain.tool.vd

import com.aicode.feature.agent.domain.model.AgentImage
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.phonecontrol.vd.BuiltinVdManager
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import javax.inject.Inject

/**
 * 内置后台虚拟屏最小闭环 PoC。
 *
 * 只验证：Shizuku shell 后端创建 Display → 启动测试应用到该 Display → 主进程取得首帧截图和
 * 目标 Display 无障碍节点树。未接入手势注入、任务迁移回主屏和完整 Agent UI。
 */
class BuiltinVdPoCTool @Inject constructor(
    private val manager: BuiltinVdManager
) : AgentTool() {

    private companion object {
        const val TAG = "BuiltinVdPoCTool"
        const val ACTION_PREPARE = "prepare"
        const val ACTION_SCREENSHOT = "screenshot"
        const val ACTION_NODES = "nodes"
        const val ACTION_STATUS = "status"
        const val ACTION_RELEASE = "release"
        val PACKAGE_NAME_REGEX = Regex("[a-zA-Z0-9._]+")
    }

    override val name = "BuiltinVirtualDisplayPoC"

    override val description =
        "内置后台虚拟屏最小验证工具：prepare 在 Shizuku 特权后端创建一块后台 Display，把指定包名启动到该 Display，返回 displayId、尺寸、首帧截图和节点树；screenshot 返回当前后台屏 JPEG 截图；nodes 返回目标 Display 无障碍节点；status 返回会话状态；release 释放后台 Display。此为闭环 PoC，尚不含后台点击/滑动注入。"

    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "prepare 创建后台 Display 并启动应用 / screenshot 截图 / nodes 读取节点 / status 查看状态 / release 释放",
            required = true,
            enum = listOf(ACTION_PREPARE, ACTION_SCREENSHOT, ACTION_NODES, ACTION_STATUS, ACTION_RELEASE)
        ),
        "package_name" to ToolParameter(
            name = "package_name",
            type = ParameterType.STRING,
            description = "prepare 时必填：要在后台 Display 启动的测试应用包名",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：action", "MISSING_ACTION")
        return try {
            when (action) {
                ACTION_PREPARE -> prepare(args)
                ACTION_SCREENSHOT -> screenshot()
                ACTION_NODES -> nodes()
                ACTION_STATUS -> status()
                ACTION_RELEASE -> {
                    manager.release()
                    ToolResult.Success(buildJsonObject { put("state", "released") })
                }
                else -> ToolResult.Error("未知操作：$action", "UNKNOWN_ACTION")
            }
        } catch (e: Exception) {
            ToolResult.Error("内置虚拟屏 PoC 失败：${e.message}", "VD_POC_FAILED")
        }
    }

    private suspend fun prepare(args: Map<String, JsonElement>): ToolResult {
        val packageName = args["package_name"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("prepare 需要 package_name", "MISSING_PACKAGE")
        if (!PACKAGE_NAME_REGEX.matches(packageName)) {
            return ToolResult.Error("非法的包名：$packageName", "INVALID_PACKAGE")
        }
        val session = manager.prepare(packageName)
        val image = manager.screenshotBase64()?.let {
            AgentImage(mimeType = "image/jpeg", base64Data = it)
        }
        return ToolResult.Success(
            data = buildJsonObject {
                put("state", "prepared")
                put("displayId", session.displayId)
                put("width", session.width)
                put("height", session.height)
                put("dpi", session.dpi)
                put("flags", session.flags)
                put("displayState", session.state)
                put("component", session.component)
                put("frameReady", session.frameReady)
                put("nodeCount", session.nodeCount)
                put("nodes", nodeArray())
            },
            images = listOfNotNull(image)
        )
    }

    private fun screenshot(): ToolResult {
        val session = manager.currentSession()
            ?: return ToolResult.Error("后台 Display 尚未创建，请先执行 prepare", "NO_SESSION")
        val base64 = manager.screenshotBase64()
            ?: return ToolResult.Success(
                buildJsonObject {
                    put("state", "waiting_frame")
                    put("displayId", session.displayId)
                }
            )
        return ToolResult.Success(
            data = buildJsonObject {
                put("state", "captured")
                put("displayId", session.displayId)
            },
            images = listOf(AgentImage(mimeType = "image/jpeg", base64Data = base64))
        )
    }

    private fun nodes(): ToolResult {
        val session = manager.currentSession()
            ?: return ToolResult.Error("后台 Display 尚未创建，请先执行 prepare", "NO_SESSION")
        return ToolResult.Success(
            buildJsonObject {
                put("state", "nodes")
                put("displayId", session.displayId)
                put("nodes", nodeArray())
            }
        )
    }

    private fun status(): ToolResult {
        val session = manager.currentSession() ?: return ToolResult.Success(
            buildJsonObject { put("state", "idle") }
        )
        return ToolResult.Success(
            buildJsonObject {
                put("state", "active")
                put("displayId", session.displayId)
                put("width", session.width)
                put("height", session.height)
                put("dpi", session.dpi)
                put("displayState", session.state)
                put("component", session.component)
                put("frameReady", session.frameReady)
                put("nodeCount", session.nodeCount)
            }
        )
    }

    private fun nodeArray() = buildJsonArray {
        manager.nodes().forEach { node ->
            add(
                buildJsonObject {
                    put("displayId", node.displayId)
                    put("packageName", node.packageName ?: "")
                    put("text", node.text ?: "")
                    put("contentDescription", node.contentDescription ?: "")
                    put("className", node.className ?: "")
                    put(
                        "bounds",
                        "${node.bounds.left},${node.bounds.top},${node.bounds.right},${node.bounds.bottom}"
                    )
                    put("clickable", node.clickable)
                    put("editable", node.editable)
                }
            )
        }
    }
}
