package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.dexforge.domain.DexForgeCatalog
import com.aicode.feature.dexforge.domain.DexForgeEbpfEngine
import com.aicode.feature.dexforge.domain.DexForgeRunner
import com.aicode.feature.dexforge.domain.DexForgeSettingsRepository
import com.aicode.feature.dexforge.domain.DexForgeTerminalRuntimes
import com.aicode.feature.dexforge.domain.DexForgeUpstreamChecker
import com.aicode.feature.reverse.MirrorFilter
import com.aicode.feature.reverse.ReverseDownloadMode
import com.aicode.feature.reverse.ReverseDownloadSettingsRepository
import com.aicode.feature.root.domain.RootShell
import com.aicode.feature.unpack.UnpackEngine
import com.aicode.feature.unpack.UnpackToolCatalog
import com.aicode.feature.unpack.UnpackToolUpdater
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/**
 * DEXFORGE / eBPFDexDumper 的 Agent 控制面：运行参数由 [DexForgeTool] 传入，
 * 本工具负责状态查询、目标预检、应用启动、本地默认设置、壳库推荐、Frida 环境与 eBPF 版本更新。
 */
class DexForgeControlTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val ebpfUpdater: UnpackToolUpdater,
    private val downloadSettings: ReverseDownloadSettingsRepository
) : AgentTool() {

    override val name = "DexForgeControl"

    override val description =
        "DEXFORGE 与 eBPFDexDumper 全量控制工具。action=status 查看 Root/eBPF/Frida/设置状态；inspect/pids 预检目标壳特征与进程；" +
            "listApps 枚举应用；launch 拉起目标；settingsGet/settingsSet 读写本地默认参数；ebpfStatus/ebpfCheck/ebpfUpdate 查看并更新 eBPF 二进制；" +
            "fridaStatus/fridaSetup/terminalRuntimes 检测或部署 Frida 与终端宿主；catalog/scripts 返回壳库与脚本目录；upstream 检查 DEXFORGE 上游；" +
            "mirrors/mirrorMode/mirrorSelect/mirrorFilter/mirrorToggle/mirrorFallback 控制逆向工具与 eBPF 二进制下载线路；denylist 操作 Magisk DenyList。运行脱壳仍使用 DexForgeDump。"

    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "status | inspect | pids | listApps | launch | settingsGet | settingsSet | ebpfStatus | ebpfCheck | ebpfUpdate | fridaStatus | fridaSetup | terminalRuntimes | catalog | scripts | upstream | mirrors | mirrorMode | mirrorSelect | mirrorFilter | mirrorToggle | mirrorFallback | denylist",
            required = true
        ),
        "package" to ToolParameter(
            name = "package",
            type = ParameterType.STRING,
            description = "目标应用包名；inspect/launch 使用",
            required = false
        ),
        "includeSystemApps" to ToolParameter(
            name = "includeSystemApps",
            type = ParameterType.BOOLEAN,
            description = "listApps 是否包含系统应用，默认 false",
            required = false
        ),
        "key" to ToolParameter(
            name = "key",
            type = ParameterType.STRING,
            description = "settingsSet 的设置项名称",
            required = false
        ),
        "value" to ToolParameter(
            name = "value",
            type = ParameterType.STRING,
            description = "settingsSet 的字符串值；布尔传 true/false，数字传十进制",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
        val settings = DexForgeSettingsRepository(context)
        return try {
            val data = when (action) {
                "status" -> statusPayload(settings)
                "inspect" -> {
                    val pkg = requiredPackage(args)
                    targetPayload(DexForgeRunner.inspectTarget(context, pkg))
                }
                "pids" -> JsonObject(
                    mapOf("pids" to JsonPrimitive(DexForgeRunner.runningPids(requiredPackage(args)).joinToString(",")))
                )
                "listapps" -> JsonObject(
                    mapOf(
                        "apps" to JsonPrimitive(
                            DexForgeRunner.listApps(context, args.booleanOrNull("includeSystemApps") ?: false)
                                .joinToString("\n") { "${it.packageName} | ${it.label} | system=${it.isSystem}" }
                        )
                    )
                )
                "launch" -> JsonObject(
                    mapOf("launched" to JsonPrimitive(DexForgeRunner.launchTarget(context, requiredPackage(args))))
                )
                "settingsget" -> settingsPayload(settings)
                "settingsset" -> setSetting(settings, args)
                "ebpfstatus" -> ebpfStatusPayload(settings)
                "ebpfcheck" -> ebpfCheckPayload()
                "ebpfupdate" -> ebpfUpdatePayload()
                "fridastatus" -> JsonObject(
                    mapOf("frida" to JsonPrimitive(DexForgeRunner.detectFridaEnv().summary))
                )
                "fridasetup" -> {
                    val result = DexForgeRunner.setupFrida(context)
                    JsonObject(
                        mapOf(
                            "ok" to JsonPrimitive(result.ok),
                            "title" to JsonPrimitive(result.title),
                            "detail" to JsonPrimitive(result.detail.take(1_200))
                        )
                    )
                }
                "terminalruntimes" -> terminalPayload()
                "catalog" -> catalogPayload()
                "scripts" -> scriptsPayload()
                "upstream" -> upstreamPayload()
                "mirrors" -> mirrorPayload()
                "mirrormode" -> mirrorModePayload(args)
                "mirrorselect" -> mirrorSelectPayload(args)
                "mirrorfilter" -> mirrorFilterPayload(args)
                "mirrortoggle" -> mirrorTogglePayload(args)
                "mirrorfallback" -> mirrorFallbackPayload(args)
                "denylist" -> denylistPayload(args)
                else -> return ToolResult.Error("未知 action：$action", code = "BAD_ARGS")
            }
            ToolResult.Success(data)
        } catch (e: ControlException) {
            ToolResult.Error(e.message ?: "DEXFORGE 控制操作失败", code = e.code)
        } catch (e: Exception) {
            ToolResult.Error(e.message ?: "DEXFORGE 控制操作失败", code = "INTERNAL")
        }
    }

    private suspend fun statusPayload(settings: DexForgeSettingsRepository): JsonObject {
        val rootReady = UnpackEngine.isRootReady()
        return JsonObject(
            mapOf(
                "rootReady" to JsonPrimitive(rootReady),
                "ebpf" to ebpfStatusPayload(settings),
                "frida" to JsonPrimitive(DexForgeRunner.detectFridaEnv().summary),
                "settings" to settingsPayload(settings)
            )
        )
    }

    private suspend fun ebpfStatusPayload(settings: DexForgeSettingsRepository): JsonObject {
        val rootReady = UnpackEngine.isRootReady()
        val status = DexForgeEbpfEngine.status(context, rootReady, settings.probeMode)
        return JsonObject(
            mapOf(
                "installedVersion" to JsonPrimitive(status.installedVersion),
                "bundledVersion" to JsonPrimitive(status.bundledVersion),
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

    private fun settingsPayload(settings: DexForgeSettingsRepository): JsonObject = JsonObject(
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
            else -> throw ControlException("不支持的设置项：$key", "BAD_ARGS")
        }
        return settingsPayload(settings)
    }

    private fun targetPayload(status: com.aicode.feature.dexforge.domain.DexForgeTargetStatus): JsonObject = JsonObject(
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

    private fun catalogPayload(): JsonObject = JsonObject(
        mapOf(
            "packers" to JsonPrimitive(
                DexForgeCatalog.packers.joinToString("\n") { entry ->
                    "${entry.id} | ${entry.vendor} | engine=${entry.engineId} | chain=${entry.chain.joinToString("→")} | script=${entry.script} | evidence=${entry.evidence.joinToString(",")}"
                }
            )
        )
    )

    private suspend fun terminalPayload(): JsonObject {
        val runtimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
        return JsonObject(
            mapOf(
                "runtimes" to JsonPrimitive(
                    runtimes.joinToString("\n") { runtime ->
                        "${runtime.id} | ${runtime.name} | pkg=${runtime.packageName} | installed=${runtime.installed} | host=${runtime.hostPythonPath.ifBlank { "无" }} | server=${runtime.serverPath.ifBlank { "无" }} | cli=${runtime.cliPath.ifBlank { "无" }} | inject=${runtime.injectPath.ifBlank { "无" }}"
                    }
                )
            )
        )
    }

    private fun scriptsPayload(): JsonObject = JsonObject(
        mapOf(
            "scripts" to JsonPrimitive(
                DexForgeCatalog.scripts.joinToString("\n") { script ->
                    "${script.name} | ${script.title} | ${script.tag} | ${script.summary}"
                }
            )
        )
    )

    private suspend fun upstreamPayload(): JsonObject {
        val result = DexForgeUpstreamChecker.check()
        return JsonObject(
            mapOf(
                "checked" to JsonPrimitive(result.checked),
                "latestCommit" to JsonPrimitive(result.latestCommit),
                "localCommit" to JsonPrimitive(result.localCommit),
                "commitChanged" to JsonPrimitive(result.commitChanged),
                "message" to JsonPrimitive(result.message),
                "changedCoreFiles" to JsonPrimitive(result.changedCoreFiles.joinToString("\n") { "${it.path} ${it.note}" }),
                "changedScripts" to JsonPrimitive(result.changedScripts.joinToString("\n") { "${it.path} ${it.note}" })
            )
        )
    }

    private suspend fun denylistPayload(args: Map<String, JsonElement>): JsonObject {
        val pkg = requiredPackage(args)
        val verb = args["value"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?.let { if (it == "remove" || it == "rm" || it == "off") "rm" else "add" } ?: "add"
        val output = RootShell.run("magisk --denylist $verb $pkg", 10_000L)
        return JsonObject(
            mapOf(
                "verb" to JsonPrimitive(verb),
                "package" to JsonPrimitive(pkg),
                "exitCode" to JsonPrimitive(output.exitCode),
                "output" to JsonPrimitive(output.output.ifBlank { "无输出" })
            )
        )
    }

    private fun mirrorPayload(config: com.aicode.feature.reverse.ReverseDownloadConfig = downloadSettings.load()): JsonObject = JsonObject(
        mapOf(
            "mode" to JsonPrimitive(config.mode.name),
            "filter" to JsonPrimitive(config.filter.name),
            "selectedMirrorId" to JsonPrimitive(config.selectedMirrorId.orEmpty()),
            "fallbackToOfficial" to JsonPrimitive(config.fallbackToOfficial),
            "mirrors" to JsonPrimitive(
                config.mirrors.joinToString("\n") { mirror ->
                    val selected = mirror.id == config.selectedMirrorId
                    "${mirror.id} | ${mirror.name} | channel=${mirror.channel.name} | enabled=${mirror.enabled} | apiCapable=${mirror.apiCapable} | selected=$selected | speed=${mirror.speedLabel} | error=${mirror.lastTestError.orEmpty()}"
                }
            )
        )
    )

    private fun mirrorModePayload(args: Map<String, JsonElement>): JsonObject {
        val raw = args["value"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase().orEmpty()
        val mode = runCatching { ReverseDownloadMode.valueOf(raw) }.getOrNull()
            ?: throw ControlException("mode 必须是 OFFICIAL / MIRROR / AUTO", "BAD_ARGS")
        return mirrorPayload(downloadSettings.update { it.copy(mode = mode) })
    }

    private fun mirrorSelectPayload(args: Map<String, JsonElement>): JsonObject {
        val mirrorId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val config = downloadSettings.load()
        if (config.mirrors.none { it.id == mirrorId }) throw ControlException("镜像不存在：$mirrorId", "BAD_ARGS")
        return mirrorPayload(
            downloadSettings.update {
                it.copy(mode = ReverseDownloadMode.MIRROR, selectedMirrorId = mirrorId)
            }
        )
    }

    private fun mirrorFilterPayload(args: Map<String, JsonElement>): JsonObject {
        val raw = args["value"]?.jsonPrimitive?.contentOrNull?.trim()?.uppercase().orEmpty()
        val filter = runCatching { MirrorFilter.valueOf(raw) }.getOrNull()
            ?: throw ControlException("filter 必须是 ALL / FAST / STABLE", "BAD_ARGS")
        return mirrorPayload(downloadSettings.update { it.copy(filter = filter) })
    }

    private fun mirrorTogglePayload(args: Map<String, JsonElement>): JsonObject {
        val mirrorId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val enabled = (args["value"]?.jsonPrimitive?.contentOrNull?.trim() ?: "").toBool()
        val config = downloadSettings.load()
        if (config.mirrors.none { it.id == mirrorId }) throw ControlException("镜像不存在：$mirrorId", "BAD_ARGS")
        return mirrorPayload(
            downloadSettings.update { current ->
                current.copy(
                    mirrors = current.mirrors.map { mirror ->
                        if (mirror.id == mirrorId) mirror.copy(enabled = enabled) else mirror
                    }
                )
            }
        )
    }

    private fun mirrorFallbackPayload(args: Map<String, JsonElement>): JsonObject {
        val enabled = (args["value"]?.jsonPrimitive?.contentOrNull?.trim() ?: "").toBool()
        return mirrorPayload(downloadSettings.update { it.copy(fallbackToOfficial = enabled) })
    }

    private fun requiredPackage(args: Map<String, JsonElement>): String {
        val pkg = args["package"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (pkg.isBlank()) throw ControlException("缺少参数：package", "BAD_ARGS")
        return pkg
    }

    private fun String.toBool(): Boolean = trim().lowercase() in listOf("true", "1", "on", "yes")

    private fun Map<String, JsonElement>.booleanOrNull(key: String): Boolean? =
        this[key]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()?.let { it == "true" || it == "1" }

    private class ControlException(message: String, val code: String) : Exception(message)
}
