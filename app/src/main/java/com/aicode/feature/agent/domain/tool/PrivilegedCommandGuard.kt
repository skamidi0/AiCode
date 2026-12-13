package com.aicode.feature.agent.domain.tool

import com.aicode.core.util.FileLogger
import com.aicode.feature.root.domain.RootRunResult
import com.aicode.feature.root.domain.RootShell
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 特权命令统一守卫：包名/路径校验、超时上限、退出码日志和错误码分类。
 * Agent 控制面里需要 Root shell 的动作先过这里，避免命令拼接绕过参数边界。
 */
object PrivilegedCommandGuard {
    private const val TAG = "PrivilegedCommandGuard"
    private const val DEFAULT_TIMEOUT_MS = 10_000L
    private const val MIN_TIMEOUT_MS = 1_000L
    private const val MAX_TIMEOUT_MS = 180_000L
    private val PACKAGE_REGEX = Regex("^[A-Za-z0-9_.]+$")

    fun requirePackage(raw: String?): String {
        val pkg = raw?.trim().orEmpty()
        if (pkg.isBlank()) throw IllegalArgumentException("缺少参数：package")
        if (!PACKAGE_REGEX.matches(pkg)) {
            throw IllegalArgumentException("包名只能包含字母、数字、点和下划线：$pkg")
        }
        return pkg
    }

    fun resolveTimeoutMs(args: Map<String, JsonElement>): Long {
        val seconds = args["timeout"]?.jsonPrimitive?.longOrNull ?: DEFAULT_TIMEOUT_MS / 1000L
        return (seconds.coerceIn(MIN_TIMEOUT_MS / 1000L, MAX_TIMEOUT_MS / 1000L) * 1000L)
    }

    suspend fun runRoot(
        action: String,
        pkg: String,
        command: String,
        timeoutMs: Long,
        description: String
    ): RootRunResult = runShell(action, command, timeoutMs, pkg, description)

    /**
     * 统一特权 shell 执行入口：记录动作、目标包名、超时、退出码和输出体量。
     * eBPF、Frida、DenyList、诊断命令等 Root 路径都应经过这里，避免各自重复实现超时/日志/错误分类。
     */
    suspend fun runShell(
        action: String,
        command: String,
        timeoutMs: Long,
        pkg: String? = null,
        description: String = ""
    ): RootRunResult {
        if (command.isBlank()) throw IllegalArgumentException("特权命令不能为空")
        val normalizedTimeout = timeoutMs.coerceIn(MIN_TIMEOUT_MS, MAX_TIMEOUT_MS)
        val target = pkg?.let { " pkg=$it" }.orEmpty()
        FileLogger.d(TAG, "$action$target | $description | timeout=${normalizedTimeout}ms")
        val result = RootShell.run(command, normalizedTimeout)
        FileLogger.v(
            TAG,
            "$action$target | exit=${result.exitCode} | output=${result.output.length} chars"
        )
        return result
    }

    fun errorCode(throwable: Throwable): String = when (throwable) {
        is IllegalArgumentException -> "BAD_ARGS"
        else -> "INTERNAL"
    }
}
