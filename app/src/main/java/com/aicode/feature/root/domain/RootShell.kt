package com.aicode.feature.root.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 设备 root 状态探测结果。 */
data class RootDeviceStatus(
    val suFound: Boolean,
    /** 已获得 uid 0 时 su 命令可返回 `uid=0`，代表授权链路完整可用。 */
    val uidZero: Boolean,
    val suPath: String? = null,
    val detail: String = ""
) {
    val ready: Boolean get() = suFound && uidZero
}

/** 一次 root 命令执行结果。 */
data class RootRunResult(
    val output: String,
    val exitCode: Int
)

/**
 * 直接调用宿主 `su` 的最小执行器（不依赖 Shizuku、不依赖容器）。
 *
 * 所有调用都在 IO 线程执行并带超时；超时会强杀进程，避免卡住 Agent 循环。
 */
object RootShell {

    private const val DETECT_TIMEOUT_MS = 6_000L
    const val ROOT_UNAVAILABLE_EXIT_CODE = -127
    const val ROOT_UNAVAILABLE_MARKER = "ROOT_UNAVAILABLE"

    @Volatile
    private var cachedStatus: RootDeviceStatus? = null

    @Volatile
    private var lastDetectAt: Long = 0L

    /** 同步读取最近一次探测结果，供工具可用性判断（不阻塞）。 */
    fun lastKnownStatus(): RootDeviceStatus? = cachedStatus

    /** 探测一次设备状态；带 15 秒缓存，避免每次进设置页都拉起 su 授权弹窗。 */
    suspend fun detect(force: Boolean = false): RootDeviceStatus = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        cachedStatus?.let {
            if (!force && now - lastDetectAt < 15_000L) return@withContext it
        }

        val suPath = runCatching {
            ProcessBuilder("sh", "-c", "command -v su || which su")
                .redirectErrorStream(true)
                .start()
                .also { it.waitFor(2, TimeUnit.SECONDS) }
                .inputStream.bufferedReader().readText().trim()
        }.getOrNull()?.takeIf { it.isNotBlank() && !it.contains("not found") }

        var uidZero = false
        var detail = ""
        if (suPath != null) {
            val probe = runCatching {
                val process = ProcessBuilder("su", "-c", "id")
                    .redirectErrorStream(true)
                    .start()
                val text = process.inputStream.bufferedReader().readText().trim()
                process.waitFor(DETECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
                text
            }.getOrNull().orEmpty()

            uidZero = probe.contains("uid=0")
            detail = when {
                uidZero -> probe.lineSequence().firstOrNull().orEmpty()
                probe.isBlank() -> "su 已存在但未返回结果，可能尚未授权"
                else -> probe.replace('\n', ' ').take(120)
            }
        } else {
            detail = "设备上没有 su，可能未 root"
        }

        RootDeviceStatus(
            suFound = suPath != null,
            uidZero = uidZero,
            suPath = suPath,
            detail = detail
        ).also {
            cachedStatus = it
            lastDetectAt = System.currentTimeMillis()
        }
    }

    /** 以 uid 0 执行命令，合并 stdout/stderr，超时强杀。 */
    suspend fun run(command: String, timeoutMs: Long): RootRunResult =
        executeRootCommand(command, timeoutMs)

    internal suspend fun executeRootCommand(
        command: String,
        timeoutMs: Long,
        processStarter: () -> Process = { startSuProcess(command) }
    ): RootRunResult = withContext(Dispatchers.IO) {
        val process = try {
            processStarter()
        } catch (e: IOException) {
            return@withContext RootRunResult(
                output = "$ROOT_UNAVAILABLE_MARKER: su not found or process could not start: ${e.message.orEmpty()}",
                exitCode = ROOT_UNAVAILABLE_EXIT_CODE
            )
        }

        val output = StringBuilder()
        try {
            coroutineScope {
                // 边读边等：先读会把 waitFor 的等待权抢走，长命令就绕过了超时保护。
                val reader = async {
                    runCatching {
                        process.inputStream.bufferedReader().use { br ->
                            br.forEachLine { line -> output.appendLine(line) }
                        }
                    }
                }
                val finished = withTimeoutOrNull(timeoutMs) {
                    process.waitFor()
                    true
                } ?: false
                if (finished) {
                    reader.await()
                    RootRunResult(output.toString(), process.exitValue())
                } else {
                    process.destroyForcibly()
                    reader.cancel()
                    RootRunResult(
                        output.toString() + "\n[超时] 命令超过 ${timeoutMs / 1000} 秒被强制终止",
                        -1
                    )
                }
            }
        } finally {
            runCatching { process.destroyForcibly() }
        }
    }

    private fun startSuProcess(command: String): Process =
        ProcessBuilder("su", "-c", command)
            .redirectErrorStream(true)
            .start()
}
