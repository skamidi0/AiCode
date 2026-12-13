package com.aicode.feature.unpack

import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import java.io.File

data class BinderTraceResult(
    val ok: Boolean,
    val statusCode: String,
    val traceFile: String?,
    val lineCount: Int,
    val summary: String,
    val blocker: String?
)

/**
 * 通过 Root shell 调用 Android 自带 `am trace-ipc` 收集 Binder/IPC 文本 trace。
 *
 * 边界：这里只采集系统工具输出的调用时序与方法文本；Binder Parcel 参数仍需解码工具，
 * 本模块不假设能直接还原跨进程对象内容。Android 14 API 34 不使用 API 35+ ProfilingManager。
 */
object BinderTraceCollector {

    suspend fun collect(
        packageName: String,
        outputDir: File,
        durationMs: Long
    ): BinderTraceResult {
        if (packageName.isBlank()) {
            return BinderTraceResult(false, "BAD_ARGUMENTS", null, 0, "缺少包名", "请提供目标应用包名")
        }
        val root = com.aicode.feature.root.domain.RootShell.detect()
        if (!root.ready) {
            return BinderTraceResult(
                false,
                "ROOT_NOT_READY",
                null,
                0,
                "Root 未就绪",
                "Binder trace 需要 uid 0；当前 su=${root.suFound}，uidZero=${root.uidZero}"
            )
        }
        runCatching { outputDir.mkdirs() }
        val traceFile = File(outputDir, "binder-ipc-trace.txt")
        val safeDuration = durationMs.coerceIn(1_000L, 30_000L)

        val start = PrivilegedCommandGuard.runShell(
            action = "BinderTrace",
            command = "am trace-ipc start",
            timeoutMs = 5_000L,
            pkg = packageName,
            description = "启动 Binder/IPC trace"
        )
        if (start.exitCode != 0) {
            return BinderTraceResult(
                false,
                "TRACE_START_FAILED",
                null,
                0,
                "启动 IPC trace 失败",
                trimDetail(start.output) ?: "系统 am trace-ipc 不可用或被 SELinux 拦截"
            )
        }

        try {
            Thread.sleep(safeDuration)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }

        val dump = traceFile.absolutePath
        val stop = PrivilegedCommandGuard.runShell(
            action = "BinderTrace",
            command = "am trace-ipc stop --dump-file '$dump'",
            timeoutMs = 8_000L,
            pkg = packageName,
            description = "停止 Binder/IPC trace 并落盘"
        )
        val lines = if (traceFile.isFile) traceFile.readLines().size else 0
        if (stop.exitCode != 0 || !traceFile.isFile) {
            return BinderTraceResult(
                false,
                "TRACE_STOP_FAILED",
                null,
                lines,
                "停止 IPC trace 或落盘失败",
                trimDetail(stop.output) ?: "trace 文件未生成；可能被系统限制或进程未产生 Binder 调用"
            )
        }

        return BinderTraceResult(
            ok = true,
            statusCode = "OK",
            traceFile = traceFile.absolutePath,
            lineCount = lines,
            summary = "已记录 $lines 行 IPC trace；仅为系统 am 输出文本，Parcel 参数未解码",
            blocker = "如需还原 Binder Parcel 参数，需要后续接入专门的 IPC 解码工具；当前不承诺明文对象内容。"
        )
    }

    private fun trimDetail(output: String?): String? {
        val value = output?.trim().orEmpty()
        return if (value.isBlank()) null else value.take(300)
    }
}
