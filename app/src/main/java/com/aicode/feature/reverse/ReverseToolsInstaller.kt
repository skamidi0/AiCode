package com.aicode.feature.reverse

import android.content.Context
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 逆向分析工具链：把 radare2 与 DexSQL 装进容器，供 AI 直接调用。
 *
 * 为什么在容器里跑：
 * - DexSQL 官方只发 glibc 版（linux-arm64），Android bionic 跑不了；Ubuntu/Debian 容器内可运行。
 * - radare2 官方发了 android-aarch64 包（bionic，bin + lib），放进 proot 里执行，
 *   动态链接器用绑定的 /system/bin/linker64，避免 App 私有目录不可执行（SELinux）的问题。
 *
 * 文件都落在 `aicodeDir/reverse`（宿主路径 = 容器内 /root/.aicode/reverse），
 * App 下载/解压后容器立即可见，不需要额外拷贝。
 */
@Singleton
class ReverseToolsInstaller @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val containerInstaller: ContainerInstaller,
    private val containerEngine: LinuxContainerEngine
) {
    companion object {
        const val R2_VERSION = "6.2.6"
        const val DEXSQL_VERSION = "0.1.1"
        const val DAE_VERSION = "0.1.17"
        const val DDC_VERSION = "0.1.35"
        private const val R2_URL =
            "https://github.com/radareorg/radare2/releases/download/$R2_VERSION/radare2-$R2_VERSION-android-aarch64.tar.gz"
        private const val DAE_URL =
            "https://github.com/ejfkdev/dae/releases/download/v$DAE_VERSION/dae-Linux-arm64"
        private const val DDC_URL =
            "https://github.com/ejfkdev/ddc/releases/download/v$DDC_VERSION/ddc-v$DDC_VERSION-aarch64-unknown-linux-musl"
        private const val DEXSQL_URL =
            "https://github.com/LSPosed/dexsql-release/releases/download/v$DEXSQL_VERSION/dexsql-linux-arm64"
        private const val CONTAINER_HOME = "/root/.aicode/reverse"
    }

    val rootDir: File get() = File(containerInstaller.aicodeDir, "reverse")
    val r2Dir: File get() = File(rootDir, "r2")
    val r2Bin: File get() = File(r2Dir, "bin/r2")
    val dexsqlBin: File get() = File(rootDir, "bin/dexsql")
    val daeBin: File get() = File(rootDir, "bin/dae")
    val ddcBin: File get() = File(rootDir, "bin/ddc")
    val workDir: File get() = File(rootDir, "work")

    fun isContainerReady(): Boolean = containerEngine.isContainerInstalled()
    fun isR2Ready(): Boolean = r2Bin.exists()
    fun isDexSqlReady(): Boolean = dexsqlBin.exists()
    fun isDaeReady(): Boolean = daeBin.exists()
    fun isDdcReady(): Boolean = ddcBin.exists()

    /** 容器里跑一句命令（不触发容器初始化，没装就返回提示）。 */
    private suspend fun sh(command: String, timeoutMs: Long = 180_000L): String {
        if (!isContainerReady()) return "容器未就绪：请先在「终端」里完成容器初始化"
        return containerEngine.runCommandSync(command, null, timeoutMs)
    }

    suspend fun installR2(onLog: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        if (isR2Ready()) {
            onLog("radare2 已安装：${r2Bin.absolutePath}")
            return@withContext true
        }
        runCatching {
            rootDir.mkdirs()
            val tgz = File(rootDir, "radare2.tar.gz")
            onLog("下载 radare2 $R2_VERSION（约 25MB）…")
            download(R2_URL, tgz) { p -> onLog("下载 radare2 ${p}%") }

            val extractDir = File(rootDir, "r2_extract").apply {
                deleteRecursively(); mkdirs()
            }
            onLog("解压…")
            val tar = File("/system/bin/tar")
            if (!tar.exists()) error("系统没有 tar，无法解压")
            val proc = ProcessBuilder(tar.absolutePath, "-xzf", tgz.absolutePath, "-C", extractDir.absolutePath)
                .redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            proc.waitFor()
            if (proc.exitValue() != 0) error("解压失败：$out")

            val inner = extractDir.walkTopDown().firstOrNull { it.isDirectory && it.name == "radare2" }
                ?: error("压缩包里找不到 radare2 目录")
            r2Dir.deleteRecursively()
            inner.copyRecursively(r2Dir, overwrite = true)

            // 容器内补执行权限（宿主 chmod 也行，但统一走容器避免权限位差异）
            val chmod = sh("chmod -R 755 '$CONTAINER_HOME/r2' && '$CONTAINER_HOME/r2/bin/r2' -v")
            onLog(chmod.take(400))
            tgz.delete()
            extractDir.deleteRecursively()
            isR2Ready()
        }.getOrElse {
            onLog("radare2 安装失败：${it.message}")
            false
        }
    }

    suspend fun installDexSql(onLog: (String) -> Unit): Boolean = withContext(Dispatchers.IO) {
        if (isDexSqlReady()) {
            onLog("DexSQL 已安装：${dexsqlBin.absolutePath}")
            return@withContext true
        }
        runCatching {
            File(rootDir, "bin").mkdirs()
            onLog("下载 DexSQL $DEXSQL_VERSION（约 19MB）…")
            download(DEXSQL_URL, dexsqlBin) { p -> onLog("下载 DexSQL ${p}%") }
            // Alpine(musl) 里补 glibc 兼容层，失败不阻断（Ubuntu/Debian 不需要）
            val check = sh(
                "if [ -f /etc/alpine-release ]; then apk add --no-cache gcompat >/dev/null 2>&1; fi; " +
                    "chmod 755 '$CONTAINER_HOME/bin/dexsql' && '$CONTAINER_HOME/bin/dexsql' --version"
            )
            onLog(check.take(400))
            isDexSqlReady()
        }.getOrElse {
            onLog("DexSQL 安装失败：${it.message}")
            false
        }
    }

    /** 执行 r2 命令；[target] 是宿主文件，先拷进容器可见目录。 */
    suspend fun runR2(target: File, commands: String, timeoutMs: Long = 120_000L): String {
        if (!isR2Ready()) return "radare2 未安装：先在「逆向分析」页点安装"
        workDir.mkdirs()
        val staged = File(workDir, target.name)
        if (target.absolutePath != staged.absolutePath) target.copyTo(staged, overwrite = true)
        val cmd = buildString {
            append("LD_LIBRARY_PATH='$CONTAINER_HOME/r2/lib' '$CONTAINER_HOME/r2/bin/r2' -q -e scr.color=0")
            append(" -c '").append(commands.replace("'", "'\\''")).append("'")
            append(" '$CONTAINER_HOME/work/").append(staged.name.replace("'", "")).append("'")
        }
        return sh(cmd, timeoutMs)
    }

    /** 执行 DexSQL 查询；[target] 是宿主文件，先拷进容器可见目录。 */
     suspend fun runDexSql(target: File, sql: String, timeoutMs: Long = 120_000L): String {
        if (!isDexSqlReady()) return "DexSQL 未安装：先在「逆向分析」页点安装"
        workDir.mkdirs()
        val staged = File(workDir, target.name)
        if (target.absolutePath != staged.absolutePath) target.copyTo(staged, overwrite = true)
        val cmd = buildString {
            append("'$CONTAINER_HOME/bin/dexsql' query")
            append(" --input '$CONTAINER_HOME/work/").append(staged.name.replace("'", "")).append("'")
            append(" --sql '").append(sql.replace("'", "'\\''")).append("'")
        }
        return sh(cmd, timeoutMs)
    }

    suspend fun installDae(onLog: (String) -> Unit): Boolean = installBinary(
        "Dae", DAE_URL, daeBin, 16L, onLog
    )

    suspend fun installDdc(onLog: (String) -> Unit): Boolean = installBinary(
        "ddc", DDC_URL, ddcBin, 4L, onLog
    )

    private suspend fun installBinary(
        label: String,
        url: String,
        target: File,
        sizeMb: Long,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (target.exists()) {
            onLog("$label 已安装：${target.absolutePath}")
            return@withContext true
        }
        runCatching {
            File(rootDir, "bin").mkdirs()
            onLog("下载 $label（约 ${sizeMb}MB）…")
            download(url, target) { p -> onLog("下载 $label ${p}%") }
            val rel = target.relativeTo(rootDir).invariantSeparatorsPath
            val check = sh("chmod 755 '$CONTAINER_HOME/$rel' && '$CONTAINER_HOME/$rel' --version")
            onLog(check.take(300))
            target.exists()
        }.getOrElse {
            onLog("$label 安装失败：${it.message}")
            false
        }
    }

    /** 跑 dae：command 里除了二进制，其余参数原样拼接，目标文件自动 stage 到容器。 */
    /** [template] 里用 {file} 占位目标文件；不写则默认放在二进制后面。 */
    suspend fun runDae(target: File, template: String, timeoutMs: Long = 180_000L): String {
        if (!isDaeReady()) return "Dae 未安装：先去「逆向分析」安装"
        return runStaged(daeBin, target, template, timeoutMs)
    }

    suspend fun runDdc(target: File, template: String, timeoutMs: Long = 180_000L): String {
        if (!isDdcReady()) return "ddc 未安装：先去「逆向分析」安装"
        return runStaged(ddcBin, target, template, timeoutMs)
    }

    private suspend fun runStaged(bin: File, target: File, template: String, timeoutMs: Long): String {
        workDir.mkdirs()
        val staged = File(workDir, target.name)
        if (target.absolutePath != staged.absolutePath) target.copyTo(staged, overwrite = true)
        val binRel = bin.relativeTo(rootDir).invariantSeparatorsPath
        val fileArg = "'$CONTAINER_HOME/work/${staged.name.replace("'", "")}'"
        val args = if (template.contains("{file}")) template.replace("{file}", fileArg) else "$fileArg $template"
        return sh("'$CONTAINER_HOME/$binRel' $args", timeoutMs)
    }

    private fun download(url: String, target: File, onProgress: (Int) -> Unit) {
        target.parentFile?.mkdirs()
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("User-Agent", "aicode-unpack")
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
            conn.connect()
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            val total = conn.contentLengthLong.takeIf { it > 0 }
            conn.inputStream.use { input ->
                target.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    var read = 0L
                    var lastPct = -1
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        output.write(buf, 0, n)
                        read += n
                        if (total != null) {
                            val pct = (read * 100 / total).toInt()
                            if (pct != lastPct && pct % 5 == 0) {
                                lastPct = pct
                                onProgress(pct)
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }
}
