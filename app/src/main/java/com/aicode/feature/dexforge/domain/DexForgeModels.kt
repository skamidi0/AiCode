package com.aicode.feature.dexforge.domain

import java.io.File

/**
 * DEXFORGE 接入 AiCode 后的领域模型。
 *
 * Root 内存 maps 雕刻为主；APK 静态提取只是免 Root 备用通道。Frida 脚本保留在 assets 中供二期注入使用。
 */
enum class DexForgeEngine(val id: String, val label: String, val rootRequired: Boolean) {
    AUTO("auto", "智能一键", true),
    MAPPING("mapping", "内存映射扫描", true),
    DEEP("deep", "深度内存扫描", true),
    FILES("files", "私有目录扫描", true),
    VDEX("vdex", "VDEX / OAT 提取", true),
    APK("apk", "备用静态提取", false),
    SO("so", "加固 SO 转储", true),
    FRIDA("frida", "Frida 脚本（二期）", true);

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
    val includeSystemApps: Boolean = false
)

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
    val exportedDir: String? = null
)

data class DexForgeUpstreamChange(
    val path: String,
    val upstreamSha256: String,
    val baselineSha256: String
)

data class DexForgeUpstreamResult(
    val checked: Boolean,
    val latestCommit: String = "",
    val localCommit: String = UpstreamBaseline.COMMIT,
    val commitChanged: Boolean = false,
    val changedCoreFiles: List<DexForgeUpstreamChange> = emptyList(),
    val changedScripts: List<DexForgeUpstreamChange> = emptyList(),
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
