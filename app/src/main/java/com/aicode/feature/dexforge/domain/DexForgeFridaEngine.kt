package com.aicode.feature.dexforge.domain

import android.content.Context
import android.os.Build
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.reverse.ReverseDownloadSettingsRepository
import com.aicode.feature.root.domain.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.tukaani.xz.XZInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Frida 环境探测、客户端安装向导、脚本推送与注入封装。
 *
 * frida-server / frida-inject 不打进 APK；首次需要时由向导从官方 GitHub Release 下载、解压并释放到 /data/local/tmp。
 * 脚本通过 assets 打包，宿主消息回传与二进制保存依赖外部接收端；工作台在 Frida 无产物时回退 Root 原生内存雕刻。
 */
object DexForgeFridaEngine {

    const val RELEASE_PAGE_BASE = "https://github.com/frida/frida/releases/tag"
    private const val RELEASE_DOWNLOAD_BASE = "https://github.com/frida/frida/releases/download"
    const val BUNDLED_FRIDA_VERSION = "17.31.1"
    private const val BUNDLED_ARCH = "arm64"
    const val DOWNLOAD_OFFICIAL = "official"
    const val DOWNLOAD_MIRROR = "mirror"

    /** 按 kind / 版本 / 架构生成官方 Release 资产地址；版本或架构为空时回退到默认 arm64 版本。 */
    fun releaseAssetUrl(kind: String, version: String, arch: String): String {
        val safeVersion = version.ifBlank { BUNDLED_FRIDA_VERSION }
        val safeArch = arch.ifBlank { BUNDLED_ARCH }
        return "$RELEASE_DOWNLOAD_BASE/$safeVersion/$kind-$safeVersion-android-$safeArch.xz"
    }

    val SCRIPT_NAMES = listOf(
        "01_universal_dexdump.js",
        "02_loader_hook.js",
        "03_packer_360.js",
        "04_so_dump.js",
        "05_antidetect.js",
        "06_vendor_stub.js"
    )

    private val SERVER_CANDIDATES = listOf(
        "/data/local/tmp/frida-server",
        "/data/local/tmp/re.frida.server",
        "/data/adb/modules/frida-server/system/bin/frida-server",
        "/data/data/com.termux/files/usr/bin/frida-server",
        "/data/data/com.termux-x/files/usr/bin/frida-server",
        "/data/data/com.zerotermux/files/usr/bin/frida-server"
    )

    private val CLI_CANDIDATES = listOf(
        "/data/local/tmp/frida",
        "/data/data/com.termux/files/usr/bin/frida",
        "/data/data/com.termux-x/files/usr/bin/frida",
        "/data/data/com.zerotermux/files/usr/bin/frida",
        "/system/bin/frida"
    )

    private val INJECT_CANDIDATES = listOf(
        "/data/local/tmp/frida-inject",
        "/data/data/com.termux/files/usr/bin/frida-inject",
        "/data/data/com.termux-x/files/usr/bin/frida-inject",
        "/data/data/com.zerotermux/files/usr/bin/frida-inject"
    )

    private val PYTHON_CANDIDATES = listOf(
        "/data/data/com.termux/files/usr/bin/python3",
        "/data/data/com.termux-x/files/usr/bin/python3",
        "/data/data/com.zerotermux/files/usr/bin/python3"
    )

    fun isValidScript(name: String): Boolean = name.trim() in SCRIPT_NAMES

