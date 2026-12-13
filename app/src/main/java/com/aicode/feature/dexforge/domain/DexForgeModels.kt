package com.aicode.feature.dexforge.domain

import java.io.File

/**
 * DEXFORGE 接入 AiCode 后的领域模型。
 *
 * Root 内存 maps 雕刻为主；APK 静态提取只是免 Root 备用通道。Frida 客户端检测、脚本推送与注入在设备已有客户端时执行，无产物回退内存雕刻。
 */
enum class DexForgeEngine(
    val id: String,
    val label: String,
    val rootRequired: Boolean,
    val needsLaunch: Boolean,
    val description: String
) {
    AUTO(
        "auto", "智能一键", true, true,
        "按壳特征、Root/资产状态和产物结果选择 eBPF、内存映射、深度匿名内存、私有目录与 VDEX/OAT，直到取得可用 DEX。"
    ),
    MAPPING(
        "mapping", "内存映射扫描", true, true,
        "冻结目标进程，遍历 DEX、Dalvik、memfd 等映射段，镜像后雕刻并修复 DEX 头。"
    ),
    DEEP(
        "deep", "深度内存扫描", true, true,
        "在映射段之外扫描可读匿名内存，抓取壳在运行时解密出来的隐藏 DEX。"
    ),
    FILES(
        "files", "私有目录扫描", true, false,
        "递归应用私有目录与安装目录，复制壳解密后落盘的 DEX、VDEX、ODEX。"
    ),
    VDEX(
        "vdex", "VDEX / OAT 提取", true, false,
        "读取 ART 编译产物 base.vdex、base.odex 等运行时文件。"
    ),
    APK(
        "apk", "备用静态提取", false, false,
        "解包原始 classes*.dex；加固样本通常只能拿到壳 DEX，不适合作为主力脱壳。"
    ),
    SO(
        "so", "加固 SO 转储", true, true,
        "复制 APK 内和运行时映射到的 native .so，供 IDA 等原生分析。"
    ),
    FRIDA(
        "frida", "Frida 脚本", true, true,
        "检测 frida-server / CLI / frida-inject，推送内置脚本并 Hook ClassLoader；Frida 客户端不可用时回退 Root 内存引擎。"
    ),
    EBPF(
        "ebpf", "eBPF uprobe 采样", true, true,
        "复用 eBPFDexDumper：挂 ART uprobe 记录已执行方法并回填 DEX code_item；attach 失败或无产物时可回退 maps-only 与内存扫描。"
    );

    companion object {
        fun fromId(value: String?): DexForgeEngine {
            val normalized = value?.trim()?.lowercase().orEmpty()
            return entries.firstOrNull { it.id == normalized } ?: AUTO
        }
    }
}

data class DexForgeAppInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val apkPath: String,
    val isSystem: Boolean
)

data class DexForgeTargetStatus(
    val app: DexForgeAppInfo? = null,
    val pids: List<Int> = emptyList(),
    val packers: List<DexForgePackerHit> = emptyList(),
    val apkCount: Int = 0
)

data class DexForgePackerHit(
    val name: String,
    val evidence: List<String>
)

data class DexForgeFileInfo(
    val relativePath: String,
    val name: String,
    val sizeBytes: Long,
    val sha256: String,
    val source: String
)

data class DexForgeRequest(
    val packageName: String,
    val engine: DexForgeEngine = DexForgeEngine.AUTO,
    val waitSeconds: Int = 8,
    val rounds: Int = 1,
    val launchIfNeeded: Boolean = true,
    val export: Boolean = true,
    val dumpSo: Boolean = false,
    val maxScanMb: Int = 128,
    val includeSystemApps: Boolean = false,
    val fridaScript: String = "01_universal_dexdump.js",
    val strongCapture: Boolean = true,
    val pollIntervalMs: Int = 800,
    val soFilter: String = "libapp.so",
    val probeMode: String = "auto",
    val ebpfMapsFallback: Boolean = true
)

