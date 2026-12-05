package com.aicode.feature.reverse

import android.content.Context
import com.aicode.feature.agent.domain.container.CommandResult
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
 * - radare2 使用官方 Linux arm64 Debian 包（glibc ELF），直接在 PRoot 的 Ubuntu/Debian 容器内运行，
 *   避免 Android bionic 动态链接器与 glibc rootfs 混用时自检失败。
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
        const val DEXFINDER_VERSION = ReverseToolCatalog.DEXFINDER_VERSION

        private const val CONTAINER_HOME = "/root/.aicode/reverse"
        private const val VERSION_PREFS = "reverse_installed_versions"
        private const val DEXFINDER_BINARY_NAME = "dexfinder-linux-arm64"
    }

    val rootDir: File get() = File(containerInstaller.aicodeDir, "reverse")
    val r2Dir: File get() = File(rootDir, "r2")
    val r2Bin: File get() = File(r2Dir, "usr/bin/r2")
    val dexsqlBin: File get() = File(rootDir, "bin/dexsql")
    val daeBin: File get() = File(rootDir, "bin/dae")
    val ddcBin: File get() = File(rootDir, "bin/ddc")
    val dexfinderBin: File get() = File(rootDir, "bin/dexfinder")
    val blutterDir: File get() = File(rootDir, "blutter")
    val blutterScript: File get() = File(blutterDir, "blutter.py")
    val workDir: File get() = File(rootDir, "work")

    fun isContainerReady(): Boolean = containerEngine.isContainerInstalled()
    fun isR2Ready(): Boolean = r2Bin.exists()
    fun isDexSqlReady(): Boolean = dexsqlBin.exists()
    fun isDaeReady(): Boolean = daeBin.exists()
    fun isDdcReady(): Boolean = ddcBin.exists()
    fun isDexFinderReady(): Boolean = dexfinderBin.exists()
    // 运行 Blutter 只需要入口脚本；.git 用于判断下一次是 pull 还是 reclone，宿主侧偶发看不到
    // 浅克隆元数据时不应把已经可用的工具误判成未安装。
    fun isBlutterReady(): Boolean = blutterScript.exists()

    fun isReady(toolId: String): Boolean = when (toolId) {
        ReverseToolCatalog.R2 -> isR2Ready()
        ReverseToolCatalog.DEXSQL -> isDexSqlReady()
        ReverseToolCatalog.DAE -> isDaeReady()
        ReverseToolCatalog.DDC -> isDdcReady()
        ReverseToolCatalog.DEXFINDER -> isDexFinderReady()
        ReverseToolCatalog.BLUTTER -> isBlutterReady()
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

    /** 容器里跑一句命令并保留退出码，供依赖检查把 apt/编译器失败原因带到手机端日志。 */
    private suspend fun shWithExit(command: String, timeoutMs: Long = 180_000L): CommandResult {
        if (!isContainerReady()) return CommandResult("容器未就绪：请先在「终端」里完成容器初始化", null)
        return containerEngine.runCommandSyncWithExit(command, null, timeoutMs)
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
            val deb = File(rootDir, "radare2-${info.version}.deb")
            onLog("下载 radare2 ${info.version}（约 8MB）…")
            download(info.downloadUrl, deb, "radare2 ${info.version}", info.sha256, onLog)

            val staging = File(rootDir, "r2_staging").apply { deleteRecursively() }
            val stagingContainer = "$CONTAINER_HOME/r2_staging"
            val debContainerPath = "$CONTAINER_HOME/${deb.relativeTo(rootDir).invariantSeparatorsPath}"

            onLog("解压 Debian 包…")
            val extractCheck = sh(
                "command -v dpkg-deb >/dev/null 2>&1 && " +
                    "dpkg-deb -x '$debContainerPath' '$stagingContainer'; " +
                    "echo __AICODE_EXIT__:\$?"
            )
            onLog(extractCheck.take(300))
            if (!extractCheck.contains("__AICODE_EXIT__:0")) {
                error("radare2 解压失败，已保留旧版本")
            }

            val stagedBin = File(staging, "usr/bin/r2")
            val stagedLib = File(staging, "usr/lib")
            if (!stagedBin.exists()) error("安装包里找不到 r2 启动器")
            if (!stagedLib.isDirectory) error("安装包里找不到 radare2 动态库")

            // 先在 staging 上补权限并试跑，成功后再替换旧目录，更新失败不会破坏旧版本。
            // libr_*.so 放在 usr/lib 下，自检和正式运行都必须带上 LD_LIBRARY_PATH。
            val check = sh(
                "chmod -R 755 '$stagingContainer' && " +
                    "LD_LIBRARY_PATH='$stagingContainer/usr/lib' " +
                    "'$stagingContainer/usr/bin/r2' -v; echo __AICODE_EXIT__:\$?"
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

            deb.delete()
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

    suspend fun installDexFinder(
        release: ReverseReleaseInfo? = null,
        force: Boolean = false,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (dexfinderBin.exists() && !force) {
            onLog("dexfinder 已安装：${dexfinderBin.absolutePath}")
            return@withContext true
        }
        val info = release ?: ReverseToolCatalog.defaultRelease(ReverseToolCatalog.DEXFINDER)!!
        val archive = File(dexfinderBin.parentFile, "dexfinder.tar.new")
        val stagingDir = File(dexfinderBin.parentFile, "dexfinder_staging")
        val stagedBin = File(stagingDir, DEXFINDER_BINARY_NAME)
        runCatching {
            File(rootDir, "bin").mkdirs()
            archive.delete()
            stagingDir.deleteRecursively()
            stagingDir.mkdirs()
            onLog("下载 dexfinder ${info.version}（约 1MB）…")
            download(info.downloadUrl, archive, "dexfinder ${info.version}", info.sha256, onLog)

            val archiveContainer = "$CONTAINER_HOME/" + archive.relativeTo(rootDir).invariantSeparatorsPath
            val stagingContainer = "$CONTAINER_HOME/" + stagingDir.relativeTo(rootDir).invariantSeparatorsPath
            val check = sh(
                "mkdir -p '$stagingContainer' && tar -xzf '$archiveContainer' -C '$stagingContainer' && " +
                    "chmod 755 '$stagingContainer/$DEXFINDER_BINARY_NAME' && " +
                    "'$stagingContainer/$DEXFINDER_BINARY_NAME' --version; echo __AICODE_EXIT__:\$?"
            )
            onLog(check.take(300))
            if (!check.contains("__AICODE_EXIT__:0") || !stagedBin.exists()) {
                error("dexfinder 运行自检失败，已保留旧版本")
            }

            val backup = File(dexfinderBin.parentFile, "${dexfinderBin.name}.old").apply { delete() }
            if (dexfinderBin.exists() && !dexfinderBin.renameTo(backup)) error("无法备份旧版本 dexfinder")
            if (!stagedBin.renameTo(dexfinderBin)) {
                backup.renameTo(dexfinderBin)
                error("替换 dexfinder 失败，已恢复旧版本")
            }
            backup.delete()
            stagingDir.deleteRecursively()
            archive.delete()
            markInstalled(ReverseToolCatalog.DEXFINDER, info.version)
            dexfinderBin.exists()
        }.getOrElse {
            archive.delete()
            stagingDir.deleteRecursively()
            onLog("dexfinder 安装失败：${it.message}")
            false
        }
    }

    suspend fun installBlutter(
        release: ReverseReleaseInfo? = null,
        force: Boolean = false,
        onLog: (String) -> Unit
    ): Boolean = withContext(Dispatchers.IO) {
        if (isBlutterReady() && !force) {
            onLog("Blutter 已安装：${blutterDir.absolutePath}")
            return@withContext true
        }
        runCatching {
            if (!isContainerReady()) error("容器未就绪：先在「终端」完成容器初始化")
            rootDir.mkdirs()
            val blutterContainer = "$CONTAINER_HOME/blutter"

            onLog("检查/安装 Blutter 的 Debian/Ubuntu 构建依赖…")
            val depsResult = shWithExit(
                "if [ -f /etc/alpine-release ]; then echo 'Alpine 不适合 Blutter，请使用 Ubuntu 24.04/26.04 或 Debian 13+'; exit 3; fi; " +
                    "if ! command -v apt-get >/dev/null 2>&1; then echo 'Blutter 需要 apt-get 环境（Debian/Ubuntu）'; exit 4; fi; " +
                    ". /etc/os-release 2>/dev/null || true; " +
                    "echo \"OS: \${PRETTY_NAME:-unknown}\"; " +
                    "echo \"ARCH: \$(uname -m)\"; " +
                    "if [ -f /root/.aicode/lib/env-common.sh ]; then . /root/.aicode/lib/env-common.sh; detect_pmgr; pick_mirror; setup_mirror || true; fi; " +
                    "DEBIAN_FRONTEND=noninteractive dpkg --configure -a --force-confdef --force-confold || exit 9; " +
                    "apt-get update -y || exit 6; " +
                    "DEBIAN_FRONTEND=noninteractive apt-get -f install -y --no-install-recommends -qq || exit 10; " +
                    "DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends -qq " +
                    "python3-pyelftools python3-requests git cmake ninja-build build-essential pkg-config libicu-dev libcapstone-dev || exit 7; " +
                    "if ! command -v g++ >/dev/null 2>&1; then echo '缺少 g++ 编译器'; exit 8; fi; " +
                    "ver=\$(g++ -dumpversion | cut -d. -f1); " +
                    "if [ \"\${ver:-0}\" -lt 13 ]; then echo \"Blutter 需要 g++>=13，当前 g++ 版本=\${ver:-缺失}；请切换到内置 Ubuntu 24.04 或 Debian 13+ 容器后重试\"; exit 5; fi; " +
                    "g++ --version | head -n1; echo __AICODE_EXIT__:0",
                900_000L
            )
            val deps = depsResult.output
            onLog(deps.take(600))
            if (!deps.contains("__AICODE_EXIT__:0")) {
                val detail = deps.trim().ifBlank {
                    "命令退出码=${depsResult.exitCode ?: "null"}，且没有返回诊断输出"
                }
                error("Blutter 环境准备失败（退出码 ${depsResult.exitCode ?: "未知"}）：${detail.takeLast(1_000)}")
            }

            val existingRepo = shWithExit("test -d '$blutterContainer/.git'").exitCode == 0
            if (existingRepo) {
                onLog("从上游 main 拉取 Blutter 更新…")
            } else {
                blutterDir.deleteRecursively()
                onLog("克隆 worawit/blutter main 分支…")
            }
            val cloneResult = shWithExit(
                if (existingRepo) {
                    "git -C '$blutterContainer' pull --ff-only origin main && git -C '$blutterContainer' rev-parse --short=12 HEAD"
                } else {
                    "rm -rf '$blutterContainer'; git clone --depth 1 --branch main https://github.com/worawit/blutter.git '$blutterContainer' && " +
                        "git -C '$blutterContainer' rev-parse --short=12 HEAD"
                },
                600_000L
            )
            val clone = cloneResult.output
            onLog(clone.take(300))
            if (cloneResult.exitCode != 0) {
                error("Blutter 克隆/拉取失败（退出码 ${cloneResult.exitCode ?: "未知"}）：${clone.takeLast(1_000)}")
            }
            val repoReady = shWithExit(
                "test -f '$blutterContainer/blutter.py' && test -d '$blutterContainer/.git' && echo __AICODE_EXIT__:0"
            )
            if (!repoReady.output.contains("__AICODE_EXIT__:0")) {
                error("容器内 Blutter 目录校验失败（退出码 ${repoReady.exitCode ?: "未知"}）：${repoReady.output.takeLast(1_000)}")
            }
            if (!blutterScript.exists()) {
                error("宿主侧看不到 Blutter 入口脚本：宿主=${blutterScript.absolutePath}，容器=$blutterContainer/blutter.py")
            }
            val version = Regex("\\b[0-9a-f]{12}\\b").find(clone)?.value ?: ReverseToolCatalog.BLUTTER_VERSION
            markInstalled(ReverseToolCatalog.BLUTTER, version)
            isBlutterReady()
        }.getOrElse {
            onLog("Blutter 安装/更新失败：${it.message}")
            false
        }
    }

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
            append("LD_LIBRARY_PATH='$CONTAINER_HOME/r2/usr/lib' '$CONTAINER_HOME/r2/usr/bin/r2' -q -e scr.color=0")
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

    suspend fun runDexFinder(
        target: File,
        query: String,
        extraArgs: String,
        mapping: File?,
        timeoutMs: Long = 180_000L
    ): String {
        if (!isDexFinderReady()) return "dexfinder 未安装：先去「逆向分析」安装"
        workDir.mkdirs()
        val stagedTarget = File(workDir, target.name)
        if (target.absolutePath != stagedTarget.absolutePath) target.copyTo(stagedTarget, overwrite = true)
        val stagedMapping = mapping?.let { source ->
            val staged = File(workDir, "mapping-${System.currentTimeMillis()}.txt")
            source.copyTo(staged, overwrite = true)
            staged
        }
        val cmd = buildString {
            append("'$CONTAINER_HOME/bin/dexfinder' --color never")
            append(" --dex-file '$CONTAINER_HOME/work/${stagedTarget.name.replace("'", "")}'")
            append(" --query '${query.replace("'", "'\\''")}'")
            if (stagedMapping != null) {
                append(" --mapping '$CONTAINER_HOME/work/${stagedMapping.name.replace("'", "")}'")
            }
            if (extraArgs.isNotBlank()) append(" $extraArgs")
        }
        return sh(cmd, timeoutMs)
    }

    /** 跑 Blutter：输入可以是 APK，也可以是含 libapp.so/libflutter.so 的 arm64-v8a 目录。 */
    suspend fun runBlutter(
        target: File,
        extraArgs: String,
        timeoutMs: Long = 900_000L
    ): String {
        if (!isBlutterReady()) return "Blutter 未安装：先去「逆向分析」安装"
        workDir.mkdirs()
        val stamp = System.currentTimeMillis()
        val stagedInput = if (target.isDirectory) {
            File(workDir, "blutter-input-$stamp").apply { mkdirs() }
        } else {
            File(workDir, "blutter-$stamp-${target.name}")
        }
        if (target.isDirectory) {
            copyDirectoryRecursively(target, stagedInput)
        } else {
            target.copyTo(stagedInput, overwrite = true)
        }
        val stagedOutput = File(workDir, "blutter-out-$stamp")
        val inputContainer = "$CONTAINER_HOME/" + stagedInput.relativeTo(rootDir).invariantSeparatorsPath
        val outputContainer = "$CONTAINER_HOME/" + stagedOutput.relativeTo(rootDir).invariantSeparatorsPath
        val args = extraArgs.trim()
        val cmd = buildString {
            append("python3 '$CONTAINER_HOME/blutter/blutter.py' '$inputContainer' '$outputContainer'")
            if (args.isNotBlank()) append(' ').append(args)
        }
        return sh(cmd, timeoutMs)
    }

    private fun copyDirectoryRecursively(source: File, destination: File) {
        source.listFiles()?.forEach { child ->
            val target = File(destination, child.name)
            if (child.isDirectory) {
                target.mkdirs()
                copyDirectoryRecursively(child, target)
            } else {
                child.copyTo(target, overwrite = true)
            }
        }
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
