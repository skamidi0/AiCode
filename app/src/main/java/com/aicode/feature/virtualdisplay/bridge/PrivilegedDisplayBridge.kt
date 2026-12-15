package com.aicode.feature.virtualdisplay.bridge

import android.content.Context
import android.os.ParcelFileDescriptor
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import dagger.hilt.android.qualifiers.ApplicationContext
import moe.shizuku.server.IRemoteProcess
import org.json.JSONObject
import java.io.BufferedReader
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.lang.Process as JvmProcess
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 特权 Display 桥接主管（主进程侧）。
 *
 * 只走两条特权通道：
 *  - [CHANNEL_ROOT]：`su -c` 启动 `app_process`，子进程以 uid 0 创建受信任 VirtualDisplay；
 *  - [CHANNEL_SHIZUKU]：经 Shizuku binder 的 newProcess 启动同一 `app_process`，shell uid 2000；能否
 *    拿到受信任标志由系统 DMS 校验，失败时把子进程返回的 RESULT JSON 如实上抛，不回退普通应用通道。
 *
 * LSPosed 通道不单独起进程：system_server Hook（[com.aicode.feature.lsp.VirtualDisplaySystemHooks]）
 * 在 Hook 层放行任务查询与迁移；Display 创建仍由上述任一特权进程交付。
 */