    suspend fun detect(): DexForgeFridaEnv = withContext(Dispatchers.IO) {
        val discovered = discoverInstalledBinaries()
        val serverPath = firstExisting(SERVER_CANDIDATES).ifBlank { discovered["frida-server"].orEmpty() }
        val cliPath = firstExisting(CLI_CANDIDATES).ifBlank { discovered["frida"].orEmpty() }
        val injectPath = firstExisting(INJECT_CANDIDATES).ifBlank { discovered["frida-inject"].orEmpty() }
        val hostPythonPath = firstExisting(PYTHON_CANDIDATES).ifBlank { discovered["python3"].orEmpty() }
        val running = PrivilegedCommandGuard.runShell(
            action = "FridaDetect",
            command = "ps -A -o NAME 2>/dev/null | grep -i frida | grep -v grep",
            timeoutMs = 10_000L,
            description = "检测 frida-server 进程"
        ).output.trim().lowercase().contains("frida")
        val version = when {
            cliPath.isNotBlank() -> versionOf(cliPath)
            serverPath.isNotBlank() -> versionOf(serverPath)
            else -> ""
        }
        val hostVersion = fridaPythonVersion(hostPythonPath)
        DexForgeFridaEnv(
            serverPath = serverPath,
            cliPath = cliPath,
            injectPath = injectPath,
            running = running,
            version = version,
            hostPythonPath = hostPythonPath,
            hostVersion = hostVersion
        )
    }

    /** 逐台检测终端前缀内的 Python 宿主、server、CLI 与 inject，用于卡片展示各自部署结果。 */
    suspend fun inspectTerminalRuntimes(runtimes: List<TerminalRuntime>): List<TerminalRuntime> =
        withContext(Dispatchers.IO) {
            runtimes.map { runtime ->
                if (!runtime.installed || runtime.dataDir.isBlank()) return@map runtime
                val binDir = "${runtime.dataDir}/files/usr/bin"
                val pythonPath = firstExisting(listOf("$binDir/python3"))
                val serverPath = firstExisting(listOf("$binDir/frida-server"))
                val cliPath = firstExisting(listOf("$binDir/frida"))
                val injectPath = firstExisting(listOf("$binDir/frida-inject"))
                runtime.copy(
                    hostPythonPath = pythonPath,
                    hostVersion = fridaPythonVersion(pythonPath),
                    serverPath = serverPath,
                    cliPath = cliPath,
                    injectPath = injectPath
                )
            }
        }

    suspend fun ensureServer(env: DexForgeFridaEnv): DexForgeFridaEnv {
        if (!env.hasServer || env.running) return env
        chmodBinary(env.serverPath)
        PrivilegedCommandGuard.runShell(
            action = "FridaServer",
            command = "nohup ${quote(env.serverPath)} -D >/dev/null 2>&1 &",
            timeoutMs = 10_000L,
            description = "启动 frida-server"
        )
        repeat(8) {
            val output = PrivilegedCommandGuard.runShell(
                action = "FridaServer",
                command = "ps -A -o NAME 2>/dev/null | grep -i frida | grep -v grep",
                timeoutMs = 5_000L,
                description = "确认 frida-server 已运行"
            ).output.trim().lowercase()
            if (output.contains("frida")) return env.copy(running = true)
            Thread.sleep(500)
        }
        return env.copy(running = false)
    }

