package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.agent.domain.tool.ToolMetadata
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolPagination
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.dexforge.domain.DexForgeCatalog
import com.aicode.feature.dexforge.domain.DexForgeEbpfEngine
import com.aicode.feature.dexforge.domain.DexForgeEngine
import com.aicode.feature.dexforge.domain.DexForgeFridaEngine
import com.aicode.feature.dexforge.domain.DexForgeRunner
import com.aicode.feature.dexforge.domain.DexForgeSettingsRepository
import com.aicode.feature.dexforge.domain.DexForgeTerminalRuntimes
import com.aicode.feature.dexforge.domain.DexForgeUpstreamChecker
import com.aicode.feature.reverse.MirrorChannel
import com.aicode.feature.reverse.MirrorFilter
import com.aicode.feature.reverse.ReverseDownloadConfig
import com.aicode.feature.reverse.ReverseDownloadMode
import com.aicode.feature.reverse.ReverseDownloadSettingsRepository
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.unpack.RuntimeTraceSettingsRepository
import com.aicode.feature.unpack.UnpackEngine
import com.aicode.feature.unpack.UnpackToolCatalog
import com.aicode.feature.unpack.UnpackToolUpdater
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import javax.inject.Inject

/**
 * DEXFORGE / eBPFDexDumper 的 Agent 控制面：运行参数由 [DexForgeTool] 传入，
 * 本工具负责状态查询、目标预检、应用启动、本地默认设置、壳库推荐、Frida 环境与 eBPF 版本更新。
 */
class DexForgeControlTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val ebpfUpdater: UnpackToolUpdater,
    private val downloadSettings: ReverseDownloadSettingsRepository,
    private val runtimeTraceSettings: RuntimeTraceSettingsRepository,
    private val mirrorTester: ReverseToolsInstaller
) : AgentTool() {

    override val name = "DexForgeControl"

    override val description =
        "DEXFORGE 与 eBPFDexDumper 全量控制工具。不知道工具用途或调用顺序时，先调 action=help 获取逆向脱壳工具目录、前置条件和推荐流程。" +
            "status 查看 Root/eBPF/Frida/设置状态；inspect/pids 预检目标壳特征与进程；" +
            "listApps 枚举应用；launch 拉起目标；settingsGet/settingsSet 读写本地默认参数；ebpfStatus/ebpfCheck/ebpfUpdate/ebpfTest 查看、更新并自检 eBPF 二进制；" +
            "fridaStatus/fridaSetup/terminalRuntimes/terminalLaunch 检测、部署并启动 Frida 与终端宿主；engines/catalog/applyPacker/scripts/scriptContent/exportScript 返回引擎目录、壳库推荐与脚本；upstream 检查 DEXFORGE 上游；" +
            "traceStatus/traceSet 开关 Binder trace、网络记录器和 DEX 类模型；" +
            "mirrors/mirrorMode/mirrorSelect/mirrorFilter/mirrorToggle/mirrorFallback/mirrorAdd/mirrorDelete/mirrorTest/mirrorTestAll 控制逆向工具与 eBPF 二进制下载线路；denylist 操作 Magisk DenyList。运行脱壳仍使用 DexForgeDump。"

    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK

    override val metadata: ToolMetadata = ToolMetadata(
        group = "reverse-unpacking",
        summary = "DEXFORGE/eBPFDexDumper 控制面：状态、目标预检、本地参数、eBPF、Frida、终端、壳库脚本、trace 开关、镜像线路和 DenyList。",
        prerequisites = listOf(
            "预检、设置和目录查询可免 Root；内存、eBPF、Frida 运行通道需要 Root。",
            "运行脱壳使用 DexForgeDump；本工具不直接转储 DEX。"
        ),
        exampleInput = mapOf("action" to "status"),
        outputFields = listOf("rootReady", "ebpf", "frida", "settings", "pagination"),
        relatedTools = listOf("DexForgeDump", "UnpackDiagnose", "ReverseTriage", "RuntimeTrace")
    )

    private companion object {
        val ACTIONS = listOf(
            "help", "status", "inspect", "pids", "listApps", "launch", "settingsGet", "settingsSet",
            "ebpfStatus", "ebpfCheck", "ebpfUpdate", "ebpfTest", "fridaStatus", "fridaSetup",
            "terminalRuntimes", "terminalLaunch", "engines", "catalog", "applyPacker", "scripts",
            "scriptContent", "exportScript", "upstream", "traceStatus", "traceSet", "mirrors",
            "mirrorMode", "mirrorSelect", "mirrorFilter", "mirrorToggle", "mirrorFallback",
            "mirrorAdd", "mirrorDelete", "mirrorTest", "mirrorTestAll", "denylist"
        )
    }

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "控制动作；先调 help 获取工具目录、前置条件和推荐流程",
            required = true,
            enum = ACTIONS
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
            description = "settingsSet 的字符串值；布尔传 true/false，数字传十进制；mirrorAdd 时作为镜像地址模板",
            required = false
        ),
        "name" to ToolParameter(
            name = "name",
            type = ParameterType.STRING,
            description = "mirrorAdd 的镜像名称；也可用 key 传入",
            required = false
        ),
        "urlTemplate" to ToolParameter(
            name = "urlTemplate",
            type = ParameterType.STRING,
            description = "mirrorAdd 的镜像 URL 模板，支持 {url} 或 {url_no_scheme}",
            required = false
        ),
        "channel" to ToolParameter(
            name = "channel",
            type = ParameterType.STRING,
            description = "mirrorAdd 的通道：FAST 或 STABLE，默认 FAST",
            required = false
        ),
        "apiCapable" to ToolParameter(
            name = "apiCapable",
            type = ParameterType.BOOLEAN,
            description = "mirrorAdd 的镜像是否能代理 api.github.com；纯下载镜像传 false，默认 true",
            required = false
        ),
        "offset" to ToolParameter(
            name = "offset",
            type = ParameterType.INTEGER,
            description = "列表分页起始偏移，默认 0",
            required = false
        ),
        "limit" to ToolParameter(
            name = "limit",
            type = ParameterType.INTEGER,
            description = "列表分页条数，默认 50，最大 200",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val action = args["action"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
        val settings = DexForgeSettingsRepository(context)
        return try {
            val data = when (action) {
                "help", "toolcatalog" -> toolCatalogPayload()
                "status" -> statusPayload(settings)
                "inspect" -> {
                    val pkg = requiredPackage(args)
                    targetPayload(DexForgeRunner.inspectTarget(context, pkg))
                }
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
                "settingsget" -> settingsPayload(settings)
                "settingsset" -> setSetting(settings, args)
                "ebpfstatus" -> ebpfStatusPayload(settings)
                "ebpfcheck" -> ebpfCheckPayload()
                "ebpfupdate" -> ebpfUpdatePayload()
                "ebpftest" -> ebpfTestPayload()
                "fridastatus" -> JsonObject(
                    mapOf("frida" to JsonPrimitive(DexForgeRunner.detectFridaEnv().summary))
                )
                "fridasetup" -> fridaSetupPayload()
                "terminalruntimes" -> terminalPayload(args)
                "terminallaunch" -> terminalLaunchPayload(args)
                "engines" -> enginesPayload()
                "catalog" -> catalogPayload()
                "applypacker" -> applyPackerPayload(args)
                "scripts" -> scriptsPayload(args)
                "scriptcontent" -> scriptContentPayload(args)
                "exportscript" -> exportScriptPayload(args)
                "upstream" -> upstreamPayload()
                "tracestatus" -> traceSettingsPayload()
                "traceset" -> traceSetPayload(args)
                "mirrors" -> mirrorPayload(args = args)
                "mirrormode" -> mirrorModePayload(args)
                "mirrorselect" -> mirrorSelectPayload(args)
                "mirrorfilter" -> mirrorFilterPayload(args)
                "mirrortoggle" -> mirrorTogglePayload(args)
                "mirrorfallback" -> mirrorFallbackPayload(args)
                "mirroradd" -> mirrorAddPayload(args)
                "mirrordelete" -> mirrorDeletePayload(args)
                "mirrortest" -> mirrorTestPayload(args)
                "mirrortestall" -> mirrorTestAllPayload()
                "denylist" -> denylistPayload(args)
                else -> return ToolResult.Error("未知 action：$action", code = "BAD_ARGS")
            }
            ToolResult.Success(data)
        } catch (e: ControlException) {
            ToolResult.Error(e.message ?: "DEXFORGE 控制操作失败", code = e.code)
        } catch (e: IllegalArgumentException) {
            ToolResult.Error(e.message ?: "DEXFORGE 参数无效", code = PrivilegedCommandGuard.errorCode(e))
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

    private fun toolCatalogPayload(): JsonObject {
        val entries = listOf(
            Triple("DexForgeControl", "DEXFORGE/eBPF 控制面：状态、目标预检、本地设置、eBPF 版本/自检、Frida/终端、引擎与壳库、脚本、上游、trace 开关、镜像线路、DenyList", "预检和设置可免 Root；内存/eBPF/Frida 运行通道需要 Root"),
            Triple("DexForgeDump", "运行 DEXFORGE 脱壳：按 AUTO 或指定引擎产出 DEX/SO、壳特征、输出目录和日志", "运行内存/eBPF/Frida 通道需要 Root；apk 静态提取免 Root 但加固包通常只有壳 DEX"),
            Triple("UnpackApk", "旧版脱壳链路：static/memory/ebpf/lsp/auto，作为 DEXFORGE 不适用或需要 LSPosed 产物时的备用入口", "memory/ebpf/lsp 需要 Root；static 免 Root"),
            Triple("UnpackDiagnose", "脱壳预检：Root/通道可用性、壳特征和诊断结论，先判断哪条链路可行", "Root 相关通道检测需要 Root；静态预检可免 Root"),
            Triple("ReverseTriage", "APK/XAPK/APKS/APKM 静态预检：框架、Manifest、端点、密钥、引用、关系线索和可选 DEX 类模型", "只需可读样本；DEX 类模型开关由 Control traceSet 控制"),
            Triple("RuntimeTrace", "Binder/IPC trace 与 loopback 网络连接记录；只记录元数据，不解密 HTTPS", "Binder trace 需要 Root；网络记录器按开关运行"),
            Triple("R2", "容器内 radare2：反汇编、交叉引用、二进制/DEX/SO 分析", "依赖逆向工具链安装；输入为脱壳产物或可读样本路径"),
            Triple("DexSql", "容器内 DexSQL：DEX 结构、类/方法/字段查询", "依赖逆向工具链安装；输入为脱壳产物路径"),
            Triple("Dae", "Flutter/Dart 产物分析：libapp.so、快照和 Dart 线索", "依赖逆向工具链安装；输入为 SO 或 Flutter 产物目录"),
            Triple("Ddc", "DEX 结构与反编译辅助分析", "依赖逆向工具链安装；输入为 DEX 产物路径"),
            Triple("DexFinder", "DEX/方法定位与产物检索", "依赖逆向工具链安装；输入为脱壳产物目录"),
            Triple("Root", "以 uid 0 执行宿主 shell：特权目录、进程内存和 eBPF/Frida 运行通道", "需要设备已 Root 并授权；不是 Shizuku 的替代"),
            Triple("Shizuku", "shell 身份辅助查询/导出系统允许范围内的安装包或命令", "不能替代 Root 读取进程内存；需要 Shizuku 授权")
        )
        val flow = listOf(
            "1. DexForgeControl：status 查看 Root/eBPF/Frida/设置，listApps 找包，inspect 看壳特征与进程。",
            "2. 需要 eBPF 时先 ebpfStatus/ebpfCheck/ebpfUpdate/ebpfTest；需要 Frida 时先 fridaStatus/fridaSetup；需要运行时观察时用 traceSet 打开 Binder/网络/DEX 模型开关。",
            "3. DexForgeDump 传入包名、engine 和采样/扫描参数执行脱壳；AUTO 会按壳特征、Root/资产状态和已有产物选路。",
            "4. DEXFORGE 不适用或需要旧链路/LSPosed 产物时，再用 UnpackApk；UnpackDiagnose 用于判断通道为何不可用。",
            "5. 脱壳前后用 ReverseTriage 收集静态线索，用 RuntimeTrace 收集 Binder/网络运行时线索。",
            "6. 对产出的 DEX/SO 用 R2、DexSql、Dae、Ddc、DexFinder 做后续反编译和定位。"
        )
        return JsonObject(
            mapOf(
                "toolCount" to JsonPrimitive(entries.size),
                "tools" to JsonPrimitive(
                    entries.joinToString("\n") { (name, purpose, prerequisite) ->
                        "$name | 用途：$purpose | 前置：$prerequisite"
                    }
                ),
                "recommendedFlow" to JsonPrimitive(flow.joinToString("\n"))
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
                else -> throw ControlException("不支持的运行时开关：$key", "BAD_ARGS")
            }
        }
        return traceSettingsPayload()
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

    private fun enginesPayload(): JsonObject = JsonObject(
        mapOf(
            "engines" to JsonPrimitive(
                DexForgeEngine.entries.joinToString("\n") { engine ->
                    "${engine.id} | ${engine.label} | root=${engine.rootRequired} | launch=${engine.needsLaunch} | ${engine.description}"
                }
            )
        )
    )

    private fun catalogPayload(): JsonObject = JsonObject(
        mapOf(
            "packers" to JsonPrimitive(
                DexForgeCatalog.packers.joinToString("\n") { entry ->
                    buildString {
                        append("${entry.id} | ${entry.vendor} | alias=${entry.alias}")
                        append(" | difficulty=${entry.difficulty} | enterprise=${entry.enterprise}")
                        append(" | engine=${entry.engineId} | script=${entry.script} | waitBonusSec=${entry.waitBonusSec}")
                        append(" | chain=${entry.chain.joinToString("→")}")
                        append(" | protections=${entry.protections.joinToString(",")}")
                        append(" | dexLocation=${entry.dexLocation}")
                        append(" | evidence=${entry.evidence.joinToString(",")}")
                        append(" | note=${entry.note}")
                    }
                }
            )
        )
    )

    private fun applyPackerPayload(args: Map<String, JsonElement>): JsonObject {
        val packerId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val entry = DexForgeCatalog.packers.firstOrNull { it.id == packerId }
            ?: throw ControlException("未知壳库条目：$packerId", "BAD_ARGS")
        val settings = DexForgeSettingsRepository(context)
        settings.engine = entry.engineId
        settings.fridaScript = entry.script
        settings.waitSeconds = (settings.waitSeconds + entry.waitBonusSec).coerceIn(1, 60)
        if (entry.engineId == DexForgeEngine.DEEP.id || entry.engineId == DexForgeEngine.SO.id) {
            settings.rounds = maxOf(settings.rounds, 2)
        }
        return JsonObject(
            mapOf(
                "applied" to JsonPrimitive(true),
                "packerId" to JsonPrimitive(entry.id),
                "vendor" to JsonPrimitive(entry.vendor),
                "settings" to settingsPayload(settings)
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
            ?: throw ControlException("未知终端宿主：$runtimeId", "BAD_ARGS")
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

    private fun scriptsPayload(args: Map<String, JsonElement>): JsonObject {
        val (text, pagination) = ToolPagination.paginate(DexForgeCatalog.scripts, args) { script ->
            "${script.name} | ${script.title} | ${script.tag} | ${script.summary}"
        }
        return JsonObject(mapOf("scripts" to JsonPrimitive(text), "pagination" to pagination))
    }

    private fun scriptContentPayload(args: Map<String, JsonElement>): JsonObject {
        val name = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name !in DexForgeFridaEngine.SCRIPT_NAMES) throw ControlException("未知 Frida 脚本：$name", "BAD_ARGS")
        val entry = DexForgeCatalog.scripts.firstOrNull { it.name == name }
        val content = context.assets.open("dexforge/scripts/$name").bufferedReader().use { it.readText() }
        return JsonObject(
            mapOf(
                "name" to JsonPrimitive(name),
                "title" to JsonPrimitive(entry?.title.orEmpty()),
                "tag" to JsonPrimitive(entry?.tag.orEmpty()),
                "summary" to JsonPrimitive(entry?.summary.orEmpty()),
                "content" to JsonPrimitive(content)
            )
        )
    }

    private suspend fun exportScriptPayload(args: Map<String, JsonElement>): JsonObject {
        val name = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (name !in DexForgeFridaEngine.SCRIPT_NAMES) throw ControlException("未知 Frida 脚本：$name", "BAD_ARGS")
        val scriptDir = File(context.filesDir, "dexforge/scripts")
        scriptDir.mkdirs()
        val target = File(scriptDir, name)
        context.assets.open("dexforge/scripts/$name").use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        val exported = UnpackEngine.exportToExternal(context, scriptDir, "dexforge-scripts")
        return JsonObject(
            mapOf(
                "name" to JsonPrimitive(name),
                "localPath" to JsonPrimitive(target.absolutePath),
                "externalPath" to JsonPrimitive(exported?.let { File(it, name).absolutePath }.orEmpty())
            )
        )
    }

    private suspend fun upstreamPayload(): JsonObject {
        val result = DexForgeUpstreamChecker.check()
        return JsonObject(
            mapOf(
                "checked" to JsonPrimitive(result.checked),
                "hasUpdate" to JsonPrimitive(result.hasUpdate),
                "latestCommit" to JsonPrimitive(result.latestCommit),
                "localCommit" to JsonPrimitive(result.localCommit),
                "commitChanged" to JsonPrimitive(result.commitChanged),
                "commitMessage" to JsonPrimitive(result.commitMessage),
                "commitAuthor" to JsonPrimitive(result.commitAuthor),
                "commitDate" to JsonPrimitive(result.commitDate),
                "commitUrl" to JsonPrimitive(result.commitUrl),
                "repoUrl" to JsonPrimitive(result.repoUrl),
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
        val timeoutMs = PrivilegedCommandGuard.resolveTimeoutMs(args)
        val output = PrivilegedCommandGuard.runRoot(
            action = "denylist",
            pkg = pkg,
            command = "magisk --denylist $verb $pkg",
            timeoutMs = timeoutMs,
            description = "Magisk DenyList 更新"
        )
        return JsonObject(
            mapOf(
                "verb" to JsonPrimitive(verb),
                "package" to JsonPrimitive(pkg),
                "exitCode" to JsonPrimitive(output.exitCode),
                "output" to JsonPrimitive(output.output.take(1_200).ifBlank { "无输出" })
            )
        )
    }

    private fun mirrorPayload(
        config: com.aicode.feature.reverse.ReverseDownloadConfig = downloadSettings.load(),
        args: Map<String, JsonElement> = emptyMap()
    ): JsonObject {
        val (text, pagination) = ToolPagination.paginate(config.mirrors, args) { mirror ->
            val selected = mirror.id == config.selectedMirrorId
            "${mirror.id} | ${mirror.name} | channel=${mirror.channel.name} | enabled=${mirror.enabled} | apiCapable=${mirror.apiCapable} | selected=$selected | speed=${mirror.speedLabel} | error=${mirror.lastTestError.orEmpty()}"
        }
        return JsonObject(
            mapOf(
                "mode" to JsonPrimitive(config.mode.name),
                "filter" to JsonPrimitive(config.filter.name),
                "selectedMirrorId" to JsonPrimitive(config.selectedMirrorId.orEmpty()),
                "fallbackToOfficial" to JsonPrimitive(config.fallbackToOfficial),
                "mirrors" to JsonPrimitive(text),
                "pagination" to pagination
            )
        )
    }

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

    private fun mirrorAddPayload(args: Map<String, JsonElement>): JsonObject {
        val name = args["name"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val template = args["urlTemplate"]?.jsonPrimitive?.contentOrNull?.trim()
            ?: args["value"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val channelRaw = args["channel"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty().uppercase()
        val channel = runCatching { MirrorChannel.valueOf(channelRaw) }.getOrDefault(MirrorChannel.FAST)
        val apiCapable = args["apiCapable"]?.jsonPrimitive?.contentOrNull?.trim()
            ?.let { it.toBool() } ?: true
        if (name.isBlank()) throw ControlException("镜像名称不能为空", "BAD_ARGS")
        if (!template.startsWith("http://") && !template.startsWith("https://")) {
            throw ControlException("镜像地址必须以 http:// 或 https:// 开头", "BAD_ARGS")
        }
        val mirror = ReverseDownloadConfig.newMirror(name, template, channel).copy(apiCapable = apiCapable)
        return mirrorPayload(
            downloadSettings.update { old ->
                old.copy(
                    mirrors = old.mirrors + mirror,
                    selectedMirrorId = old.selectedMirrorId ?: mirror.id
                )
            }
        )
    }

    private fun mirrorDeletePayload(args: Map<String, JsonElement>): JsonObject {
        val mirrorId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (downloadSettings.load().mirrors.none { it.id == mirrorId }) {
            throw ControlException("镜像不存在：$mirrorId", "BAD_ARGS")
        }
        return mirrorPayload(
            downloadSettings.update { old ->
                val next = old.mirrors.filterNot { it.id == mirrorId }
                old.copy(
                    mirrors = next,
                    selectedMirrorId = old.selectedMirrorId?.takeIf { selected -> next.any { it.id == selected } }
                        ?: next.firstOrNull()?.id
                )
            }
        )
    }

    private suspend fun mirrorTestPayload(args: Map<String, JsonElement>): JsonObject {
        val mirrorId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val source = downloadSettings.load().mirrors.firstOrNull { it.id == mirrorId }
            ?: throw ControlException("镜像不存在：$mirrorId", "BAD_ARGS")
        val tested = mirrorTester.testMirrors(listOf(source)) { }.firstOrNull() ?: source
        val updated = downloadSettings.update { old ->
            old.copy(mirrors = old.mirrors.map { mirror -> if (mirror.id == mirrorId) tested else mirror })
        }
        return mirrorPayload(updated)
    }

    private suspend fun mirrorTestAllPayload(): JsonObject {
        val config = downloadSettings.load()
        val tested = mirrorTester.testMirrors(config.mirrors) { }
        val updated = downloadSettings.update { old -> old.copy(mirrors = tested) }
        return mirrorPayload(updated)
    }

    private fun requiredPackage(args: Map<String, JsonElement>): String {
        return PrivilegedCommandGuard.requirePackage(args["package"]?.jsonPrimitive?.contentOrNull)
    }

    private fun String.toBool(): Boolean = trim().lowercase() in listOf("true", "1", "on", "yes")

    private fun Map<String, JsonElement>.booleanOrNull(key: String): Boolean? =
        this[key]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()?.let { it == "true" || it == "1" }

    private class ControlException(message: String, val code: String) : Exception(message)
}
