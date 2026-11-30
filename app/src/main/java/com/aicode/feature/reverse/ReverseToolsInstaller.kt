package com.aicode.feature.reverse

import android.content.Context
import com.aicode.feature.agent.domain.container.ContainerInstaller
import com.aicode.feature.agent.domain.container.LinuxContainerEngine
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 逆向分析工具链：把 radare2、DexSQL、ddc、dae 装进容器，供 AI 直接调用。
 *
 * 为什么在容器里跑：
 * - DexSQL 官方只发 glibc 版（linux-arm64），Android bionic 跑不了；Ubuntu/Debian 容器内可运行。
 * - radare2 官方发了 android-aarch64 包（bionic，bin + lib），放进 proot 里执行，
 *   动态链接器用绑定的 /system/bin/linker64，避免 App 私有目录不可执行（SELinux）的问题。
 *
 * 下载支持官方直连/镜像/自动择优；所有文件优先用 GitHub Release 的 digest 做 SHA-256 校验，
 * 镜像只负责传输，不能绕过官方摘要校验。
 */
@Singleton
class ReverseToolsInstaller @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val containerInstaller: ContainerInstaller,
    private val containerEngine: LinuxContainerEngine,
    private val downloadSettings: ReverseDownloadSettingsRepository
) {
    companion object {
        const val R2_VERSION = ReverseToolCatalog.R2_VERSION
        const val DEXSQL_VERSION = ReverseToolCatalog.DEXSQL_VERSION
        const val DAE_VERSION = ReverseToolCatalog.DAE_VERSION
        const val DDC_VERSION = ReverseToolCatalog.DDC_VERSION

        private const val CONTAINER_HOME = "/root/.aicode/reverse"
        private const val VERSION_PREFS = "reverse_installed_versions"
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

    fun isReady(toolId: String): Boolean = when (toolId) {
        ReverseToolCatalog.R2 -> isR2Ready()
        ReverseToolCatalog.DEXSQL -> isDexSqlReady()
        ReverseToolCatalog.DAE -> isDaeReady()
        ReverseToolCatalog.DDC -> isDdcReady()
        else -> false
    }

    /** 已有安装但没有版本记录时，按内置版本号展示。 */
    fun installedVersion(toolId: String): String? {
        if (!isReady(toolId)) return null
        val fallback = ReverseToolCatalog.spec(toolId)?.currentVersion ?: return null
        return context.getSharedPreferences(VERSION_PREFS, Context.MODE_PRIVATE)
            .getString(toolId, null)
            ?: fallback
    }

    private fun markInstalled(toolId: String, version: String) {
        context.getSharedPreferences(VERSION_PREFS, Context.MODE_PRIVATE)
            .edit().putString(toolId, version).apply()
    }

    /** 容器里跑一句命令（不触发容器初始化，没装就返回提示）。 */
    private suspend fun sh(command: String, timeoutMs: Long = 180_000L): String {
        if (!isContainerReady()) return "容器未就绪：请先在「终端」里完成容器初始化"
        return containerEngine.runCommandSync(command, null, timeoutMs)
    }

    suspend fun installR2(
        release: ReverseReleaseInfo? = null,
        force: Boolean = false,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (isR2Ready() && !force) {
            onLog("radare2 已安装：${r2Bin.absolutePath}")
            return@withContext true
        }
        val info = release ?: ReverseToolCatalog.defaultRelease(ReverseToolCatalog.R2)!!
        runCatching {
            rootDir.mkdirs()
            val tgz = File(rootDir, "radare2-${info.version}.tar.gz.part")
            onLog("下载 radare2 ${info.version}（约 25MB）…")
            download(info.downloadUrl, tgz, "radare2 ${info.version}", info.sha256, onLog)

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
            val staging = File(rootDir, "r2_staging").apply { deleteRecursively() }
            inner.copyRecursively(staging, overwrite = true)

            // 先在 staging 上补权限并试跑，成功后再替换旧目录，更新失败不会破坏旧版本。
            // radare2 的 Android 包把 libr_*.so 放在 lib/ 下，直接执行 bin/r2 会找不到动态库；
            // 自检和正式运行都必须带上 LD_LIBRARY_PATH，否则下载完成后会卡在“安装”不动。
            val check = sh(
                "chmod -R 755 '$CONTAINER_HOME/r2_staging' && " +
                    "LD_LIBRARY_PATH='$CONTAINER_HOME/r2_staging/lib' " +
                    "'$CONTAINER_HOME/r2_staging/bin/r2' -v; echo __AICODE_EXIT__:\$?"
            )
            onLog(check.take(400))
            if (!check.contains("__AICODE_EXIT__:0") ||
                !check.contains("radare2", ignoreCase = true) ||
                check.contains("Permission denied", ignoreCase = true)
            ) {
                error("radare2 自检失败，已保留旧版本")
            }
            val backup = File(rootDir, "r2_backup").apply { deleteRecursively() }
            if (r2Dir.exists()) {
                if (!r2Dir.renameTo(backup)) error("无法备份旧 radare2 目录")
            }
            if (!staging.renameTo(r2Dir)) {
                backup.renameTo(r2Dir)
                error("替换 radare2 目录失败，已恢复旧版本")
            }
            backup.deleteRecursively()

            tgz.delete()
            extractDir.deleteRecursively()
            markInstalled(ReverseToolCatalog.R2, info.version)
            isR2Ready()
        }.getOrElse {
            onLog("radare2 安装失败：${it.message}")
            false
        }
    }

    suspend fun installDexSql(
        release: ReverseReleaseInfo? = null,
        force: Boolean = false,
        onLog: (String) -> Unit
    ): Boolean = installBinary(
        toolId = ReverseToolCatalog.DEXSQL,
        label = "DexSQL",
        release = release,
        target = dexsqlBin,
        sizeMb = 19L,
        force = force,
        runtimeCheck = { path ->
            "if [ -f /etc/alpine-release ]; then apk add --no-cache gcompat >/dev/null 2>&1; fi; " +
                "chmod 755 '$path' && '$path' --version"
        },
        onLog = onLog
    )

    suspend fun installDae(
        release: ReverseReleaseInfo? = null,
        force: Boolean = false,
        onLog: (String) -> Unit
    ): Boolean = installBinary(
        toolId = ReverseToolCatalog.DAE,
        label = "dae",
        release = release,
        target = daeBin,
        sizeMb = 16L,
        force = force,
        runtimeCheck = { path -> "chmod 755 '$path' && '$path' --version" },
        onLog = onLog
    )

    suspend fun installDdc(
        release: ReverseReleaseInfo? = null,
        force: Boolean = false,
        onLog: (String) -> Unit
    ): Boolean = installBinary(
        toolId = ReverseToolCatalog.DDC,
        label = "ddc",
        release = release,
        target = ddcBin,
        sizeMb = 4L,
        force = force,
        runtimeCheck = { path -> "chmod 755 '$path' && '$path' --version" },
        onLog = onLog
    )

    private suspend fun installBinary(
        toolId: String,
        label: String,
        release: ReverseReleaseInfo?,
        target: File,
        sizeMb: Long,
        force: Boolean,
        runtimeCheck: (String) -> String,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (target.exists() && !force) {
            onLog("$label 已安装：${target.absolutePath}")
            return@withContext true
        }
        val info = release ?: ReverseToolCatalog.defaultRelease(toolId)!!
        val staging = File(target.parentFile, "${target.name}.new")
        runCatching {
            File(rootDir, "bin").mkdirs()
            staging.delete()
            onLog("下载 $label ${info.version}（约 ${sizeMb}MB）…")
            download(info.downloadUrl, staging, label, info.sha256, onLog)

            // 先在容器里对新文件做运行自检，通过后才替换旧版本；失败则旧版本原样保留。
            val containerPath = "$CONTAINER_HOME/" + staging.relativeTo(rootDir).invariantSeparatorsPath
            val check = sh(runtimeCheck(containerPath) + "; echo __AICODE_EXIT__:\$?")
            onLog(check.take(300))
            if (!check.contains("__AICODE_EXIT__:0")) error("$label 运行自检失败，已保留旧版本")

            val backup = File(target.parentFile, "${target.name}.old").apply { delete() }
            if (target.exists() && !target.renameTo(backup)) error("无法备份旧版本 $label")
            if (!staging.renameTo(target)) {
                backup.renameTo(target)
                error("替换 $label 失败，已恢复旧版本")
            }
            backup.delete()
            markInstalled(toolId, info.version)
            target.exists()
        }.getOrElse {
            staging.delete()
            onLog("$label 安装失败：${it.message}")
            false
        }
    }

    /**
     * 供其它模块（如脱壳引擎）复用的 GitHub 资产下载：沿用当前下载环境配置，
     * 自动回退/校验 SHA-256，成功才替换目标文件。
     */
    suspend fun downloadAsset(
        url: String,
        target: File,
        label: String,
        expectedSha256: String?,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        runCatching {
            download(url, target, label, expectedSha256, onLog)
            true
        }.getOrElse {
            onLog("$label 下载失败：${it.message}")
            false
        }
    }

    /**
     * 测速：对每个镜像请求 radare2 官方 Release 的前 1MB，按实际传输速度排序。
     * 只测下载通道，不把镜像作为可信源；下载后仍会用官方 SHA-256 校验。
     */
    suspend fun testMirrors(mirrors: List<MirrorSource>, onLog: (String) -> Unit): List<MirrorSource> =
        withContext(Dispatchers.IO) {
            val testUrl = ReverseToolCatalog.defaultRelease(ReverseToolCatalog.R2)!!.downloadUrl
            coroutineScope {
                mirrors.map { mirror ->
                    async {
                        testOneMirror(mirror, testUrl)
                    }
                }.awaitAll()
            }
        }

    private fun testOneMirror(mirror: MirrorSource, originalUrl: String): MirrorSource {
        // 先按 Range 测 1MB；有的镜像不支持 Range，会直接返回整包或报错，再退回普通 GET 读 1MB 即断开。
        val ranged = runCatching { measureMirror(mirror, originalUrl, useRange = true) }
        if (ranged.isSuccess) return ranged.getOrThrow()
        val plain = runCatching { measureMirror(mirror, originalUrl, useRange = false) }
        if (plain.isSuccess) return plain.getOrThrow()
        val error = plain.exceptionOrNull() ?: ranged.exceptionOrNull()
        return mirror.copy(
            speedBps = null,
            latencyMs = null,
            lastTestedAt = System.currentTimeMillis(),
            lastTestError = error?.message ?: "测速失败"
        )
    }

    private fun measureMirror(mirror: MirrorSource, originalUrl: String, useRange: Boolean): MirrorSource {
        val start = System.nanoTime()
        val conn = (URL(mirror.buildUrl(originalUrl)).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "skimd-reverse-speedtest")
            if (useRange) setRequestProperty("Range", "bytes=0-1048575")
        }
        var firstByteMs: Long? = null
        var total = 0L
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            conn.inputStream.use { input ->
                val buf = ByteArray(64 * 1024)
                while (total < 1024 * 1024) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), 1024L * 1024 - total).toInt())
                    if (n <= 0) break
                    if (firstByteMs == null) firstByteMs = (System.nanoTime() - start) / 1_000_000
                    total += n
                }
            }
        } finally {
            conn.disconnect()
        }
        if (total <= 0) error("没有读到数据")
        val elapsedMs = ((System.nanoTime() - start) / 1_000_000).coerceAtLeast(1)
        return mirror.copy(
            speedBps = total * 1000L / elapsedMs,
            latencyMs = firstByteMs,
            lastTestedAt = System.currentTimeMillis(),
            lastTestError = null
        )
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

    /**
     * 下载并原子替换目标文件。优先按用户的下载模式走镜像，失败后按配置回退官方；
     * 有官方 digest 时必须校验通过才替换，避免镜像返回损坏/被替换的二进制。
     */
    private fun download(
        originalUrl: String,
        target: File,
        label: String,
        expectedSha256: String?,
        onLog: (String) -> Unit
    ) {
        target.parentFile?.mkdirs()
        val candidates = downloadSettings.candidatesFor(originalUrl)
        var lastError: Throwable? = null
        for (candidate in candidates) {
            val part = File(target.parentFile, "${target.name}.part")
            try {
                part.delete()
                onLog("下载源：${candidate.label}")
                downloadOne(candidate.url, part, label, onLog)
                if (!expectedSha256.isNullOrBlank()) {
                    val actual = sha256(part)
                    if (!actual.equals(expectedSha256, ignoreCase = true)) {
                        error("SHA-256 校验失败（期望 $expectedSha256，实际 $actual）")
                    }
                    onLog("SHA-256 校验通过")
                } else {
                    onLog("上游未提供 SHA-256，跳过校验")
                }
                if (part.length() <= 0) error("下载文件为空")
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
                return
            } catch (t: Throwable) {
                lastError = t
                part.delete()
                onLog("${candidate.label} 失败：${t.message}，尝试下一个源")
            }
        }
        throw lastError ?: IllegalStateException("没有可用的下载源")
    }

    private fun downloadOne(
        url: String,
        target: File,
        label: String,
        onLog: (String) -> Unit
    ) {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 20_000
            readTimeout = 90_000
            setRequestProperty("User-Agent", "skimd-reverse")
            setRequestProperty("Accept", "application/octet-stream")
        }
        try {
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
                                onLog("下载 $label ${pct}%")
                            }
                        }
                    }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
