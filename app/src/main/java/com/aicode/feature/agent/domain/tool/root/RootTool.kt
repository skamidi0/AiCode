package com.aicode.feature.agent.domain.tool.root

import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.container.BoundedOutput
import com.aicode.feature.root.domain.RootSettingsRepository
import com.aicode.feature.root.domain.RootShell
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.agent.domain.tool.PendingToolPermission
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import javax.inject.Inject

/**
 * 以 uid 0 在宿主系统执行命令（真正 root，不经 Shizuku、不经容器）。
 *
 * 只有在「设置 → Root 权限」打开总开关、且设备确实拿到 uid 0 时才会出现在工具清单里
 * （[isAvailable] 实时跟随设置，关掉开关无需重启）。
 * 「跳过逐次确认」打开时按 AUTO_APPROVE 直执行；否则每次都要用户点确认，
 * 仍受 [com.aicode.feature.agent.domain.permission.ToolPermissionPolicyEngine] 的越界写 / 灾难性命令拦截。
 */
class RootTool @Inject constructor(
    private val rootSettingsRepository: RootSettingsRepository
) : AgentTool() {
    private companion object {
        const val TAG = "RootTool"
        const val DEFAULT_TIMEOUT_SECONDS = 120L
        const val MAX_TIMEOUT_SECONDS = 1_800L
    }

    override val name = "Root"

    override val description =
        "以 root（uid 0）在宿主 Android 系统上执行 shell 命令，可读写 /data、/system 等特权目录。" +
            "需在「设置 → Root 权限」开启总开关且设备已 root 并授予授权；默认每次调用需用户确认。"

    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val metadata = ToolCatalogMetadata.metadataFor("Root")

    override val permissionPolicy: ToolPermissionPolicy
        get() = if (rootSettingsRepository.current().skipConfirm) {
            ToolPermissionPolicy.AUTO_APPROVE
        } else {
            ToolPermissionPolicy.ASK
        }

    override val isAvailable: Boolean
        get() = rootSettingsRepository.current().enabled &&
            rootSettingsRepository.current().suReady

    override val parameters: Map<String, ToolParameter> = mapOf(
        "command" to ToolParameter(
            name = "command",
            type = ParameterType.STRING,
            description = "要以 root 执行的 Shell 命令",
            required = true
        ),
        "timeout" to ToolParameter(
            name = "timeout",
            type = ParameterType.INTEGER,
            description = "命令最长执行时间（秒）。默认 $DEFAULT_TIMEOUT_SECONDS 秒，上限 $MAX_TIMEOUT_SECONDS 秒。",
            required = false
        )
    )

    private fun resolveTimeoutMs(args: Map<String, JsonElement>): Long {
        val seconds = args["timeout"]?.jsonPrimitive?.longOrNull ?: DEFAULT_TIMEOUT_SECONDS
        return seconds.coerceIn(1L, MAX_TIMEOUT_SECONDS) * 1000L
    }

    override fun buildPermissionRequest(
        callId: String,
        args: Map<String, JsonElement>,
        argsPreview: String
    ): PendingToolPermission {
        val command = args["command"]?.jsonPrimitive?.contentOrNull ?: "未知命令"
        return PendingToolPermission(
            id = callId,
            toolName = name,
            title = "确认执行 Root 命令",
            summary = command,
            details = "将以 uid 0 在宿主 Android 系统上执行，可修改系统分区。\n超时：${resolveTimeoutMs(args) / 1000L} 秒",
            argsPreview = argsPreview
        )
    }

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val command = args["command"]?.jsonPrimitive?.contentOrNull
            ?: return ToolResult.Error("缺少必需参数：command")

        val settings = rootSettingsRepository.current()
        if (!settings.enabled) {
            return ToolResult.Error(
                "Root 权限未开启：请先在「设置 → Root 权限」打开总开关",
                code = "ROOT_DISABLED"
            )
        }

        val status = RootShell.lastKnownStatus() ?: RootShell.detect()
        if (!status.ready) {
            return ToolResult.Error(
                "设备未获得 root：${status.detail.ifBlank { "请确认设备已 root 并授予本应用授权" }}",
                code = "ROOT_NOT_READY"
            )
        }

        return try {
            val result = PrivilegedCommandGuard.runShell(
                action = "Root",
                command = command,
                timeoutMs = resolveTimeoutMs(args),
                description = "Agent Root shell"
            )
            val output = BoundedOutput().apply { append(result.output) }.build()
            ToolResult.Success(JsonPrimitive("(exit ${result.exitCode})\n$output"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FileLogger.e(TAG, "root exec 失败: $command", e)
            ToolResult.Error("执行 Root 命令失败：${e.message}")
        }
    }
}