    /**
     * 小白向导：识别 ABI/架构与 server 版本，从官方 Release 下载匹配的 frida-inject；
     * server 缺失时同时下载 frida-server，放入 /data/local/tmp 后复测环境。
     */
    suspend fun setup(
        context: Context,
        installMissingServer: Boolean = true,
        downloadSource: String = DOWNLOAD_OFFICIAL
    ): DexForgeFridaSetupResult =
        withContext(Dispatchers.IO) {
            val logs = mutableListOf<String>()
            fun log(line: String) = logs.add(line)

            val root = RootShell.detect()
            if (!root.ready) {
                return@withContext failure(
                    title = "Root 未就绪",
                    detail = "向导需要 Root 才能把客户端二进制复制到 /data/local/tmp；请先在 Root 授权页面允许 su。Root 内存扫描不依赖此向导。",
                    env = null,
                    logs = logs
                )
            }
            log("Root 已就绪：${root.detail.ifBlank { "uid=0" }}")

            val env = detect()
            log("初始检测：${env.summary}")

            val deviceAbi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
            val arch = deviceArch(deviceAbi)
            val serverVersion = versionOf(env.serverPath)
            // 向导固定以内置 Python 绑定版本为准；server/inject 必须与该版本一致，避免模块与二进制错配。
            val selectedVersion = BUNDLED_FRIDA_VERSION
            log("向导固定使用内置 Frida $selectedVersion；Python 绑定、server 与 inject 保持同版本")
            if (serverVersion.isNotBlank() && serverVersion != selectedVersion) {
                log("检测到已有 frida-server $serverVersion 与内置版本不一致；将释放 $selectedVersion 二进制")
            }

            val releaseUrl = "$RELEASE_PAGE_BASE/$selectedVersion"
            val mirrorRepository = ReverseDownloadSettingsRepository(context)
            fun resolveUrl(originalUrl: String): Pair<String, String> {
                if (downloadSource != DOWNLOAD_MIRROR) return originalUrl to "官方 GitHub"
                val mirror = mirrorRepository.load().activeMirror()
                return if (mirror != null) mirror.buildUrl(originalUrl) to mirror.name else originalUrl to "官方 GitHub"
            }
            val officialServerUrl = releaseAssetUrl("frida-server", selectedVersion, arch)
            val officialInjectUrl = releaseAssetUrl("frida-inject", selectedVersion, arch)
            val (resolvedServerUrl, serverSourceLabel) = resolveUrl(officialServerUrl)
            val (resolvedInjectUrl, injectSourceLabel) = resolveUrl(officialInjectUrl)
            var serverUrl = resolvedServerUrl
            var injectUrl = resolvedInjectUrl
            log("下载源：$serverSourceLabel${if (downloadSource == DOWNLOAD_MIRROR) "（项目镜像）" else "（官方 GitHub）"}")
            var current = env

            listOf(current.serverPath, current.injectPath).forEach { chmodBinary(it) }

            val serverMismatch = current.hasServer && !versionMatches(current.serverPath, selectedVersion)
            if (installMissingServer && (!current.hasServer || serverMismatch)) {
                log(if (current.hasServer) "frida-server 版本不一致；释放 $selectedVersion Android $arch" else "未找到 frida-server；从官方 Release 获取 $selectedVersion Android $arch")
                val serverWorkDir = File(context.cacheDir, "frida-setup")
                if (serverMismatch) {
                    PrivilegedCommandGuard.runShell(
                        action = "FridaServer",
                        command = "pkill -f frida-server",
                        timeoutMs = 5_000L,
                        description = "停止旧版本 frida-server"
                    )
                    log("已停止旧版本 frida-server，准备释放 $selectedVersion")
                }
                val bundledServer = releaseBundledBinary(
                    context,
                    "frida-server",
                    arch,
                    selectedVersion,
                    logs
                )
                val serverAsset = bundledServer ?: downloadAsset(
                    kind = "frida-server",
                    arch = arch,
                    workDir = serverWorkDir,
                    logs = logs,
                    url = resolvedServerUrl
                ) ?: return@withContext failure(
                    title = "frida-server 准备失败",
                    detail = "frida-server 官方下载不可达；请检查网络，或手动从 $releaseUrl 下载 frida-server-$selectedVersion-android-$arch.xz。",
                    env = current,
                    logs = logs,
                    deviceAbi = deviceAbi,
                    arch = arch,
                    selectedVersion = selectedVersion,
                    serverVersion = serverVersion,
                    releaseUrl = releaseUrl
                )
                serverUrl = serverAsset.second
                if (!pushBinary(serverAsset.first, "/data/local/tmp/frida-server", logs)) {
                    return@withContext failure(
                        title = "frida-server 放置失败",
                        detail = "已下载解压，但 Root 复制到 /data/local/tmp/frida-server 失败；请确认 /data/local/tmp 可写。",
                        env = current,
                        logs = logs,
                        deviceAbi = deviceAbi,
                        arch = arch,
                        selectedVersion = selectedVersion,
                        serverVersion = serverVersion,
                        releaseUrl = releaseUrl,
                        serverUrl = serverUrl
                    )
                }
                serverAsset.first.delete()
                log("frida-server 已放到 /data/local/tmp/frida-server")
            } else if (current.hasServer) {
                log("已检测到 server：${current.serverPath}")
            }

            val injectMismatch = current.hasInject && !versionMatches(current.injectPath, selectedVersion)
            if (!current.hasInject || injectMismatch) {
                val injectWorkDir = File(context.cacheDir, "frida-setup")
                val bundledInject = releaseBundledInject(context, arch, selectedVersion, logs)
                val injectAsset = bundledInject ?: downloadAsset(
                    kind = "frida-inject",
                    arch = arch,
                    workDir = injectWorkDir,
                    logs = logs,
                    url = resolvedInjectUrl
                ) ?: return@withContext failure(
                    title = "frida-inject 释放失败",
                    detail = "frida-inject 官方下载不可达；可手动从 $releaseUrl 下载 frida-inject-$selectedVersion-android-$arch.xz。",
                    env = current,
                    logs = logs,
                    deviceAbi = deviceAbi,
                    arch = arch,
                    selectedVersion = selectedVersion,
                    serverVersion = serverVersion,
                    releaseUrl = releaseUrl,
                    serverUrl = serverUrl
                )
                injectUrl = injectAsset.second
                if (!pushBinary(injectAsset.first, "/data/local/tmp/frida-inject", logs)) {
                    return@withContext failure(
                        title = "frida-inject 放置失败",
                        detail = "已解压下载文件，但 Root 复制到 /data/local/tmp/frida-inject 失败；请确认 /data/local/tmp 可写。",
                        env = current,
                        logs = logs,
                        deviceAbi = deviceAbi,
                        arch = arch,
                        selectedVersion = selectedVersion,
                        serverVersion = serverVersion,
                        releaseUrl = releaseUrl,
                        serverUrl = serverUrl,
                        injectUrl = injectUrl
                    )
                }
                injectAsset.first.delete()
                log("frida-inject 已放到 /data/local/tmp/frida-inject")
            } else {
                log("已检测到 inject：${current.injectPath}")
            }

            current = detect()
            if (current.hasServer) current = ensureServer(current)
            val ok = current.usable
            DexForgeFridaSetupResult(
                ok = ok,
                title = if (ok) "Frida 客户端已就绪" else "Frida 仍不可用",
                detail = if (ok) {
                    if (current.hasHost) {
                        "已复测到 server 与 Python 宿主；运行时会推送并启动 dexforge_host.py 接收 Frida DEX/SO，Root 内存扫描作为兜底。"
                    } else {
                        "已复测到 server 与 CLI/inject；现在可以选择 Frida 脚本模式。脚本产物仍需外部 Python 宿主接收落盘，App 会继续 Root 内存雕刻兜底。"
                    }
                } else {
                    "复测后仍缺少可用客户端入口。请查看日志、架构和下载地址；当前可继续使用 Root 内存扫描。"
                },
                env = current,
                deviceAbi = deviceAbi,
                arch = arch,
                selectedVersion = selectedVersion,
                serverVersion = serverVersion,
                releaseUrl = releaseUrl,
                injectUrl = injectUrl,
                serverUrl = serverUrl,
                logs = logs
            )
        }

