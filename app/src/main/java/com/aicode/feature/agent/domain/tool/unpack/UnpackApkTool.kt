package com.aicode.feature.agent.domain.tool.unpack

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.unpack.UnpackDiagnostics
import com.aicode.feature.unpack.UnpackEngine
import com.aicode.feature.unpack.UnpackOutcome
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import javax.inject.Inject

/**
 * 给 Agent 用的脱壳工具：传包名（或 APK 路径）+ 模式，直接返回输出目录与 dex 清单。
 *
 * 模式：
 * - static：取包后提取 classes*.dex（不需要 root；加固包只有壳 dex）
 * - memory：root 读目标进程内存 dump（真脱壳；需要 root 已授权）
 * - auto：有 root 走 memory，没有走 static
 */
class UnpackApkTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val pathMapper: WorkspacePathMapper
) : AgentTool() {

    override val name = "UnpackApk"

    override val description =
        "脱壳 APK：按包名或可读 APK 路径提取 dex。mode=memory 时用 root 扫描目标进程内存（能拿到加固包解密后的业务 dex，" +
            "需 root 已开启；Shizuku 不能替代 Root 读内存；目标未运行会自动拉起）；mode=static 只做静态提取（免 root，加固包无效）；" +
            "默认 auto 有 root 走内存、否则走静态。可读样本由工具自动暂存到私有产物目录，不需要手动 Root 复制整包。返回输出目录与 dex 文件清单。"

    override val capabilities = setOf(ToolCapability.EXECUTE_COMMANDS)
    override val permissionPolicy = ToolPermissionPolicy.ASK
    override val metadata = ToolCatalogMetadata.metadataFor("UnpackApk")

    override val parameters: Map<String, ToolParameter> = mapOf(
        "package" to ToolParameter(
            name = "package",
            type = ParameterType.STRING,
            description = "目标应用包名，例如 com.example.app；与 apkPath 二选一",
            required = false
        ),
        "apkPath" to ToolParameter(
            name = "apkPath",
            type = ParameterType.STRING,
            description = "当前 App 可读的 APK 宿主绝对路径或已授权工作区路径；与 package 二选一，工具自动暂存可读样本",
            required = false
        ),
        "seconds" to ToolParameter(
            name = "seconds",
            type = ParameterType.INTEGER,
            description = "eBPF 采样秒数，默认 20；越长记录的已执行方法越多（指令抽取壳回填更完整），建议 15~60",
            required = false
        ),
        "rounds" to ToolParameter(
            name = "rounds",
            type = ParameterType.INTEGER,
            description = "eBPF 采样轮数 1~3，默认 1。强壳用 2~3 轮：每轮重新挂 uprobe，只增量补新执行的方法",
            required = false
        ),
        "so" to ToolParameter(
            name = "so",
            type = ParameterType.BOOLEAN,
            description = "是否同时 dump native .so（默认 false）。Flutter 应用传 true 可抓 libapp.so，再交给 Dae 分析",
            required = false
        ),
        "soFilter" to ToolParameter(
            name = "soFilter",
            type = ParameterType.STRING,
            description = "so 路径过滤子串，默认 libapp.so；留空表示全部（体积可能很大）",
            required = false
        ),
        "launch" to ToolParameter(
            name = "launch",
            type = ParameterType.BOOLEAN,
            description = "目标未运行时是否自动拉起（默认 true）。只想 dump 当前已在跑的进程就传 false",
            required = false
        ),
        "mode" to ToolParameter(
            name = "mode",
            type = ParameterType.STRING,
            description = "auto | static | memory | ebpf | lsp，默认 auto；ebpf 强制 eBPFDexDumper，lsp 取回 LSPosed 产物",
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
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val pkg = args["package"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val apkPath = args["apkPath"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val mode = args["mode"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
            .ifBlank { "auto" }

        val apks: List<File> = when {
            apkPath.isNotBlank() -> {
                val mapped = runCatching { pathMapper.resolveFile(apkPath) }.getOrNull()
                val file = mapped?.takeIf { it.exists() } ?: File(apkPath)
                if (!file.exists()) {
                    return ToolResult.Error(
                        "文件不存在，或当前应用在无特权状态下无权读取：$apkPath。公共存储中可读 APK 可直接传路径；受保护安装包请先导出可访问副本，或用 Shizuku 在系统允许范围内辅助查询/导出；工具会自动暂存可读样本，不需要手动 Root 复制整包。",
                        code = "FILE_NOT_FOUND"
                    )
                }
                if (!file.canRead()) {
                    return ToolResult.Error(
                        "文件存在但当前应用不可读：$apkPath。请确认公共存储访问授权，或通过系统文件选择器提供副本；其他应用私有目录需要 Shizuku/Root 在系统允许范围内辅助读取。",
                        code = "PERMISSION_DENIED"
                    )
                }
                listOf(file)
            }
            pkg.isNotBlank() -> UnpackEngine.acquireApks(context, pkg)
            else -> return ToolResult.Error("缺少参数：package 或 apkPath", code = "BAD_ARGS")
        }
        if (apks.isEmpty()) {
            return ToolResult.Error(
                "取不到 APK：包不存在，或系统限制读取他人 APK。无 Root/Shizuku 时请先导出可读 APK 副本并传 apkPath；Shizuku 只能辅助系统允许范围内的查询/导出，不能替代 Root 读取进程内存。",
                code = "APK_NOT_FOUND"
            )
        }

        val packers = UnpackEngine.detectPackers(apks)
        val stamp = System.currentTimeMillis()
        val tag = pkg.ifBlank { apks.first().nameWithoutExtension }

        if (mode == "lsp") {
            if (pkg.isBlank()) return ToolResult.Error("mode=lsp 需要 package 参数", code = "BAD_ARGS")
            if (!UnpackEngine.isRootReady()) return ToolResult.Error("取回 LSP 结果需要 root（模块写在目标应用目录）", code = "ROOT_NOT_READY")
            val out = File(context.filesDir, "unpack/$tag/lsp-$stamp")
            val outcome = UnpackEngine.collectLspDumps(context, pkg, out)
            val ext = UnpackEngine.exportToExternal(context, out, "$tag-lsp-$stamp")
            return if (outcome.ok) ToolResult.Success(
                JsonPrimitive(
                    buildString {
                        append("LSP 脱壳结果已取回\n输出目录：${out.absolutePath}\n")
                        if (ext != null) append("外部副本：${ext.absolutePath}\n")
                        append("dex 数量：${outcome.dexFiles.size}\n")
                        outcome.dexFiles.forEach { append("- $it\n") }
                    }
                )
            ) else ToolResult.Partial(
                JsonPrimitive(outcome.detail),
                message = outcome.title
            )
        }

        val useMemory = when (mode) {
            "memory", "ebpf" -> true
            "static" -> false
            else -> pkg.isNotBlank() && UnpackEngine.isRootReady()
        }

        if (useMemory) {
            if (pkg.isBlank()) {
                return ToolResult.Error("mode=memory 需要 package 参数（要按进程 dump）", code = "BAD_ARGS")
            }
            if (!UnpackEngine.isRootReady()) {
                return ToolResult.Error("设备未获得 root，无法读目标进程内存；改用 mode=static", code = "ROOT_NOT_READY")
            }
            val out = File(context.filesDir, "unpack/$tag/memory-$stamp")
            val launch = args["launch"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
                ?.let { it == "true" || it == "1" } ?: true
            val seconds = args["seconds"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 20
            val rounds = (args["rounds"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1).coerceIn(1, 3)
            val dumpSo = args["so"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
                ?.let { it == "true" || it == "1" } ?: false
            val soFilter = args["soFilter"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
                .ifBlank { "libapp.so" }
            val probeMode = args["probeMode"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase().orEmpty()
                .let { if (it == "uprobe" || it == "maps-only") it else "auto" }
            val ebpfMapsFallback = args["ebpfMapsFallback"]?.jsonPrimitive?.contentOrNull?.trim()?.lowercase()
                ?.let { it == "true" || it == "1" } ?: true
            val evidence = packers.flatMap { it.evidence }.joinToString(" ").lowercase()
            val ebpfHints = listOf("libjiagu", "libjiagu_art", "libjiagu_x86", "libprotectclass", "libexec", "libexecmain", "ijiami")
            val preferEbpf = mode == "ebpf" || ebpfHints.any { evidence.contains(it) }
            val memoryDir = java.io.File(context.filesDir, "unpack/$tag/scan-$stamp")
            var outcome: UnpackOutcome
            var engine: String
            if (preferEbpf) {
                outcome = UnpackEngine.rootEbpfDump(
                    context, pkg, out, seconds, launch,
                    rounds = rounds, dumpSo = dumpSo, soFilter = soFilter,
                    probeMode = probeMode, mapsFallback = ebpfMapsFallback
                )
                engine = "eBPF"
                if (!outcome.ok) {
                    outcome = UnpackEngine.rootMemoryDump(context, pkg, memoryDir, launchIfNeeded = false)
                    engine = "内存扫描兜底"
                }
            } else {
                outcome = UnpackEngine.rootMemoryDump(context, pkg, memoryDir, launchIfNeeded = launch)
                engine = "内存扫描"
                if (!outcome.ok) {
                    outcome = UnpackEngine.rootEbpfDump(
                        context, pkg, out, seconds, false,
                        rounds = rounds, dumpSo = dumpSo, soFilter = soFilter,
                        probeMode = probeMode, mapsFallback = ebpfMapsFallback
                    )
                    engine = "eBPF 兜底"
                }
            }
            val diagnostics = UnpackDiagnostics.collect(context, pkg, java.io.File(outcome.outDir ?: out.absolutePath))
            val ext = UnpackEngine.exportToExternal(context, out, "$tag-memory-$stamp")
            return if (outcome.ok) {
                ToolResult.Success(
                    JsonPrimitive(
                        buildString {
                            append("脱壳完成（$engine）\n")
                            append("包名：$pkg\n")
                            append("输出目录：${out.absolutePath}\n")
                            if (ext != null) append("外部副本：${ext.absolutePath}\n")
                            append("dex 数量：${outcome.dexFiles.size}\n")
                            outcome.dexFiles.forEach { append("- $it\n") }
                            if (packers.isNotEmpty()) append("壳特征：${packers.joinToString { it.name }}\n")
                            append("预检状态：").append(diagnostics.statusCode).append("（").append(diagnostics.summary).append("）\n")
                            append(outcome.detail.take(400))
                        }
                    )
                )
            } else {
                ToolResult.Partial(
                    JsonPrimitive(
                        buildString {
                            append("root 内存 dump 未产出 dex。\n")
                            append("预检状态：").append(diagnostics.statusCode).append("（").append(diagnostics.summary).append("）\n")
                            diagnostics.checks.forEach { check ->
                                append(if (check.ok) "✓" else "✗").append(" ").append(check.label)
                                append("：").append(check.detail).append('\n')
                            }
                            append("\n日志：\n").append(outcome.detail.take(800))
                        }
                    ),
                    message = outcome.title
                )
            }
        }

        val out = File(context.filesDir, "unpack/$tag/static-$stamp")
        val dex = UnpackEngine.staticExtract(apks, out)
        val ext = UnpackEngine.exportToExternal(context, out, "$tag-static-$stamp")
        return ToolResult.Success(
            JsonPrimitive(
                buildString {
                    append("静态提取完成（免 root）\n")
                    append("APK：${apks.joinToString { it.name }}\n")
                    append("输出目录：${out.absolutePath}\n")
                    if (ext != null) append("外部副本：${ext.absolutePath}\n")
                    append("dex 数量：${dex.size}\n")
                    dex.forEach { append("- ${it.name} ${it.length() / 1024} KB\n") }
                    if (packers.isNotEmpty()) {
                        append("壳特征：${packers.joinToString { it.name }}\n")
                        append("提示：加固包的静态提取通常只有壳 dex，业务代码需 mode=memory（root）")
                    }
                }
            )
        )
    }
}