data class DexForgeFridaEnv(
    val serverPath: String = "",
    val cliPath: String = "",
    val injectPath: String = "",
    val running: Boolean = false,
    val version: String = "",
    val hostPythonPath: String = "",
    val hostVersion: String = ""
) {
    val hasServer: Boolean get() = serverPath.isNotBlank()
    val hasCli: Boolean get() = cliPath.isNotBlank()
    val hasInject: Boolean get() = injectPath.isNotBlank()
    val hasHost: Boolean get() = hostPythonPath.isNotBlank() && hostVersion.isNotBlank()
    val usable: Boolean get() = hasServer && (hasCli || hasInject || hasHost)

    val summary: String
        get() = buildString {
            if (!hasServer && !hasCli && !hasInject && !hasHost) {
                append("未安装 Frida 环境")
                return@buildString
            }
            append(if (hasServer) "server ✓" else "server ✗")
            append(" · ")
            append(when {
                hasCli -> "cli ✓"
                hasInject -> "inject ✓"
                else -> "cli ✗"
            })
            append(" · ")
            append(if (hasHost) "host ✓" else "host ✗")
            if (running) append(" · 运行中")
            if (version.isNotBlank()) append(" · ").append(version)
            if (hostVersion.isNotBlank()) append(" · py-host ").append(hostVersion)
        }
}

data class DexForgeResult(
    val ok: Boolean,
    val title: String,
    val detail: String,
    val outDir: String? = null,
    val dexFiles: List<DexForgeFileInfo> = emptyList(),
    val soFiles: List<DexForgeFileInfo> = emptyList(),
    val packers: List<DexForgePackerHit> = emptyList(),
    val logs: List<String> = emptyList(),
    val rootReady: Boolean = false,
    val engineLabel: String = "",
    val selectedEngineId: String = "",
    val selectionReason: String = "",
    val exportedDir: String? = null,
    val fridaEnv: DexForgeFridaEnv? = null
)

/** Frida 一键向导结果：记录设备架构、匹配版本、下载地址、安装日志和复测环境。 */
data class DexForgeFridaSetupResult(
    val ok: Boolean,
    val title: String,
    val detail: String,
    val env: DexForgeFridaEnv? = null,
    val deviceAbi: String = "",
    val arch: String = "",
    val selectedVersion: String = "",
    val serverVersion: String = "",
    val releaseUrl: String = "",
    val injectUrl: String = "",
    val serverUrl: String = "",
    val logs: List<String> = emptyList()
)

data class DexForgeUpstreamChange(
    val path: String,
    val upstreamSha256: String,
    val baselineSha256: String,
    val note: String = ""
)

data class DexForgeUpstreamResult(
    val checked: Boolean,
    val latestCommit: String = "",
    val localCommit: String = UpstreamBaseline.COMMIT,
    val commitChanged: Boolean = false,
    val changedCoreFiles: List<DexForgeUpstreamChange> = emptyList(),
    val changedScripts: List<DexForgeUpstreamChange> = emptyList(),
    val commitMessage: String = "",
    val commitAuthor: String = "",
    val commitDate: String = "",
    val commitUrl: String = "",
    val message: String = "",
    val repoUrl: String = UpstreamBaseline.REPO_URL
) {
    val hasUpdate: Boolean
        get() = commitChanged || changedCoreFiles.isNotEmpty() || changedScripts.isNotEmpty()
}

/** 一次任务运行的可变日志容器；UI 和 Agent 工具共用同一套结果格式。 */
class DexForgeRunLog {
    private val lines = mutableListOf<String>()

    fun info(message: String) = add("··", message)
    fun ok(message: String) = add("++", message)
    fun warn(message: String) = add("!!", message)
    fun error(message: String) = add("--", message)

    fun raw(line: String) {
        synchronized(lines) {
            lines.add(line)
        }
    }

    private fun add(tag: String, message: String) {
        synchronized(lines) {
            lines.add("$tag  $message")
        }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun tail(maxLines: Int = 120): String = snapshot().takeLast(maxLines).joinToString("\n")
}