    suspend fun writeScript(context: Context, assetName: String): File? = withContext(Dispatchers.IO) {
        if (!isValidScript(assetName)) return@withContext null
        runCatching {
            val dir = File(context.cacheDir, "frida")
            dir.mkdirs()
            val target = File(dir, assetName)
            context.assets.open("dexforge/scripts/$assetName").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target
        }.getOrNull()
    }

    suspend fun writeHostScript(context: Context): File? = withContext(Dispatchers.IO) {
        runCatching {
            val dir = File(context.cacheDir, "frida")
            dir.mkdirs()
            val target = File(dir, "dexforge_host.py")
            context.assets.open("dexforge/tools/dexforge_host.py").use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
            target
        }.getOrNull()
    }

    suspend fun pushScript(local: File, remoteName: String): String = withContext(Dispatchers.IO) {
        val remote = "/data/local/tmp/dexforge-$remoteName"
        val result = PrivilegedCommandGuard.runShell(
            action = "FridaPush",
            command = "cp ${quote(local.absolutePath)} ${quote(remote)} && chmod 644 ${quote(remote)} && echo OK",
            timeoutMs = 15_000L,
            description = "推送 Frida 脚本到临时目录"
        )
        if (result.output.contains("OK")) remote else ""
    }

    suspend fun inject(
        packageName: String,
        pid: Int,
        remoteScript: String,
        env: DexForgeFridaEnv,
        timeoutSeconds: Int
    ): String = withContext(Dispatchers.IO) {
        val timeoutMs = timeoutSeconds.coerceIn(5, 120).toLong() * 1_000L
        val command = when {
            env.hasCli -> "${quote(env.cliPath)} -U -f ${quote(packageName)} -l ${quote(remoteScript)} --no-pause -q 2>&1"
            env.hasInject && pid > 0 -> "${quote(env.injectPath)} -p $pid -s ${quote(remoteScript)} 2>&1"
            else -> return@withContext ""
        }
        PrivilegedCommandGuard.runShell(
            action = "FridaInject",
            command = command,
            timeoutMs = timeoutMs,
            pkg = packageName,
            description = "向目标进程注入 Frida 脚本"
        ).output
    }