@Singleton
class PrivilegedDisplayBridge @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val shizukuManager: ShizukuManager,
) {
    /** 一次已建立的特权桥接会话；[displayId] 来自子进程 READY 回执。 */
    class BridgeSession(
        val channel: String,
        val displayId: Int,
        private val holder: ProcessHolder,
        private val watcher: Thread,
        @Volatile var alive: Boolean,
    ) {
        fun release() {
            if (!alive) return
            alive = false
            holder.output()?.let { output ->
                runCatching { output.write("release\n".toByteArray(Charsets.UTF_8)) }
                runCatching { output.flush() }
                runCatching { output.close() }
            }
            runCatching { watcher.interrupt() }
            holder.destroy()
        }
    }

    /** 统一 Root [JvmProcess] 与 Shizuku [IRemoteProcess] 的流与生命周期访问。 */
    class ProcessHolder(val raw: Any) {
        private val jvmProcess: JvmProcess? = raw as? JvmProcess
        private val remoteProcess: IRemoteProcess? = raw as? IRemoteProcess

        fun input(): InputStream? = jvmProcess?.inputStream ?: remoteProcess?.let { remote ->
            runCatching<InputStream?> {
                ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream)
            }.getOrNull()
        }

        fun output(): OutputStream? = jvmProcess?.outputStream ?: remoteProcess?.let { remote ->
            runCatching<OutputStream?> {
                FileOutputStream(remote.outputStream.fileDescriptor)
            }.getOrNull()
        }

        fun alive(): Boolean = jvmProcess?.let { runCatching { it.isAlive }.getOrDefault(false) }
            ?: remoteProcess?.let { runCatching { it.alive() }.getOrDefault(false) }
            ?: false

        fun destroy() {
            jvmProcess?.let { runCatching { it.destroyForcibly() } }
            remoteProcess?.let { runCatching { it.destroy() } }
        }
    }

    data class AcquisitionFailure(
        val code: String,
        val detail: String,
    )

    @Volatile
    private var lastFailure: AcquisitionFailure? = null
    private val stdoutLock = Any()
    private val stdoutLines = mutableListOf<String>()

    fun lastFailure(): AcquisitionFailure? = lastFailure

    /**
     * 建立特权 Display 桥接。返回 null 时 [lastFailure] 记录真实原因；调用方不得再用普通 API 创建 Display。
     */
    fun acquire(
        channel: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        surfaceToken: String,
        authority: String,
    ): BridgeSession? {
        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) {
            lastFailure = AcquisitionFailure("NO_APK_PATH", "无法读取本应用 sourceDir")
            return null
        }
        val payload = JSONObject()
            .put("action", "hold_display")
            .put("user_id", android.os.Process.myUid() / USER_ID_DIVISOR)
            .put("surface_token", surfaceToken)
            .put("authority", authority)
            .put("width", width)
            .put("height", height)
            .put("density_dpi", densityDpi)
            .toString()

        val raw = when (channel) {
            CHANNEL_ROOT -> spawnRoot(apkPath)
            CHANNEL_SHIZUKU -> spawnShizuku(apkPath)
            else -> {
                lastFailure = AcquisitionFailure("CHANNEL_UNSUPPORTED", "仅支持 root / shizuku 特权通道：$channel")
                return null
            }
        } ?: return null

        return startSession(channel, ProcessHolder(raw), payload)
    }

    private fun spawnRoot(apkPath: String): JvmProcess? {
        val command = bridgeCommand(apkPath)
        return runCatching {
            ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
        }.getOrElse {
            lastFailure = AcquisitionFailure("ROOT_SPAWN_FAILED", it.javaClass.simpleName)
            FileLogger.w(TAG, "root bridge spawn failed: ${it.message}")
            null
        }
    }

    private fun spawnShizuku(apkPath: String): Any? {
        val command = bridgeCommand(apkPath)
        return runCatching { shizukuManager.spawnProcess(command) }.getOrElse {
            lastFailure = AcquisitionFailure("SHIZUKU_SPAWN_FAILED", it.javaClass.simpleName)
            FileLogger.w(TAG, "shizuku bridge spawn failed: ${it.message}")
            null
        }
    }

    private fun bridgeCommand(apkPath: String): String {
        val escapedApk = "\"$apkPath\""
        return "CLASSPATH=$escapedApk app_process /system/bin ${VirtualDisplayBridgeMain::class.java.name}"
    }

    private fun startSession(channel: String, holder: ProcessHolder, payload: String): BridgeSession? {
        val latch = CountDownLatch(1)
        var resolvedDisplayId = INVALID_DISPLAY
        var resultLine: String? = null

        val input = holder.input()
        val watcher = Thread({
            try {
                if (input != null) {
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).use { reader ->
                        while (true) {
                            val line = reader.readLine() ?: break
                            synchronized(stdoutLock) {
                                stdoutLines.add(line)
                                while (stdoutLines.size > 20) stdoutLines.removeFirst()
                            }
                            when {
                                line.startsWith(VirtualDisplayBridgeMain.READY_PREFIX) -> {
                                    resolvedDisplayId = line.removePrefix(VirtualDisplayBridgeMain.READY_PREFIX)
                                        .trim().toIntOrNull() ?: INVALID_DISPLAY
                                    latch.countDown()
                                }
                                line.startsWith(VirtualDisplayBridgeMain.RESULT_PREFIX) -> {
                                    resultLine = line
                                    latch.countDown()
                                }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {
                latch.countDown()
            }
        }, "aicode-vd-bridge-stdout")
        watcher.isDaemon = true
        watcher.start()

        holder.output()?.let { output ->
            runCatching {
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.flush()
            }.onFailure {
                lastFailure = AcquisitionFailure("PAYLOAD_WRITE_FAILED", it.javaClass.simpleName)
                holder.destroy()
                return null
            }
        } ?: run {
            lastFailure = AcquisitionFailure("OUTPUT_UNAVAILABLE", "特权进程未返回 stdin 通道")
            holder.destroy()
            return null
        }

        val awaited = runCatching {
            latch.await(READY_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        }.getOrDefault(false)

        val alive = holder.alive()
        if (!awaited || resolvedDisplayId <= 0 || !alive) {
            val parsed = resultLine?.removePrefix(VirtualDisplayBridgeMain.RESULT_PREFIX)
            val recentStdout = synchronized(stdoutLock) {
                stdoutLines.takeLast(3).joinToString(" | ").take(500)
            }
            val detail = parsed ?: buildString {
                append("await=").append(awaited)
                append(" displayId=").append(resolvedDisplayId)
                append(" alive=").append(alive)
                if (recentStdout.isNotBlank()) append(" stdout=").append(recentStdout)
            }
            lastFailure = AcquisitionFailure(code = "BRIDGE_NOT_READY", detail = detail)
            holder.destroy()
            return null
        }

        return BridgeSession(
            channel = channel,
            displayId = resolvedDisplayId,
            holder = holder,
            watcher = watcher,
            alive = true,
        )
    }

    companion object {
        private const val TAG = "PrivilegedDisplayBridge"
        const val CHANNEL_ROOT = "root"
        const val CHANNEL_SHIZUKU = "shizuku"

        private const val READY_TIMEOUT_MS = 20_000L
        private const val USER_ID_DIVISOR = 100_000
        private const val INVALID_DISPLAY = -1
    }
}
