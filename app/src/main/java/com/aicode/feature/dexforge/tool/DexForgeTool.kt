package com.aicode.feature.dexforge.tool

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolMetadata
import com.aicode.feature.agent.domain.tool.ToolPagination
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.dexforge.domain.DexForgeEngine
import com.aicode.feature.dexforge.domain.DexForgeRequest
import com.aicode.feature.dexforge.domain.DexForgeRunner
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import javax.inject.Inject

/** Agent 可调用的 DEXFORGE 脱壳入口；手动工作台复用同一个 [DexForgeRunner]。 */
class DexForgeTool @Inject constructor(
    @param:ApplicationContext private val context: Context
) : AgentTool() {

    override val name = "DexForgeDump"

    override val description =
        "DEXFORGE Root 内存/目录 DEX 脱壳运行入口。调用前先用 DexForgeControl 的 help 查看工具目录，再用 status/inspect 确认 Root、eBPF、Frida 和壳特征。" +
            "AUTO 根据壳特征、Root/资产状态和已有产物选择 eBPF uprobe、内存映射或深度扫描，" +
            "eBPFDexDumper 仅在指令抽取特征命中时作为首选候选；frida 检测设备上已存在的 frida-server/CLI/inject 并推送内置脚本；eBPF、Frida 无产物时回退 Root 内存雕刻。" +
            "ebpf/mapping/deep/files/vdex/so/frida 需要 Root；apk 仅为免 Root 备用静态提取，加固样本通常只能拿到壳 DEX，" +
            "不适合作为主力脱壳。返回输出目录、DEX/SO 文件清单、SHA-256、壳特征与运行日志。目标应是自己拥有或已授权的样本。"

    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK

    override val metadata: ToolMetadata = ToolMetadata(
        group = "reverse-unpacking",
        summary = "运行 DEXFORGE 脱壳：按 AUTO 或指定引擎产出 DEX/SO、壳特征、输出目录和日志。",
        prerequisites = listOf(
            "内存、eBPF、Frida 通道需要 Root；apk 静态提取免 Root，但加固样本通常只有壳 DEX。",
            "调用前先用 DexForgeControl 的 status/inspect 确认 Root、eBPF、Frida 和壳特征。"
        ),
        exampleInput = mapOf("package" to "com.example.app", "engine" to "auto"),
        outputFields = listOf("outDir", "exportedDir", "dexFiles", "soFiles", "packers", "detail"),
        relatedTools = listOf("DexForgeControl", "UnpackDiagnose", "RuntimeTrace", "ReverseTriage")
    )

    override val parameters: Map<String, ToolParameter> = mapOf(
        "package" to ToolParameter(
            name = "package",
            type = ParameterType.STRING,
            description = "目标应用包名，例如 com.example.app",
            required = true
        ),
        "engine" to ToolParameter(
            name = "engine",
            type = ParameterType.STRING,
            description = "auto | ebpf | mapping | deep | files | vdex | apk | so | frida；auto 按壳特征和运行状态选择 ebpf/mapping/deep，apk 是备用静态提取，frida 需要设备已有客户端，默认 auto",
            required = false
        ),
        "fridaScript" to ToolParameter(
            name = "fridaScript",
            type = ParameterType.STRING,
            description = "Frida 脚本文件名：01_universal_dexdump.js（默认）、02_loader_hook.js、03_packer_360.js、04_so_dump.js、05_antidetect.js、06_vendor_stub.js",
            required = false
        ),
        "waitSeconds" to ToolParameter(
            name = "waitSeconds",
            type = ParameterType.INTEGER,
            description = "启动后等待壳解密的秒数，默认 8，范围 1~60",
            required = false
        ),
        "rounds" to ToolParameter(
            name = "rounds",
            type = ParameterType.INTEGER,
            description = "内存扫描轮数 1~3，默认 1",
            required = false
        ),
        "launch" to ToolParameter(
            name = "launch",
            type = ParameterType.BOOLEAN,
            description = "目标未运行时是否自动拉起，默认 true",
            required = false
        ),
        "export" to ToolParameter(
            name = "export",
            type = ParameterType.BOOLEAN,
            description = "是否复制产物到应用外部私有目录，默认 true",
            required = false
        ),
        "dumpSo" to ToolParameter(
            name = "dumpSo",
            type = ParameterType.BOOLEAN,
            description = "是否同时转储 native .so，默认 false",
            required = false
        ),
        "maxScanMb" to ToolParameter(
            name = "maxScanMb",
            type = ParameterType.INTEGER,
            description = "单次内存扫描上限 MB，默认 128，范围 16~1024",
            required = false
        ),
        "includeSystemApps" to ToolParameter(
            name = "includeSystemApps",
            type = ParameterType.BOOLEAN,
            description = "枚举应用列表时是否包含系统应用，默认 false",
            required = false
        ),
        "strongCapture" to ToolParameter(
            name = "strongCapture",
            type = ParameterType.BOOLEAN,
            description = "内存扫描是否启用强力捕获，默认 true",
            required = false
        ),
        "pollIntervalMs" to ToolParameter(
            name = "pollIntervalMs",
            type = ParameterType.INTEGER,
            description = "多轮扫描之间的等待间隔毫秒，默认 800，范围 0~10000",
            required = false
        ),
        "soFilter" to ToolParameter(
            name = "soFilter",
            type = ParameterType.STRING,
            description = "eBPF dumpso 的 SO 名称过滤，默认 libapp.so；留空表示不过滤",
            required = false
        ),
        "probeMode" to ToolParameter(
            name = "probeMode",
            type = ParameterType.STRING,
            description = "eBPF 探测模式：auto（默认）、uprobe、maps-only；内核不支持 uprobe 时可切 maps-only",
            required = false
        ),
        "ebpfMapsFallback" to ToolParameter(
            name = "ebpfMapsFallback",
            type = ParameterType.BOOLEAN,
            description = "eBPF uprobe 无产物时是否回退 maps-only，默认 true",
            required = false
        ),
        "offset" to ToolParameter(
            name = "offset",
            type = ParameterType.INTEGER,
            description = "产物列表分页起始偏移，默认 0",
            required = false
        ),
        "limit" to ToolParameter(
            name = "limit",
            type = ParameterType.INTEGER,
            description = "产物列表分页条数，默认 50，最大 200",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val pkg = args["package"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (pkg.isBlank()) return ToolResult.Error("缺少参数：package", code = "BAD_ARGS")

        val engine = DexForgeEngine.fromId(args["engine"]?.jsonPrimitive?.contentOrNull)
        val request = DexForgeRequest(
            packageName = pkg,
            engine = engine,
            waitSeconds = args.intOrNull("waitSeconds") ?: 8,
            rounds = (args.intOrNull("rounds") ?: 1).coerceIn(1, 3),
            launchIfNeeded = args.booleanOrNull("launch") ?: true,
            export = args.booleanOrNull("export") ?: true,
            dumpSo = args.booleanOrNull("dumpSo") ?: false,
            maxScanMb = (args.intOrNull("maxScanMb") ?: 128).coerceIn(16, 1024),
            includeSystemApps = args.booleanOrNull("includeSystemApps") ?: false,
            strongCapture = args.booleanOrNull("strongCapture") ?: true,
            pollIntervalMs = (args.intOrNull("pollIntervalMs") ?: 800).coerceIn(0, 10_000),
            fridaScript = args["fridaScript"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty(),
            soFilter = args["soFilter"]?.jsonPrimitive?.contentOrNull?.trim() ?: "libapp.so",
            probeMode = normalizeProbeMode(args["probeMode"]?.jsonPrimitive?.contentOrNull),
            ebpfMapsFallback = args.booleanOrNull("ebpfMapsFallback") ?: true
        )

        val result = DexForgeRunner.run(context, request)
        if (!result.ok && !result.rootReady && engine.rootRequired) {
            return ToolResult.Error(result.detail, code = "ROOT_NOT_READY")
        }
        if (!result.ok) {
            return ToolResult.Partial(
                JsonPrimitive(formatResult(result, args)),
                message = result.title
            )
        }
        return ToolResult.Success(JsonPrimitive(formatResult(result, args)))
    }

    private fun formatResult(
        result: com.aicode.feature.dexforge.domain.DexForgeResult,
        args: Map<String, JsonElement>
    ): String = buildString {
        appendLine("DEXFORGE 脱壳完成")
        appendLine("引擎：${result.engineLabel}")
        if (result.selectionReason.isNotBlank()) {
            appendLine("选路：${result.selectedEngineId.ifBlank { result.engineLabel }} · ${result.selectionReason}")
        }
        appendLine("Root：${if (result.rootReady) "已就绪" else "未使用/未就绪"}")
        result.outDir?.let { appendLine("输出目录：$it") }
        result.exportedDir?.let { appendLine("外部副本：$it") }
        result.fridaEnv?.let { appendLine("Frida：${it.summary}") }
        appendPagedFiles("DEX", result.dexFiles, args) {
            "- ${it.relativePath} | ${it.sizeBytes / 1024} KB | ${it.sha256.take(16)}…"
        }
        appendPagedFiles("SO", result.soFiles, args) {
            "- ${it.relativePath} | ${it.sizeBytes / 1024} KB"
        }
        if (result.packers.isNotEmpty()) {
            appendLine("壳特征：${result.packers.joinToString { it.name }}")
        }
        val (logText, logPagination) = ToolPagination.paginate(result.logs, args) { it }
        if (result.logs.isNotEmpty()) {
            appendLine("日志分页：$logPagination")
            appendLine(logText)
        }
        appendLine()
        append(result.detail.take(1_200))
    }

    private fun StringBuilder.appendPagedFiles(
        label: String,
        files: List<com.aicode.feature.dexforge.domain.DexForgeFileInfo>,
        args: Map<String, JsonElement>,
        line: (com.aicode.feature.dexforge.domain.DexForgeFileInfo) -> String
    ) {
        if (files.isEmpty()) return
        val (text, pagination) = ToolPagination.paginate(files, args, line)
        appendLine("$label 分页：$pagination")
        appendLine(text)
    }

    private fun Map<String, JsonElement>.intOrNull(key: String): Int? =
        this[key]?.jsonPrimitive?.contentOrNull?.toIntOrNull()

    private fun Map<String, JsonElement>.booleanOrNull(key: String): Boolean? =
        this[key]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
            ?.let { it == "true" || it == "1" }

    private fun normalizeProbeMode(value: String?): String {
        val mode = value?.trim()?.lowercase().orEmpty()
        return if (mode == "uprobe" || mode == "maps-only") mode else "auto"
    }
}
