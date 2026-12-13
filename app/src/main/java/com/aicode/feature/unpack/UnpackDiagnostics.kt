package com.aicode.feature.unpack

import android.content.Context
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.root.domain.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

data class DiagnosticCheck(
    val key: String,
    val label: String,
    val ok: Boolean,
    val detail: String
)

data class UnpackDiagnosticReport(
    val checks: List<DiagnosticCheck>,
    val statusCode: String,
    val summary: String
)

/**
 * 脱壳预检与失败分类：把 Root、安装状态、进程存活、内存可读性、eBPF 资产和 DEX 产物拆开检查，
 * 让上游能区分「路径/包名错误」「无 Root」「进程未运行」「内存被 SELinux 拒绝」和「没有产出 DEX」。
 */
object UnpackDiagnostics {

    private val packageRegex = Regex("^[A-Za-z0-9._]+$")

    suspend fun collect(
        context: Context,
        packageName: String,
        outputDir: File? = null,
        timeoutMs: Long = 6_000L
    ): UnpackDiagnosticReport = withContext(Dispatchers.IO) {
        val checks = mutableListOf<DiagnosticCheck>()

        if (!packageRegex.matches(packageName)) {
            val report = UnpackDiagnosticReport(
                checks = checks,
                statusCode = "BAD_ARGUMENTS",
                summary = "包名格式不合法：$packageName"
            )
            return@withContext report
        }

        val root = RootShell.detect()
        checks.add(
            DiagnosticCheck(
                key = "ROOT_READY",
                label = "Root 可用",
                ok = root.ready,
                detail = root.detail.ifBlank { if (root.ready) "uid=0" else "su 不可用或未授权" }
            )
        )

        val installed = runCatching {
            context.packageManager.getApplicationInfo(packageName, 0) != null
        }.getOrDefault(false)
        checks.add(
            DiagnosticCheck(
                key = "PACKAGE_INSTALLED",
                label = "目标应用已安装",
                ok = installed,
                detail = if (installed) "PackageManager 可识别 $packageName" else "PackageManager 找不到该包"
            )
        )

        var pid: String? = null
        if (root.ready && installed) {
            val pidResult = PrivilegedCommandGuard.runShell(
                action = "UnpackDiagnostics",
                command = "pidof $packageName",
                timeoutMs = timeoutMs,
                pkg = packageName,
                description = "查询目标进程 PID"
            )
            pid = pidResult.output.trim().split(Regex("\\s+")).firstOrNull { it.isNotBlank() }
            checks.add(
                DiagnosticCheck(
                    key = "PROCESS_RUNNING",
                    label = "目标进程运行中",
                    ok = pid != null,
                    detail = pid?.let { "pid=$it" } ?: "pidof 未返回进程；可先冷启动目标应用后重试"
                )
            )

            if (pid != null) {
                val memory = PrivilegedCommandGuard.runShell(
                    action = "UnpackDiagnostics",
                    command = "cat /proc/$pid/maps | head -n 20",
                    timeoutMs = timeoutMs,
                    pkg = packageName,
                    description = "检查进程内存 maps 可读性"
                )
                val memoryOk = memory.output.contains("---") || memory.output.contains("map")
                checks.add(
                    DiagnosticCheck(
                        key = "MEMORY_READABLE",
                        label = "目标进程内存可读",
                        ok = memoryOk,
                        detail = if (memoryOk) "可读取 /proc/$pid/maps" else memory.output.take(160).ifBlank { "maps 读取被拒绝" }
                    )
                )
            } else {
                checks.add(DiagnosticCheck("MEMORY_READABLE", "目标进程内存可读", false, "进程未运行，无法检查 maps"))
            }
        } else {
            checks.add(DiagnosticCheck("PROCESS_RUNNING", "目标进程运行中", false, "Root 或包名检查未通过，跳过 PID 检查"))
            checks.add(DiagnosticCheck("MEMORY_READABLE", "目标进程内存可读", false, "跳过内存检查"))
        }

        val ebpfPresent = runCatching {
            val bundled = context.assets.open("unpack/eBPFDexDumper").use { it.available() > 0 }
            val staged = File(context.filesDir, "unpack-tools/eBPFDexDumper").exists()
            bundled || staged
        }.getOrDefault(false)
        checks.add(
            DiagnosticCheck(
                key = "EBPF_ASSET",
                label = "eBPF 脱壳引擎可用",
                ok = ebpfPresent,
                detail = if (ebpfPresent) "内置资产或已暂存二进制存在" else "eBPFDexDumper 资产缺失"
            )
        )

        var dexCount = 0
        outputDir?.let { dir ->
            if (dir.exists()) {
                dexCount = dir.walkTopDown().count { it.isFile && it.name.lowercase().endsWith(".dex") }
            }
        }
        checks.add(
            DiagnosticCheck(
                key = "DEX_OUTPUT",
                label = "存在 DEX 产物",
                ok = dexCount > 0,
                detail = if (dexCount > 0) "输出目录内 $dexCount 个 DEX" else outputDir?.absolutePath?.let { "输出目录没有 DEX：$it" } ?: "未提供输出目录"
            )
        )

        val statusCode = when {
            !root.ready -> "ROOT_NOT_READY"
            !installed -> "PACKAGE_NOT_FOUND"
            pid == null -> "NO_PID"
            checks.firstOrNull { it.key == "MEMORY_READABLE" }?.ok == false -> "MEMORY_READ_DENIED"
            !ebpfPresent -> "EBPF_ASSET_MISSING"
            outputDir != null && dexCount == 0 -> "NO_DEX_OUTPUT"
            else -> "OK"
        }
        val summary = checks.firstOrNull { !it.ok }?.let { "预检未通过：${it.label}（${it.detail}）" }
            ?: "预检通过：Root、包名、进程与内存读取均正常。"
        UnpackDiagnosticReport(checks, statusCode, summary)
    }
}
