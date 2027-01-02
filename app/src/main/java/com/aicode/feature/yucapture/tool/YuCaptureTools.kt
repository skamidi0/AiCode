package com.aicode.feature.yucapture.tool

import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolMetadata
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.yucapture.domain.YuCaptureBridge
import com.aicode.feature.yucapture.domain.YuCaptureErrorCode
import com.aicode.feature.yucapture.domain.YuCaptureQuery
import com.aicode.feature.yucapture.domain.YuCaptureRecordSummary
import com.aicode.feature.yucapture.domain.YuCaptureResult
import com.aicode.feature.yucapture.domain.YuCaptureStatus
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class YuCaptureStatusTool @Inject constructor(
    private val bridge: YuCaptureBridge
) : AgentTool() {
    override val name = "yucapture_status"
    override val description =
        "查询 YuCapture 伴侣应用安装状态、本机 MCP 连接、抓包运行状态、记录数和代理端口。只读，不启动 VPN 或抓包。"
    override val parameters = emptyMap<String, ToolParameter>()
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE
    override val capabilities = setOf(ToolCapability.NETWORK_READ)
    override val metadata = ToolMetadata(
        group = "network-capture",
        summary = "查询 YuCapture 安装、MCP 服务和抓包状态。",
        prerequisites = listOf("YuCapture 伴侣应用已安装并启动 MCP 服务；未安装时返回可操作错误，不抛异常。"),
        exampleInput = mapOf("action" to "status"),
        outputFields = listOf("installed", "serviceReachable", "capturing", "recordCount", "mode", "proxyPort"),
        relatedTools = listOf("yucapture_control", "yucapture_records")
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult =
        bridge.status().toToolResult { status -> status.toJson() }
}

@Singleton
class YuCaptureControlTool @Inject constructor(
    private val bridge: YuCaptureBridge
) : AgentTool() {
    override val name = "yucapture_control"
    override val description =
        "启动或停止 YuCapture 抓包。start 可能触发系统 VPN 授权；该写操作必须由用户确认，不能在无确认时执行。"
    override val parameters = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "操作：start 或 stop。",
            required = true,
            enum = listOf("start", "stop")
        ),
        "reason" to ToolParameter(
            name = "reason",
            type = ParameterType.STRING,
            description = "可选：调用原因，用于授权弹窗展示。",
            required = false
        )
    )
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val capabilities = setOf(ToolCapability.NETWORK_WRITE)
    override val metadata = ToolMetadata(
        group = "network-capture",
        summary = "启动/停止 YuCapture 抓包；VPN 未授权时返回可操作错误。",
        prerequisites = listOf(
            "用户必须在授权弹窗中确认 start/stop。",
            "首次启动 VPN 时还需在 YuCapture 或系统弹窗中完成 VPN 授权。"
        ),
        exampleInput = mapOf("action" to "start", "reason" to "排查登录接口"),
        outputFields = listOf("action", "response", "code", "message"),
        relatedTools = listOf("yucapture_status", "yucapture_records")
    )

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val action = args.string("action")?.uppercase().orEmpty()
        val title = if (action == "STOP") "确认停止 YuCapture 抓包" else "确认启动 YuCapture 抓包"
        val summary = if (action == "STOP") {
            "AI 请求停止 YuCapture 抓包。"
        } else {
            "AI 请求启动 YuCapture 抓包；可能需要系统 VPN 授权。"
        }
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = title,
            summary = summary,
            details = argsPreview,
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args.string("action")?.lowercase().orEmpty()
        if (action != "start" && action != "stop") {
            return ToolResult.Error(
                "action 必须是 start 或 stop",
                YuCaptureErrorCode.INVALID_ARGUMENT,
                JsonObject(mapOf("allowed" to JsonArray(listOf(JsonPrimitive("start"), JsonPrimitive("stop")))))
            )
        }
        val result = if (action == "start") bridge.startCapture() else bridge.stopCapture()
        return result.toToolResult { raw ->
            buildJsonObject {
                put("action", JsonPrimitive(action))
                put("response", JsonPrimitive(raw))
            }
        }
    }
}

