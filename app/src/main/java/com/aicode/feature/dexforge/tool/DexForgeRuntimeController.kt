package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.ToolPagination
import com.aicode.feature.dexforge.domain.DexForgeEbpfEngine
import com.aicode.feature.dexforge.domain.DexForgeRunner
import com.aicode.feature.dexforge.domain.DexForgeSettingsRepository
import com.aicode.feature.dexforge.domain.DexForgeTerminalRuntimes
import com.aicode.feature.unpack.UnpackEngine
import com.aicode.feature.unpack.UnpackToolCatalog
import com.aicode.feature.unpack.UnpackToolUpdater
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** eBPF 资产、Frida 环境与终端宿主的状态、自检、部署和启动动作。 */
class DexForgeRuntimeController(
    private val context: Context,
    private val ebpfUpdater: UnpackToolUpdater
) {
    suspend fun handle(
        action: String,
        args: Map<String, JsonElement>,
        settings: DexForgeSettingsRepository
    ): JsonObject = when (action) {
        "ebpfstatus" -> ebpfStatusPayload(settings)
        "ebpfcheck" -> ebpfCheckPayload()
        "ebpfupdate" -> ebpfUpdatePayload()
        "ebpftest" -> ebpfTestPayload()
        "fridastatus" -> fridaStatusPayload()
        "fridasetup" -> fridaSetupPayload()
        "terminalruntimes" -> terminalPayload(args)
        "terminallaunch" -> terminalLaunchPayload(args)
        else -> throw DexForgeControlException("未知运行时动作：$action", "BAD_ARGS")
    }

    suspend fun ebpfStatusPayload(settings: DexForgeSettingsRepository): JsonObject {
        val rootReady = UnpackEngine.isRootReady()
        val status = DexForgeEbpfEngine.status(context, rootReady, settings.probeMode)
        return JsonObject(
            mapOf(
                "installedVersion" to JsonPrimitive(status.installedVersion),
                "bundledVersion" to JsonPrimitive(status.bundledVersion),
                "bundledSha256" to JsonPrimitive(UnpackToolCatalog.EBPF_SHA256),
                "repo" to JsonPrimitive(UnpackToolCatalog.EBPF_SPEC.repo),
                "assetName" to JsonPrimitive(UnpackToolCatalog.EBPF_SPEC.currentAssetName),
                "assetPresent" to JsonPrimitive(status.assetPresent),
                "rootReady" to JsonPrimitive(status.rootReady),
                "probeMode" to JsonPrimitive(status.probeMode),
                "note" to JsonPrimitive(status.note)
            )
        )
    }

    private suspend fun ebpfCheckPayload(): JsonObject {
        val release = ebpfUpdater.check()
        val newer = UnpackToolCatalog.isNewer(release.version, ebpfUpdater.currentVersion())
        return JsonObject(
            mapOf(
                "installedVersion" to JsonPrimitive(ebpfUpdater.currentVersion()),
                "latestVersion" to JsonPrimitive(release.version),
                "newer" to JsonPrimitive(newer),
                "repo" to JsonPrimitive(UnpackToolCatalog.EBPF_SPEC.repo),
                "assetName" to JsonPrimitive(UnpackToolCatalog.EBPF_SPEC.currentAssetName),
                "expectedSha256" to JsonPrimitive(UnpackToolCatalog.EBPF_SHA256),
                "downloadUrl" to JsonPrimitive(release.downloadUrl),
                "sha256" to JsonPrimitive(release.sha256.orEmpty()),
                "releaseUrl" to JsonPrimitive(release.releaseUrl)
            )
        )
    }

    private suspend fun ebpfUpdatePayload(): JsonObject {
        val release = ebpfUpdater.check()
        val logs = mutableListOf<String>()
        val ok = ebpfUpdater.update(release) { logs.add(it) }
        return JsonObject(
            mapOf(
                "ok" to JsonPrimitive(ok),
                "version" to JsonPrimitive(release.version),
                "logs" to JsonPrimitive(logs.joinToString("\n").take(1_200))
            )
        )
    }

    private suspend fun ebpfTestPayload(): JsonObject {
        val result = UnpackEngine.testEbpfEngine(context)
        return JsonObject(
            mapOf(
                "ok" to JsonPrimitive(result.exitCode == 0),
                "exitCode" to JsonPrimitive(result.exitCode),
                "output" to JsonPrimitive(result.output.take(1_200))
            )
        )
    }

    suspend fun fridaSummary(): String = DexForgeRunner.detectFridaEnv().summary

    suspend fun fridaStatusPayload(): JsonObject = JsonObject(
        mapOf("frida" to JsonPrimitive(fridaSummary()))
    )

    private suspend fun fridaSetupPayload(): JsonObject {
        val result = DexForgeRunner.setupFrida(context)
        return JsonObject(
            mapOf(
                "ok" to JsonPrimitive(result.ok),
                "title" to JsonPrimitive(result.title),
                "detail" to JsonPrimitive(result.detail.take(1_200)),
                "env" to JsonPrimitive(result.env?.summary.orEmpty()),
                "deviceAbi" to JsonPrimitive(result.deviceAbi),
                "arch" to JsonPrimitive(result.arch),
                "selectedVersion" to JsonPrimitive(result.selectedVersion),
                "serverVersion" to JsonPrimitive(result.serverVersion),
                "releaseUrl" to JsonPrimitive(result.releaseUrl),
                "serverUrl" to JsonPrimitive(result.serverUrl),
                "injectUrl" to JsonPrimitive(result.injectUrl),
                "logs" to JsonPrimitive(result.logs.joinToString("\n").take(1_200))
            )
        )
    }

    private suspend fun terminalPayload(args: Map<String, JsonElement>): JsonObject {
        val runtimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
        val (text, pagination) = ToolPagination.paginate(runtimes, args) { runtime ->
            buildString {
                append("${runtime.id} | ${runtime.name}")
                append(" | pkg=${runtime.packageName} | installed=${runtime.installed}")
                append(" | version=${runtime.versionName.ifBlank { "未知" }} | launchable=${runtime.launchable}")
                append(" | host=${runtime.hostPythonPath.ifBlank { "无" }}/${runtime.hostVersion.ifBlank { "-" }}")
                append(" | server=${runtime.serverPath.ifBlank { "无" }} | cli=${runtime.cliPath.ifBlank { "无" }}")
                append(" | inject=${runtime.injectPath.ifBlank { "无" }}")
                append(" | download=${runtime.downloadUrl} | source=${runtime.sourceUrl}")
                append(" | desc=${runtime.description}")
            }
        }
        return JsonObject(mapOf("runtimes" to JsonPrimitive(text), "pagination" to pagination))
    }

    private suspend fun terminalLaunchPayload(args: Map<String, JsonElement>): JsonObject {
        val runtimeId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val runtimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
        val runtime = runtimes.firstOrNull { it.id == runtimeId }
            ?: throw DexForgeControlException("未知终端宿主：$runtimeId", "BAD_ARGS")
        val launched = DexForgeTerminalRuntimes.launch(context, runtime)
        return JsonObject(
            mapOf(
                "launched" to JsonPrimitive(launched),
                "runtimeId" to JsonPrimitive(runtime.id),
                "name" to JsonPrimitive(runtime.name),
                "package" to JsonPrimitive(runtime.packageName)
            )
        )
    }
}
