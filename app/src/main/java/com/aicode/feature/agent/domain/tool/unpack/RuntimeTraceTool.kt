package com.aicode.feature.agent.domain.tool.unpack

import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.unpack.BinderTraceCollector
import com.aicode.feature.unpack.NetworkConnectionRecorder
import com.aicode.feature.unpack.RuntimeTraceSettingsRepository
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import javax.inject.Inject

/**
 * 运行时观察工具：Binder/IPC trace（Root + am trace-ipc）与本地网络连接元数据记录器。
 * 开关来自设置页；工具执行前仍会重新检测 Root，不把静态线索当成运行时事实。
 */
class RuntimeTraceTool @Inject constructor(
    private val installer: ReverseToolsInstaller,
    private val pathMapper: WorkspacePathMapper,
    private val runtimeSettings: RuntimeTraceSettingsRepository
) : AgentTool() {

    override val name = "RuntimeTrace"
    override val description =
        "收集 Binder/IPC 文本 trace，或启动 loopback 网络连接记录器。Binder 通道需要 Root；网络记录只保存地址、端口和字节量，" +
            "不解密 HTTPS，也不绕过证书绑定。mode=binder 或 network。"
    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val metadata = ToolCatalogMetadata.metadataFor("RuntimeTrace")

    override val isAvailable: Boolean
        get() = runtimeSettings.current().binderTraceEnabled || runtimeSettings.current().networkRecorderEnabled

    override val parameters: Map<String, ToolParameter> = mapOf(
        "mode" to ToolParameter("mode", ParameterType.STRING, "binder 或 network", required = true),
        "package" to ToolParameter("package", ParameterType.STRING, "Binder trace 目标应用包名", required = false),
        "durationSeconds" to ToolParameter(
            "durationSeconds", ParameterType.INTEGER, "观察时长，默认 5 秒，上限 30 秒", required = false
        ),
        "remoteHost" to ToolParameter("remoteHost", ParameterType.STRING, "网络记录器转发目标 host", required = false),
        "remotePort" to ToolParameter("remotePort", ParameterType.INTEGER, "网络记录器转发目标端口", required = false),
        "outputDir" to ToolParameter("outputDir", ParameterType.STRING, "输出目录，可选", required = false)
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val mode = args["mode"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().lowercase()
        val settings = runtimeSettings.current()
        if (mode == "binder" && !settings.binderTraceEnabled) {
            return ToolResult.Error("Binder trace 开关未开启：请先在逆向/脱壳设置中启用", code = "FEATURE_DISABLED")
        }
        if (mode == "network" && !settings.networkRecorderEnabled) {
            return ToolResult.Error("网络记录器开关未开启：请先在逆向/脱壳设置中启用", code = "FEATURE_DISABLED")
        }
        if (mode != "binder" && mode != "network") {
            return ToolResult.Error("mode 必须是 binder 或 network", code = "BAD_ARGS")
        }

        val packageName = args["package"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val durationSeconds = args["durationSeconds"]?.jsonPrimitive?.longOrNull ?: 5L
        val durationMs = durationSeconds.coerceIn(1L, 30L) * 1_000L
        val outputPath = args["outputDir"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val outputDir = outputPath.takeIf { it.isNotBlank() }?.let { raw ->
            runCatching { pathMapper.resolveFile(raw) }.getOrNull() ?: File(raw)
        } ?: File(installer.workDir, "runtime-trace")

        return if (mode == "binder") {
            val result = BinderTraceCollector.collect(packageName, outputDir, durationMs)
            if (!result.ok) {
                ToolResult.Error(result.summary, code = result.statusCode)
            } else {
                ToolResult.Success(
                    JsonObject(
                        mapOf(
                            "mode" to JsonPrimitive(mode),
                            "statusCode" to JsonPrimitive(result.statusCode),
                            "summary" to JsonPrimitive(result.summary),
                            "traceFile" to JsonPrimitive(result.traceFile.orEmpty()),
                            "lineCount" to JsonPrimitive(result.lineCount),
                            "blocker" to JsonPrimitive(result.blocker.orEmpty())
                        )
                    )
                )
            }
        } else {
            val host = args["remoteHost"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
            val port = args["remotePort"]?.jsonPrimitive?.longOrNull?.toInt() ?: 0
            val result = NetworkConnectionRecorder.record(outputDir, host, port, durationMs)
            if (!result.ok) {
                ToolResult.Error(result.summary, code = result.statusCode)
            } else {
                ToolResult.Success(
                    JsonObject(
                        mapOf(
                            "mode" to JsonPrimitive(mode),
                            "statusCode" to JsonPrimitive(result.statusCode),
                            "summary" to JsonPrimitive(result.summary),
                            "recordsFile" to JsonPrimitive(result.recordsFile.orEmpty()),
                            "listenPort" to JsonPrimitive(result.listenPort),
                            "recordCount" to JsonPrimitive(result.recordCount),
                            "blocker" to JsonPrimitive(result.blocker.orEmpty())
                        )
                    )
                )
            }
        }
    }
}
