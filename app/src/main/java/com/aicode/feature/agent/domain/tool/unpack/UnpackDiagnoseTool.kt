package com.aicode.feature.agent.domain.tool.unpack

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.unpack.TraceCapabilityProbe
import com.aicode.feature.unpack.UnpackDiagnostics
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/** 脱壳预检：归类 Root、安装状态、进程存活、内存可读性、引擎资产与 DEX 产物问题。 */
class UnpackDiagnoseTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pathMapper: WorkspacePathMapper
) : AgentTool() {

    override val name = "UnpackDiagnose"
    override val description =
        "脱壳前预检目标应用：检查 Root、包是否安装、进程是否运行、内存 maps 是否可读、eBPF 资产是否存在、输出目录是否有 DEX；" +
            "内存读取依赖 Root，Shizuku 不能替代 Root 读其他进程内存。" +
            "同时汇总非 Frida 动态观察通道（eBPF 采样、内存扫描、LSPosed 产物、网络/Binder/JNI trace）的可用性和阻塞项。" +
            "返回状态码和逐项明细，便于区分 ROOT_NOT_READY、PACKAGE_NOT_FOUND、NO_PID、MEMORY_READ_DENIED、NO_DEX_OUTPUT。"
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val metadata = ToolCatalogMetadata.metadataFor("UnpackDiagnose")

    override val parameters: Map<String, ToolParameter> = mapOf(
        "package" to ToolParameter("package", ParameterType.STRING, "目标应用包名"),
        "outputDir" to ToolParameter(
            "outputDir", ParameterType.STRING, "脱壳输出目录；可选，用于检查是否已有 DEX 产物", required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val packageName = args["package"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (packageName.isBlank()) return ToolResult.Error("缺少参数：package", code = "BAD_ARGS")
        val outputPath = args["outputDir"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val outputDir = outputPath.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { pathMapper.resolveFile(raw) }.getOrNull() ?: runCatching { java.io.File(raw) }.getOrNull()
        }

        val report = UnpackDiagnostics.collect(context, packageName, outputDir)
        val channels = TraceCapabilityProbe.probe(report)
        val checks = report.checks.joinToString("\n") { check ->
            val mark = if (check.ok) "✓" else "✗"
            "$mark ${check.label}：${check.detail}"
        }
        val channelText = channels.joinToString("\n") { channel ->
            val mark = if (channel.available) "✓" else "✗"
            "$mark ${channel.label}（${channel.id}）：${channel.blocker.ifBlank { "可用" }}"
        }
        return ToolResult.Success(
            JsonObject(
                mapOf(
                    "statusCode" to JsonPrimitive(report.statusCode),
                    "summary" to JsonPrimitive(report.summary),
                    "checks" to JsonPrimitive(checks),
                    "traceChannels" to JsonPrimitive(channelText),
                    "availableChannelCount" to JsonPrimitive(channels.count { it.available })
                )
            )
        )
    }
}