    internal fun firstExisting(paths: List<String>): String {
        paths.forEach { rawPath ->
            val path = rawPath.trim()
            if (path.isBlank() || !File(path).isAbsolute) return@forEach
            val normalized = runCatching { File(path).absolutePath }.getOrNull().orEmpty()
            if (normalized.isBlank()) return@forEach
            val exists = runCatching { File(normalized).exists() }.getOrDefault(false)
            if (exists) return normalized
        }
        return ""
    }

    internal fun discoverInstalledBinaries(): Map<String, String> {
        val discovered = linkedMapOf<String, String>()
        val dataRoots = runCatching { File("/data/data").listFiles() }.getOrNull().orEmpty()
        dataRoots.forEach { packageDir ->
            val binDir = File(packageDir, "files/usr/bin")
            if (!binDir.isDirectory) return@forEach
            listOf("frida-server", "frida", "frida-inject", "python3").forEach { name ->
                val binary = File(binDir, name)
                if (binary.exists()) {
                    discovered.putIfAbsent(name, binary.absolutePath)
                }
            }
        }

        val tmpFiles = runCatching { File("/data/local/tmp").listFiles() }.getOrNull().orEmpty()
        tmpFiles.forEach { file ->
            if (!file.exists()) return@forEach
            val name = file.name
            val kind = when {
                name.contains("frida-server") || name.startsWith("re.frida.server") -> "frida-server"
                name.contains("frida-inject") -> "frida-inject"
                name == "frida" -> "frida"
                else -> return@forEach
            }
            discovered.putIfAbsent(kind, file.absolutePath)
        }
        return discovered
    }

    private suspend fun versionOf(path: String): String {
        if (path.isBlank() || !File(path).exists()) return ""
        val output = PrivilegedCommandGuard.runShell(
            action = "FridaVersion",
            command = "${quote(path)} --version 2>/dev/null",
            timeoutMs = 10_000L,
            description = "读取 Frida 二进制版本"
        ).output.trim()
        return output.lineSequence().firstOrNull()
            ?.split(Regex("\\s+"))
            ?.firstOrNull { it.matches(Regex("\\d.*")) }
            .orEmpty()
    }

    suspend fun prepareBinary(path: String) = chmodBinary(path)

    private suspend fun chmodBinary(path: String) {
        if (path.isBlank()) return
        PrivilegedCommandGuard.runShell(
            action = "FridaBinary",
            command = "chmod 755 ${quote(path)} && restorecon ${quote(path)} 2>/dev/null; [ -x ${quote(path)} ] && echo CHMOD_OK",
            timeoutMs = 10_000L,
            description = "设置 Frida 二进制执行权限"
        )
    }

    private suspend fun versionMatches(path: String, expectedVersion: String): Boolean {
        val actual = versionOf(path)
        return actual.isBlank() || actual == expectedVersion
    }

    private suspend fun fridaPythonVersion(pythonPath: String): String {
        if (pythonPath.isBlank() || !File(pythonPath).exists()) return ""
        val code = "import frida; print(getattr(frida, '__version__', ''))"
        val output = PrivilegedCommandGuard.runShell(
            action = "FridaPython",
            command = "${quote(pythonPath)} -c ${quote(code)} 2>/dev/null",
            timeoutMs = 10_000L,
            description = "读取 Python Frida 绑定版本"
        ).output.trim()
        return output.lineSequence().firstOrNull { it.matches(Regex("\\d.*")) }.orEmpty()
    }

