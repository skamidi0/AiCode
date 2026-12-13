package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.agent.domain.tool.ToolPagination
import com.aicode.feature.dexforge.domain.DexForgeRunner
import com.aicode.feature.dexforge.domain.DexForgeTargetStatus
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 目标应用预检、进程查询、应用枚举和启动动作。 */
class DexForgeTargetController(
    private val context: Context
) {
    suspend fun handle(action: String, args: Map<String, JsonElement>): JsonObject = when (action) {
        "inspect" -> targetPayload(DexForgeRunner.inspectTarget(context, requiredPackage(args)))
        "pids" -> JsonObject(
            mapOf("pids" to JsonPrimitive(DexForgeRunner.runningPids(requiredPackage(args)).joinToString(",")))
        )
        "listapps" -> {
            val apps = DexForgeRunner.listApps(context, args.booleanOrNull("includeSystemApps") ?: false)
            val (text, pagination) = ToolPagination.paginate(apps, args) {
                "${it.packageName} | ${it.label} | system=${it.isSystem}"
            }
            JsonObject(mapOf("apps" to JsonPrimitive(text), "pagination" to pagination))
        }
        "launch" -> JsonObject(
            mapOf("launched" to JsonPrimitive(DexForgeRunner.launchTarget(context, requiredPackage(args))))
        )
        else -> throw DexForgeControlException("未知目标动作：$action", "BAD_ARGS")
    }

    private fun targetPayload(status: DexForgeTargetStatus): JsonObject = JsonObject(
        mapOf(
            "packageName" to JsonPrimitive(status.app?.packageName.orEmpty()),
            "label" to JsonPrimitive(status.app?.label.orEmpty()),
            "isSystem" to JsonPrimitive(status.app?.isSystem == true),
            "pids" to JsonPrimitive(status.pids.joinToString(",")),
            "apkCount" to JsonPrimitive(status.apkCount),
            "packers" to JsonPrimitive(
                status.packers.joinToString("\n") { "${it.name}: ${it.evidence.joinToString(", ")}" }
            )
        )
    )

    private fun requiredPackage(args: Map<String, JsonElement>): String =
        PrivilegedCommandGuard.requirePackage(args["package"]?.jsonPrimitive?.contentOrNull)

    private fun Map<String, JsonElement>.booleanOrNull(key: String): Boolean? =
        this[key]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()?.let { it == "true" || it == "1" }
}
