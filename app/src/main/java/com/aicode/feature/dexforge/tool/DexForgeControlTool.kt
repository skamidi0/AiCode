package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.dexforge.domain.DexForgeCatalog
import com.aicode.feature.dexforge.domain.DexForgeEngine
import com.aicode.feature.dexforge.domain.DexForgeSettingsRepository
import com.aicode.feature.reverse.ReverseDownloadSettingsRepository
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.unpack.RuntimeTraceSettingsRepository
import com.aicode.feature.unpack.UnpackEngine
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

    private val mirrorController = DexForgeMirrorController(downloadSettings, mirrorTester)
    private val catalogController = DexForgeCatalogController(context)
    private val targetController = DexForgeTargetController(context)
    private val settingsController = DexForgeSettingsController(context, runtimeTraceSettings)
    private val runtimeController = DexForgeRuntimeController(context, ebpfUpdater)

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

    override val metadata = ToolCatalogMetadata.metadataFor("DexForgeControl")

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
                "inspect", "pids", "listapps", "launch" ->
                    targetController.handle(action, args)
                "settingsget", "settingsset", "tracestatus", "traceset" ->
                    settingsController.handle(action, args)
                "ebpfstatus", "ebpfcheck", "ebpfupdate", "ebpftest", "fridastatus",
                "fridasetup", "terminalruntimes", "terminallaunch" ->
                    runtimeController.handle(action, args, settings)
                "engines", "catalog", "scripts", "scriptcontent", "exportscript", "upstream" ->
                    catalogController.handle(action, args)
                "applypacker" -> applyPackerPayload(args)
                "mirrors", "mirrormode", "mirrorselect", "mirrorfilter", "mirrortoggle",
                "mirrorfallback", "mirroradd", "mirrordelete", "mirrortest", "mirrortestall" ->
                    mirrorController.handle(action, args)
                "denylist" -> denylistPayload(args)
                else -> return ToolResult.Error("未知 action：$action", code = "BAD_ARGS")
            }
            ToolResult.Success(data)
        } catch (e: DexForgeControlException) {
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
                "ebpf" to runtimeController.ebpfStatusPayload(settings),
                "frida" to JsonPrimitive(runtimeController.fridaSummary()),
                "settings" to settingsController.settingsPayload(settings)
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

    private fun applyPackerPayload(args: Map<String, JsonElement>): JsonObject {
        val packerId = args["key"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val entry = DexForgeCatalog.packers.firstOrNull { it.id == packerId }
            ?: throw DexForgeControlException("未知壳库条目：$packerId", "BAD_ARGS")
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
                "settings" to settingsController.settingsPayload(settings)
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

    private fun requiredPackage(args: Map<String, JsonElement>): String {
        return PrivilegedCommandGuard.requirePackage(args["package"]?.jsonPrimitive?.contentOrNull)
    }
}