    private suspend fun releaseBundledInject(
        context: Context,
        arch: String,
        expectedVersion: String,
        logs: MutableList<String>
    ): Pair<File, String>? = releaseBundledBinary(
        context,
        "frida-inject",
        arch,
        expectedVersion,
        logs
    )

    private suspend fun releaseBundledBinary(
        context: Context,
        kind: String,
        arch: String,
        expectedVersion: String,
        logs: MutableList<String>
    ): Pair<File, String>? = withContext(Dispatchers.IO) {
        logs.add("$kind 未内置进 APK；按 $arch / $expectedVersion 从官方 Release 按需下载")
        null
    }

    private suspend fun downloadAsset(
        kind: String,
        arch: String,
        workDir: File,
        logs: MutableList<String>,
        url: String
    ): Pair<File, String>? = withContext(Dispatchers.IO) {
        runCatching {
            workDir.mkdirs()
            val asset = url.substringAfterLast('/')
            logs.add("下载地址：$url")
            val bytes = httpGet(url)
            val compressed = File(workDir, asset)
            compressed.writeBytes(bytes)
            val plain = File(workDir, kind)
            XZInputStream(compressed.inputStream().buffered()).use { input ->
                plain.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            compressed.delete()
            plain.setExecutable(true, false)
            plain.setReadable(true)
            logs.add("解压完成：${plain.length() / 1024} KB")
            plain to url
        }.onFailure { logs.add("下载/解压失败：${it.message ?: it.javaClass.simpleName}") }.getOrNull()
    }

    private suspend fun pushBinary(local: File, remote: String, logs: MutableList<String>): Boolean =
        withContext(Dispatchers.IO) {
            val command = buildString {
                append("cp -f ${quote(local.absolutePath)} ${quote(remote)} && ")
                append("chmod 755 ${quote(remote)} && ")
                append("chown root:root ${quote(remote)} 2>/dev/null; ")
                append("restorecon ${quote(remote)} 2>/dev/null; ")
                append("[ -x ${quote(remote)} ] && echo PUSH_OK")
            }
            val result = PrivilegedCommandGuard.runShell(
                action = "FridaPush",
                command = command,
                timeoutMs = 30_000L,
                description = "推送 Frida 二进制到临时目录"
            )
            logs.add(result.output.takeLast(300))
            result.output.contains("PUSH_OK")
        }

    private fun deviceArch(abi: String): String = when (abi) {
        "arm64-v8a" -> "arm64"
        "armeabi-v7a", "armeabi" -> "arm"
        "x86_64" -> "x86_64"
        "x86" -> "x86"
        else -> "arm64"
    }

    private fun httpGet(url: String): ByteArray {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 60_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "AiCode-DEXFORGE")
            }
            if (connection.responseCode != HttpURLConnection.HTTP_OK) {
                error("HTTP ${connection.responseCode}")
            }
            return connection.inputStream.use { it.readBytes() }
        } finally {
            connection?.disconnect()
        }
    }

    private fun failure(
        title: String,
        detail: String,
        env: DexForgeFridaEnv?,
        logs: List<String>,
        deviceAbi: String = "",
        arch: String = "",
        selectedVersion: String = "",
        serverVersion: String = "",
        releaseUrl: String = "",
        serverUrl: String = "",
        injectUrl: String = ""
    ) = DexForgeFridaSetupResult(
        ok = false,
        title = title,
        detail = detail,
        env = env,
        deviceAbi = deviceAbi,
        arch = arch,
        selectedVersion = selectedVersion,
        serverVersion = serverVersion,
        releaseUrl = releaseUrl,
        serverUrl = serverUrl,
        injectUrl = injectUrl,
        logs = logs
    )

    private fun quote(value: String): String = "'${value.replace("'", "'\"'\"'")}'"
}
