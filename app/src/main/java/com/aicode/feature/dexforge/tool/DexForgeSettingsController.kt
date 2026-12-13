package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.dexforge.domain.DexForgeSettingsRepository
import com.aicode.feature.unpack.RuntimeTraceSettingsRepository
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 本地脱壳参数与运行时 trace 开关的读写动作。 */
class DexForgeSettingsController(
    private val context: Context,
    private val runtimeTraceSettings: RuntimeTraceSettingsRepository
) {
    fun handle(action: String, args: Map<String, JsonElement>): JsonObject = when (action) {
        "settingsget" -> settingsPayload(DexForgeSettingsRepository(context))
        "settingsset" -> setSetting(DexForgeSettingsRepository(context), args)
        "tracestatus" -> traceSettingsPayload()
        "traceset" -> traceSetPayload(args)
        else -> throw DexForgeControlException("未知设置动作：$action", "BAD_ARGS")
    }

    fun settingsPayload(settings: DexForgeSettingsRepository): JsonObject = JsonObject(
        mapOf(
            "targetPackage" to JsonPrimitive(settings.targetPackage),
            "engine" to JsonPrimitive(settings.engine),
            "waitSeconds" to JsonPrimitive(settings.waitSeconds),
            "rounds" to JsonPrimitive(settings.rounds),
            "launchIfNeeded" to JsonPrimitive(settings.launchIfNeeded),
            "export" to JsonPrimitive(settings.export),
            "dumpSo" to JsonPrimitive(settings.dumpSo),
            "includeSystemApps" to JsonPrimitive(settings.includeSystemApps),
            "maxScanMb" to JsonPrimitive(settings.maxScanMb),
            "fridaScript" to JsonPrimitive(settings.fridaScript),
            "strongCapture" to JsonPrimitive(settings.strongCapture),
            "pollIntervalMs" to JsonPrimitive(settings.pollIntervalMs),
            "fridaDownloadSource" to JsonPrimitive(settings.fridaDownloadSource),
            "soFilter" to JsonPrimitive(settings.soFilter),
            "probeMode" to JsonPrimitive(settings.probeMode),
            "ebpfMapsFallback" to JsonPrimitive(settings.ebpfMapsFallback)
        )
    )

    private fun setSetting(settings: DexForgeSettingsRepository, args: Map<String, JsonElement>): JsonObject {
        val key = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val raw = args["value"]?.jsonPrimitive?.contentOrNull.orEmpty()
        when (key) {
            "targetPackage" -> settings.targetPackage = raw
            "engine" -> settings.engine = raw
            "waitSeconds" -> settings.waitSeconds = raw.toIntOrNull() ?: settings.waitSeconds
            "rounds" -> settings.rounds = raw.toIntOrNull() ?: settings.rounds
            "launchIfNeeded" -> settings.launchIfNeeded = raw.toBool()
            "export" -> settings.export = raw.toBool()
            "dumpSo" -> settings.dumpSo = raw.toBool()
            "includeSystemApps" -> settings.includeSystemApps = raw.toBool()
            "maxScanMb" -> settings.maxScanMb = raw.toIntOrNull() ?: settings.maxScanMb
            "fridaScript" -> settings.fridaScript = raw
            "strongCapture" -> settings.strongCapture = raw.toBool()
            "pollIntervalMs" -> settings.pollIntervalMs = raw.toIntOrNull() ?: settings.pollIntervalMs
            "fridaDownloadSource" -> settings.fridaDownloadSource = raw
            "soFilter" -> settings.soFilter = raw
            "probeMode" -> settings.probeMode = raw
            "ebpfMapsFallback" -> settings.ebpfMapsFallback = raw.toBool()
            else -> throw DexForgeControlException("不支持的设置项：$key", "BAD_ARGS")
        }
        return settingsPayload(settings)
    }

    private fun traceSettingsPayload(): JsonObject {
        val settings = runtimeTraceSettings.current()
        return JsonObject(
            mapOf(
                "binderTraceEnabled" to JsonPrimitive(settings.binderTraceEnabled),
                "networkRecorderEnabled" to JsonPrimitive(settings.networkRecorderEnabled),
                "dexModelEnabled" to JsonPrimitive(settings.dexModelEnabled)
            )
        )
    }

    private fun traceSetPayload(args: Map<String, JsonElement>): JsonObject {
        val key = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val enabled = (args["value"]?.jsonPrimitive?.contentOrNull?.trim() ?: "").toBool()
        runtimeTraceSettings.update { current ->
            when (key) {
                "binderTraceEnabled" -> current.copy(binderTraceEnabled = enabled)
                "networkRecorderEnabled" -> current.copy(networkRecorderEnabled = enabled)
                "dexModelEnabled" -> current.copy(dexModelEnabled = enabled)
                else -> throw DexForgeControlException("不支持的运行时开关：$key", "BAD_ARGS")
            }
        }
        return traceSettingsPayload()
    }

    private fun String.toBool(): Boolean = trim().lowercase() in listOf("true", "1", "on", "yes")
}