@Singleton
class YuCaptureRecordsTool @Inject constructor(
    private val bridge: YuCaptureBridge
) : AgentTool() {
    override val name = "yucapture_records"
    override val description =
        "按关键词、HTTP 方法、主机或状态码读取 YuCapture 最近请求/响应摘要。默认只返回脱敏、分页的元数据，不返回完整请求体/响应体；超长结果由工具输出存储落盘。"
    override val parameters = mapOf(
        "keyword" to ToolParameter("keyword", ParameterType.STRING, "可选：URL、主机或备注中的关键词。", false),
        "method" to ToolParameter("method", ParameterType.STRING, "可选：GET/POST/PUT/DELETE 等。", false),
        "host" to ToolParameter("host", ParameterType.STRING, "可选：主机名包含匹配。", false),
        "status" to ToolParameter("status", ParameterType.INTEGER, "可选：HTTP 状态码，例如 200、404、500。", false),
        "limit" to ToolParameter("limit", ParameterType.INTEGER, "可选：返回条数，1-50，默认 20。", false)
    )
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE
    override val capabilities = setOf(ToolCapability.NETWORK_READ)
    override val metadata = ToolMetadata(
        group = "network-capture",
        summary = "分页读取脱敏的 YuCapture 请求摘要，支持关键词/方法/主机/状态过滤。",
        prerequisites = listOf("YuCapture 已安装、MCP 可访问且已有抓包记录；也可在设置页导入 HAR/JSON 兜底。"),
        exampleInput = mapOf("keyword" to "login", "method" to "POST", "limit" to "10"),
        outputFields = listOf("count", "returned", "records", "output_path", "output_truncated"),
        relatedTools = listOf("yucapture_status", "yucapture_control")
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val query = YuCaptureQuery(
            keyword = args.string("keyword").orEmpty(),
            method = args.string("method").orEmpty(),
            host = args.string("host").orEmpty(),
            status = args.int("status"),
            limit = (args.int("limit") ?: 20).coerceIn(1, 50)
        )
        return bridge.records(query).toToolResult { records ->
            buildJsonObject {
                put("count", JsonPrimitive(records.size))
                put("returned", JsonPrimitive(records.size))
                put("source", JsonPrimitive("remote-mcp-summary"))
                put("records", JsonArray(records.map { it.toJson() }))
                put(
                    "note",
                    JsonPrimitive("仅含脱敏摘要；完整请求/响应体需在 YuCapture 应用内查看或导出 HAR。")
                )
            }
        }
    }
}

internal fun YuCaptureStatus.toJson(): JsonObject = buildJsonObject {
    put("installed", JsonPrimitive(installed))
    put("serviceReachable", JsonPrimitive(serviceReachable))
    put("capturing", JsonPrimitive(capturing))
    put("paused", JsonPrimitive(paused))
    put("recordCount", JsonPrimitive(recordCount))
    put("mode", JsonPrimitive(mode))
    put("proxyPort", JsonPrimitive(proxyPort))
    put("boundPort", JsonPrimitive(boundPort))
    put("mcpPort", JsonPrimitive(mcpPort))
    if (rawJson.isNotBlank()) put("raw", JsonPrimitive(rawJson))
}

internal fun YuCaptureRecordSummary.toJson(): JsonObject = buildJsonObject {
    put("id", JsonPrimitive(id))
    put("method", JsonPrimitive(method))
    put("url", JsonPrimitive(url))
    put("host", JsonPrimitive(host))
    put("status", JsonPrimitive(status))
    put("state", JsonPrimitive(state))
    put("app", JsonPrimitive(app))
    put("appId", JsonPrimitive(appId))
    put("type", JsonPrimitive(type))
    put("contentType", JsonPrimitive(contentType))
    put("protocol", JsonPrimitive(protocol))
    put("durationMs", JsonPrimitive(durationMs))
    put("reqBodyBytes", JsonPrimitive(reqBodyBytes))
    put("respBodyBytes", JsonPrimitive(respBodyBytes))
    put("reqBodyTruncated", JsonPrimitive(reqBodyTruncated))
    put("respBodyTruncated", JsonPrimitive(respBodyTruncated))
    put("note", JsonPrimitive(note))
    put("source", JsonPrimitive(source))
}

internal fun <T> YuCaptureResult<T>.toToolResult(
    mapper: (T) -> JsonObject
): ToolResult = if (ok && data != null) {
    ToolResult.Success(mapper(data))
} else {
    ToolResult.Error(
        message = message,
        code = code,
        details = JsonObject(details.mapValues { JsonPrimitive(it.value) })
    )
}

private fun Map<String, JsonElement>.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.content

private fun Map<String, JsonElement>.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull
