package com.aicode.feature.agent.domain.audit

import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCall
import com.aicode.feature.agent.domain.tool.ToolCapability
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import java.security.MessageDigest

/**
 * 副作用台账的纯函数辅助（审计 G4）：参数稳定哈希、动作性质判定、资源引用提取。
 *
 * 不引入 Android / Room 依赖，便于 JVM 单测；工作流与台账实现共用同一套判定口径。
 */
object SideEffectHasher {
    private val json = Json {
        encodeDefaults = true
        prettyPrint = false
    }

    /**
     * 计算「工具名 + 排序后参数 JSON」的稳定 SHA-256 hex 摘要。
     * 参数键排序保证同一组参数无论 Map 遍历顺序如何都得到同一哈希；
     * 参数内容变化（含顺序以外的取值变化）会改变哈希。
     */
    fun argsHash(toolName: String, arguments: Map<String, JsonElement>): String {
        val sorted = JsonObject(arguments.toSortedMap())
        val canonical = json.encodeToString(JsonObject.serializer(), sorted)
        val digest = MessageDigest.getInstance("SHA-256")
        val bytes = digest.digest("$toolName::$canonical".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }
}

/**
 * 工具动作性质与资源引用判定（审计 G4 / G5）。
 *
 * 能力来源：[AgentTool.capabilities] 与 [AgentTool.effectiveCapabilities]；
 * 无法判定时保守按 [ToolNature.WRITE] 处理，不放宽为 READ。
 */
object SideEffectNatureClassifier {
    private val READ_CAPABILITIES = setOf(
        ToolCapability.READ_WORKSPACE,
        ToolCapability.NETWORK_READ,
        ToolCapability.READ_AGENT_CONFIG
    )
    private val WRITE_CAPABILITIES = setOf(
        ToolCapability.WRITE_WORKSPACE,
        ToolCapability.EXECUTE_COMMANDS,
        ToolCapability.NETWORK_WRITE,
        ToolCapability.MODIFY_AGENT_CONFIG,
        ToolCapability.MODIFY_CONTAINER_ENV,
        ToolCapability.MODIFY_SESSION_STATE,
        ToolCapability.MODIFY_TODO_STATE,
        ToolCapability.MODIFY_APK
    )

    /** 工具名命中即视为不可逆动作（删除、安装/卸载、对外发送、发布等）。 */
    private val IRREVERSIBLE_NAME_HINTS = listOf(
        "delete", "remove", "rm", "unlink", "uninstall", "install", "send",
        "publish", "drop", "format", "purge", "destroy", "push", "upload",
        "post", "patch", "commit", "truncate", "clear"
    )

    /** 命令字符串命中即视为破坏性 / 不可逆命令。 */
    private val IRREVERSIBLE_COMMAND_HINTS = listOf(
        "rm -rf", "rm -r", "rmdir", "del ", "delete", "uninstall", "apt remove",
        "apt-get remove", "pip uninstall", "npm uninstall", "git push", "dd if=",
        "mkfs", "fdisk", "curl -x", "wget --post", "curl --data", "curl -d"
    )

    /** 常见文件 / 路径参数键。 */
    private val PATH_ARG_KEYS = setOf(
        "path", "file", "target", "target_path", "directory", "dir", "folder",
        "source", "source_path", "output", "output_path", "files", "file_path", "apk"
    )

    fun classify(tool: AgentTool?, arguments: Map<String, JsonElement>): ToolNature {
        val capabilities = tool?.effectiveCapabilities(arguments) ?: emptySet()
        val hasRead = capabilities.any { it in READ_CAPABILITIES }
        val hasWrite = capabilities.any { it in WRITE_CAPABILITIES }
        return when {
            hasWrite || capabilities.isEmpty() -> {
                if (isIrreversible(tool?.name, arguments)) ToolNature.IRREVERSIBLE else ToolNature.WRITE
            }
            hasRead -> ToolNature.READ
            else -> ToolNature.WRITE
        }
    }

    /** 该调用触及的资源引用（路径、命令目标、资源名）；无法提取时返回空列表。 */
    fun resourceRefs(call: ToolCall): List<String> {
        val refs = mutableListOf<String>()
        call.arguments.forEach { (key, element) ->
            val values = extractStrings(element)
            if (key.lowercase() in PATH_ARG_KEYS) {
                refs += values
            } else if (key.lowercase() == "command") {
                refs += values.map { "cmd:$it" }
            }
        }
        return refs.filter { it.isNotBlank() }.distinct()
    }

    /** 调用是否触及写资源（供依赖排序使用）。 */
    fun touchesWrite(tool: AgentTool?, arguments: Map<String, JsonElement>): Boolean {
        val capabilities = tool?.effectiveCapabilities(arguments) ?: emptySet()
        return capabilities.any { it in WRITE_CAPABILITIES } ||
            classify(tool, arguments) == ToolNature.IRREVERSIBLE
    }

    private fun isIrreversible(name: String?, arguments: Map<String, JsonElement>): Boolean {
        val nameLower = name?.lowercase().orEmpty()
        if (IRREVERSIBLE_NAME_HINTS.any { nameLower.contains(it) }) return true
        val command = (arguments["command"] as? JsonPrimitive)?.contentOrNull.orEmpty().lowercase()
        return IRREVERSIBLE_COMMAND_HINTS.any { command.contains(it) }
    }

    private fun extractStrings(element: JsonElement): List<String> {
        return when (element) {
            is JsonPrimitive -> listOfNotNull(element.contentOrNull)
            is JsonObject -> element.values.flatMap { extractStrings(it) }
            else -> element.toString().let { listOf(it) }
        }
    }
}
