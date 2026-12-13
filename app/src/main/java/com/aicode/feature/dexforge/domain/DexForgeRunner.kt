package com.aicode.feature.dexforge.domain

import android.content.Context
import android.content.Intent
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.unpack.UnpackAppInfo
import com.aicode.feature.unpack.UnpackEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile

/**
 * DEXFORGE 后端门面：Agent 工具和设置页工作台都调用这里。
 *
 * Root maps 内存雕刻为主，私有目录、VDEX/OAT、SO 为辅助通道；APK 静态提取只是免 Root 备用兜底。
 * 源码参考上游 DEXFORGE（MIT License, Copyright (c) 2026 738631760）。
 */
object DexForgeRunner {

    private const val MAX_REPORT_LINES = 300

    private data class EngineChoice(val engine: DexForgeEngine, val reason: String)

    private fun chooseAutoDexEngine(
        context: Context,
        packers: List<com.aicode.feature.unpack.PackerHit>,
        rootReady: Boolean,
        request: DexForgeRequest
    ): EngineChoice {
        if (!rootReady) {
            return EngineChoice(DexForgeEngine.DEEP, "Root 未就绪；先进入 maps/深度内存扫描，无产物时回退静态提取")
        }
        if (!DexForgeEbpfEngine.assetAvailable(context)) {
            return EngineChoice(DexForgeEngine.DEEP, "eBPF 资产不可用；使用 maps/深度匿名内存扫描")
        }
        val evidence = packers.flatMap { it.evidence }.joinToString(" ").lowercase()
        val ebpfHints = listOf("libjiagu", "libjiagu_art", "libjiagu_x86", "libprotectclass", "libexec", "libexecmain", "ijiami")
        if (ebpfHints.any { evidence.contains(it) }) {
            return EngineChoice(DexForgeEngine.EBPF, "壳特征命中 360 / 爱加密等指令抽取场景；eBPF uprobe 作为首选候选，失败后仍回退内存扫描")
        }
        return EngineChoice(DexForgeEngine.DEEP, "未命中 eBPF 指令抽取特征；先做 maps / 深度匿名内存扫描")
    }

    private fun ebpfSoRecommended(packers: List<com.aicode.feature.unpack.PackerHit>): Boolean {
        return packers.any { hit -> hit.evidence.any { evidence -> evidence.startsWith("lib") } }
    }

    suspend fun listApps(context: Context, includeSystem: Boolean): List<DexForgeAppInfo> =
        withContext(Dispatchers.IO) {
            UnpackEngine.listApps(context, includeSystem).map { it.toDexForgeApp() }
        }

    suspend fun inspectTarget(context: Context, packageName: String): DexForgeTargetStatus =
        withContext(Dispatchers.IO) {
            val pkg = packageName.trim()
            if (pkg.isBlank()) return@withContext DexForgeTargetStatus()
            val app = listApps(context, true).firstOrNull { it.packageName == pkg }
            val apks = UnpackEngine.acquireApks(context, pkg)
            val packers = UnpackEngine.detectPackers(apks)
                .map { DexForgePackerHit(it.name, it.evidence) }
            DexForgeTargetStatus(
                app = app,
                pids = runningPids(pkg),
                packers = packers,
                apkCount = apks.size
            )
        }

    suspend fun runningPids(packageName: String): List<Int> = withContext(Dispatchers.IO) {
        if (!UnpackEngine.isRootReady()) return@withContext emptyList()
        val output = PrivilegedCommandGuard.runShell(
            action = "RootPids",
            command = "pidof $packageName",
            timeoutMs = 10_000L,
            pkg = packageName,
            description = "查询目标进程 PID"
        ).output.trim()
        output.split(Regex("\\s+"))
            .filter { it.isNotBlank() }
            .mapNotNull { it.toIntOrNull() }
    }

    suspend fun launchTarget(context: Context, packageName: String): Boolean = withContext(Dispatchers.IO) {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName.trim()) ?: return@withContext false
        runCatching {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.isSuccess
    }

    suspend fun detectFridaEnv(): DexForgeFridaEnv = withContext(Dispatchers.IO) {
        DexForgeFridaEngine.detect()
    }

    suspend fun inspectTerminalRuntimes(runtimes: List<TerminalRuntime>): List<TerminalRuntime> =
        withContext(Dispatchers.IO) {
            DexForgeFridaEngine.inspectTerminalRuntimes(runtimes)
        }

    suspend fun setupFrida(context: Context) = withContext(Dispatchers.IO) {
        val source = DexForgeSettingsRepository(context).fridaDownloadSource
        DexForgeFridaEngine.setup(context, downloadSource = source)
    }

    suspend fun run(context: Context, request: DexForgeRequest): DexForgeResult = withContext(Dispatchers.IO) {
        val log = DexForgeRunLog()
        val pkg = request.packageName.trim()
        if (pkg.isBlank()) {
            return@withContext errorResult("缺少目标包名", "请先选择或输入目标应用包名", log)
        }
        if (!pkg.matches(Regex("[A-Za-z0-9._]+"))) {
            return@withContext errorResult("包名格式不正确", "包名只能包含字母、数字、点和下划线：$pkg", log)
        }
        log.info("目标：$pkg")

        val rootReady = UnpackEngine.isRootReady()
        if (request.engine.rootRequired && !rootReady) {
            log.error("该引擎需要 Root；Shizuku 不能替代 Root 读取目标进程内存")
            return@withContext errorResult(
                title = "Root 未就绪",
                detail = "请先在 Root 权限页面授权 su；当前引擎：${request.engine.label}。备用静态提取不需要 Root，但不适合加固样本。",
                log = log,
                rootReady = false
            )
        }

        val apks = UnpackEngine.acquireApks(context, pkg)
        if (apks.isEmpty()) {
            log.error("取不到目标 APK：包不存在，或当前应用无权读取安装路径")
            return@withContext errorResult("APK 不存在", "无法获取 $pkg 的 APK 路径；请确认包名正确。", log)
        }
        val packers = UnpackEngine.detectPackers(apks)
        if (packers.isNotEmpty()) {
            log.info("壳特征：${packers.joinToString { it.name }}")
        }

        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val outDir = File(context.filesDir, "dexforge/${safeName(pkg)}/$stamp")
        outDir.mkdirs()

        val result = when (request.engine) {
            DexForgeEngine.APK -> runStatic(context, apks, outDir, request, log)
            DexForgeEngine.MAPPING, DexForgeEngine.DEEP, DexForgeEngine.AUTO ->
                runMemory(context, pkg, outDir, request, rootReady, log, packers)
            DexForgeEngine.FILES -> runPrivateFiles(pkg, outDir, request, log)
            DexForgeEngine.VDEX -> runVdex(pkg, outDir, request, log)
            DexForgeEngine.SO -> runSo(context, apks, pkg, outDir, request, log, packers)
            DexForgeEngine.FRIDA -> runFrida(context, pkg, outDir, request, rootReady, log, packers)
            DexForgeEngine.EBPF -> runEbpf(context, pkg, outDir, request, rootReady, log, packers)
        }

        val dexFiles = collectFiles(outDir, listOf("dex", "vdex", "odex"))
        val soFiles = collectFiles(outDir, listOf("so"))
        val hasProduct = dexFiles.isNotEmpty() || soFiles.isNotEmpty()
        val effectiveOk = result.ok && hasProduct
        val report = writeReport(outDir, request, packers, result, dexFiles, soFiles, log)
        val exported = if (request.export) {
            UnpackEngine.exportToExternal(context, outDir, "dexforge-${safeName(pkg)}-$stamp")
        } else null

        result.copy(
            ok = effectiveOk,
            outDir = outDir.absolutePath,
            dexFiles = dexFiles,
            soFiles = soFiles,
            packers = packers.map { DexForgePackerHit(it.name, it.evidence) },
            logs = log.snapshot(),
            rootReady = rootReady,
            selectedEngineId = result.selectedEngineId.ifBlank { request.engine.id },
            selectionReason = result.selectionReason.ifBlank {
                if (request.engine == DexForgeEngine.AUTO) "智能编排：按壳特征、Root/资产状态与产物结果选择链路" else "手动指定引擎"
            },
            exportedDir = exported?.absolutePath,
            fridaEnv = result.fridaEnv,
            detail = buildString {
                appendLine(result.detail.trim())
                appendLine()
                append("报告：${report.absolutePath}")
                appendLine()
                append(log.tail(80))
            }.trim()
        )
    }

    private suspend fun runFrida(
        context: Context,
        pkg: String,
        outDir: File,
        request: DexForgeRequest,
        rootReady: Boolean,
        log: DexForgeRunLog,
        packers: List<com.aicode.feature.unpack.PackerHit>
    ): DexForgeResult {
        val scriptName = request.fridaScript.trim().ifBlank { DexForgeFridaEngine.SCRIPT_NAMES.first() }
        val validatedScript = DexForgeFridaEngine.SCRIPT_NAMES.firstOrNull { it == scriptName }
            ?: DexForgeFridaEngine.SCRIPT_NAMES.first()

        log.info("检测 Frida 环境")
        val detected = DexForgeFridaEngine.detect()
        log.info("Frida 环境：${detected.summary}")
        if (!detected.usable) {
            val detail = buildString {
                appendLine("未检测到可用 Frida 客户端。需要 frida-server，以及 frida CLI、frida-inject 或 Python 宿主之一。")
                appendLine("server：${detected.serverPath.ifBlank { "未找到" }}")
                appendLine("cli：${detected.cliPath.ifBlank { "未找到" }}")
                appendLine("inject：${detected.injectPath.ifBlank { "未找到" }}")
                appendLine("Python 宿主：${detected.hostPythonPath.ifBlank { "未找到" }}${if (detected.hostVersion.isNotBlank()) "（frida $detected.hostVersion）" else ""}")
                append("可在 Termux-X / Termux / ZeroTermux 部署 Python 宿主，或在 /data/local/tmp 与终端 usr/bin 放置原生 frida-server、frida-inject；脚本模式失败后可选择 Root 原生内存引擎。")
            }
            return DexForgeResult(
                ok = false,
                title = "Frida 环境不可用",
                detail = detail,
                logs = log.snapshot(),
                rootReady = rootReady,
                engineLabel = request.engine.label,
                fridaEnv = detected
            )
        }

        val env = DexForgeFridaEngine.ensureServer(detected)
        DexForgeFridaEngine.prepareBinary(env.injectPath)
        if (!env.running) {
            return DexForgeResult(
                ok = false,
                title = "frida-server 未运行",
                detail = "已找到 server：${env.serverPath}，但启动后仍未检测到进程；请检查 SELinux、二进制架构和日志。",
                logs = log.snapshot(),
                rootReady = rootReady,
                engineLabel = request.engine.label,
                fridaEnv = env
            )
        }

        var pid = runningPids(pkg).firstOrNull()
        if (pid == null && request.launchIfNeeded) {
            log.info("目标未运行，等待启动窗口")
            launchTarget(context, pkg)
            delay((request.waitSeconds.coerceIn(1, 30) * 1000L))
            pid = runningPids(pkg).firstOrNull()
        }
        if (pid == null && !env.hasCli && !env.hasHost) {
            return DexForgeResult(
                ok = false,
                title = "目标进程不存在",
                detail = "frida-inject 需要已运行的 PID；请先启动目标应用，或安装 frida CLI / Python 宿主使用 spawn 模式。",
                logs = log.snapshot(),
                rootReady = rootReady,
                engineLabel = request.engine.label,
                fridaEnv = env
            )
        }

        val localScript = DexForgeFridaEngine.writeScript(context, validatedScript) ?: File("")
        if (!localScript.exists()) {
            return DexForgeResult(
                ok = false,
                title = "Frida 脚本写入失败",
                detail = "内置脚本 $validatedScript 无法复制到应用缓存目录。",
                logs = log.snapshot(),
                rootReady = rootReady,
                engineLabel = request.engine.label,
                fridaEnv = env
            )
        }
        val remoteScript = DexForgeFridaEngine.pushScript(localScript, validatedScript)
        if (remoteScript.isBlank()) {
            return DexForgeResult(
                ok = false,
                title = "Frida 脚本推送失败",
                detail = "脚本无法复制到 /data/local/tmp；请确认 Root 可写该目录。",
                logs = log.snapshot(),
                rootReady = rootReady,
                engineLabel = request.engine.label,
                fridaEnv = env
            )
        }

        log.info("注入脚本：$validatedScript（PID：${pid ?: "spawn"}）")
        val hostLocal = DexForgeFridaEngine.writeHostScript(context)
        val remoteHost = hostLocal?.let { DexForgeFridaEngine.pushScript(it, "dexforge_host.py") }.orEmpty()
        val hostEnabled = env.hasHost && remoteHost.isNotBlank()
        val hostOutDir = File(outDir, "frida-host")
        val injectOutput = if (hostEnabled) {
            hostOutDir.mkdirs()
            val hostPrefix = env.hostPythonPath.substringBeforeLast("/bin/")
            val targetArg = if (pid != null) "-p $pid" else "-f $pkg"
            val timeoutMs = (request.waitSeconds + 10) * 1000L
            val hostCommand = buildString {
                append("env PATH=$hostPrefix/bin:/system/bin ")
                append(env.hostPythonPath)
                append(' ')
                append(remoteHost)
                append(' ')
                append(targetArg)
                append(" -l ")
                append(remoteScript)
                append(" -o ")
                append(hostOutDir.absolutePath)
                append(" --seconds ")
                append(request.waitSeconds + 10)
            }
            log.info("启动 Python 宿主接收 Frida send() 产物：${if (pid != null) "PID $pid" else "spawn $pkg"}")
            PrivilegedCommandGuard.runShell(
                action = "FridaHost",
                command = hostCommand,
                timeoutMs = timeoutMs,
                pkg = pkg,
                description = "启动 Python 宿主接收 Frida 产物"
            ).output
        } else {
            DexForgeFridaEngine.inject(
                packageName = pkg,
                pid = pid ?: -1,
                remoteScript = remoteScript,
                env = env,
                timeoutSeconds = request.waitSeconds + 10
            )
        }
        log.raw(injectOutput.takeLast(1_200))
        if (hostEnabled) {
            log.info("Python 宿主产物目录：${hostOutDir.absolutePath}")
        } else {
            log.warn("Frida 脚本产物依赖宿主消息通道；本端继续执行 Root 内存雕刻兜底")
        }
        val memory = runMemory(context, pkg, outDir, request, rootReady, log, packers)
        return memory.copy(
            title = if (memory.title.isBlank()) "Frida 注入完成" else "Frida 注入完成；${memory.title}",
            fridaEnv = env
        )
    }

    private suspend fun runEbpf(
        context: Context,
        pkg: String,
        outDir: File,
        request: DexForgeRequest,
        rootReady: Boolean,
        log: DexForgeRunLog,
        packers: List<com.aicode.feature.unpack.PackerHit>
    ): DexForgeResult {
        val ebpf = DexForgeEbpfEngine.dump(context, pkg, outDir, request, log)
        if (ebpf.ok) return ebpf
        log.warn("eBPF 未产出，回退 maps / 深度内存扫描与 Root Dumper")
        val memory = runMemory(context, pkg, outDir, request, rootReady, log, packers)
        return memory.copy(title = "eBPF 未产出；${memory.title}")
    }

    private suspend fun runStatic(
        context: Context,
        apks: List<File>,
        outDir: File,
        request: DexForgeRequest,
        log: DexForgeRunLog
    ): DexForgeResult {
        log.info("执行备用 APK 静态提取（免 Root）")
        val dex = UnpackEngine.staticExtract(apks, File(outDir, "apk-static"))
        return if (dex.isNotEmpty()) {
            log.ok("备用静态提取 ${dex.size} 个 DEX；加固包通常只有壳 DEX")
            DexForgeResult(
                ok = true,
                title = "备用静态提取完成",
                detail = "已从 APK 原始 classes*.dex 提取 ${dex.size} 个文件。这是兜底通道；加固样本需 Root 内存引擎才能拿到业务 DEX。",
                logs = log.snapshot(),
                engineLabel = request.engine.label
            )
        } else {
            log.warn("APK 内未发现有效 classes*.dex")
            DexForgeResult(
                ok = false,
                title = "备用静态提取为空",
                detail = "APK 中没有可提取的有效 classes*.dex；请改用 Root 内存 maps 扫描。",
                logs = log.snapshot(),
                engineLabel = request.engine.label
            )
        }
    }

    private suspend fun runMemory(
        context: Context,
        pkg: String,
        outDir: File,
        request: DexForgeRequest,
        rootReady: Boolean,
        log: DexForgeRunLog,
        packers: List<com.aicode.feature.unpack.PackerHit>
    ): DexForgeResult {
        if (!rootReady) {
            val static = runStatic(context, UnpackEngine.acquireApks(context, pkg), outDir, request, log)
            return static.copy(title = "未 Root，已退回备用静态提取", rootReady = false)
        }

        var selectedEngine = request.engine
        var selectionReason = if (request.engine == DexForgeEngine.AUTO) {
            val choice = chooseAutoDexEngine(context, packers, rootReady, request)
            selectedEngine = choice.engine
            log.info("AUTO 选路：${choice.engine.label} — ${choice.reason}")
            choice.reason
        } else {
            "手动指定 ${request.engine.label}"
        }

        if (request.engine == DexForgeEngine.AUTO && selectedEngine == DexForgeEngine.EBPF) {
            val ebpf = DexForgeEbpfEngine.dump(context, pkg, outDir, request, log)
            if (ebpf.ok) {
                return ebpf.copy(selectedEngineId = DexForgeEngine.EBPF.id, selectionReason = selectionReason)
            }
            log.warn("eBPF 未产出，继续 maps / 深度内存扫描")
        }

        val memoryDir = File(outDir, "memory")
        val initialDeep = request.engine == DexForgeEngine.DEEP
        var scanner = DexForgeMemoryScanner.scan(
            packageName = pkg,
            outDir = memoryDir,
            deep = initialDeep,
            waitSeconds = request.waitSeconds,
            rounds = request.rounds,
            maxScanMb = request.maxScanMb,
            launchIfNeeded = request.launchIfNeeded,
            log = log,
            strongCapture = request.strongCapture,
            pollIntervalMs = request.pollIntervalMs
        )
        if (!initialDeep && scanner.dexFiles.isEmpty()) {
            log.warn("基础 maps 扫描为空，补跑深度匿名内存扫描")
            scanner = DexForgeMemoryScanner.scan(
                packageName = pkg,
                outDir = memoryDir,
                deep = true,
                waitSeconds = request.waitSeconds,
                rounds = request.rounds,
                maxScanMb = request.maxScanMb,
                launchIfNeeded = request.launchIfNeeded,
                log = log,
                strongCapture = request.strongCapture,
                pollIntervalMs = request.pollIntervalMs
            )
        }
        if (scanner.dexFiles.isNotEmpty()) {
            return DexForgeResult(
                ok = true,
                title = scanner.title,
                detail = scanner.detail,
                logs = log.snapshot(),
                rootReady = true,
                engineLabel = selectedEngine.label,
                selectedEngineId = selectedEngine.id,
                selectionReason = selectionReason
            )
        }

        log.warn("DEXFORGE maps 扫描未产出，回退现有 Root Dumper")
        val outcome = UnpackEngine.rootMemoryDump(
            context = context,
            packageName = pkg,
            outDir = memoryDir,
            launchIfNeeded = request.launchIfNeeded,
            waitSeconds = request.waitSeconds,
            timeoutMs = (request.waitSeconds + 90).toLong() * request.rounds.coerceIn(1, 3)
        )
        if (request.engine == DexForgeEngine.DEEP) {
            log.info("深度模式：补充扫描私有目录中的 DEX / VDEX")
            runPrivateFiles(pkg, outDir, request, log)
        }
        return DexForgeResult(
            ok = outcome.ok,
            title = outcome.title,
            detail = outcome.detail,
            logs = log.snapshot(),
            rootReady = true,
            engineLabel = selectedEngine.label,
            selectedEngineId = selectedEngine.id,
            selectionReason = selectionReason
        )
    }

    private suspend fun runPrivateFiles(
        pkg: String,
        outDir: File,
        request: DexForgeRequest,
        log: DexForgeRunLog
    ): DexForgeResult {
        log.info("扫描应用私有目录与外部私有目录")
        val target = File(outDir, "private-files")
        val cmd = buildString {
            append("mkdir -p '${target.absolutePath}'; ")
            append("for SRC in /data/data/$pkg /sdcard/Android/data/$pkg; do ")
            append("[ -d \"\$SRC\" ] || continue; ")
            append("find \"\$SRC\" -type f \\( -name '*.dex' -o -name '*.vdex' -o -name '*.odex' \\) 2>/dev/null | while read -r F; do ")
            append("REL=\${F#\$SRC/}; mkdir -p '${target.absolutePath}/\$(dirname \"\$REL\")'; cp -f \"\$F\" '${target.absolutePath}/\$REL' 2>/dev/null; done; done; ")
            append("chmod -R 755 '${target.absolutePath}' 2>/dev/null; echo PRIVATE_FILES_DONE")
        }
        val result = PrivilegedCommandGuard.runShell(
            action = "UnpackPrivateFiles",
            command = cmd,
            timeoutMs = 120_000L,
            pkg = pkg,
            description = "扫描并复制私有目录 DEX/VDEX/OAT"
        )
        log.raw(result.output.takeLast(600))
        return DexForgeResult(
            ok = result.exitCode == 0,
            title = "私有目录扫描完成",
            detail = result.output.takeLast(1_000),
            logs = log.snapshot(),
            rootReady = true,
            engineLabel = request.engine.label
        )
    }

    private suspend fun runVdex(
        pkg: String,
        outDir: File,
        request: DexForgeRequest,
        log: DexForgeRunLog
    ): DexForgeResult {
        log.info("提取 VDEX / OAT 编译产物")
        val target = File(outDir, "vdex-oat")
        val cmd = buildString {
            append("mkdir -p '${target.absolutePath}'; ")
            append("find /data/app -path '*$pkg*' -type f \\( -name '*.vdex' -o -name '*.odex' \\) 2>/dev/null | while read -r F; do ")
            append("REL=\${F#/data/app/}; mkdir -p '${target.absolutePath}/\$(dirname \"\$REL\")'; cp -f \"\$F\" '${target.absolutePath}/\$REL' 2>/dev/null; done; ")
            append("find /data/data/$pkg -type f \\( -name '*.vdex' -o -name '*.odex' \\) 2>/dev/null | while read -r F; do ")
            append("REL=\${F#/data/data/$pkg/}; mkdir -p '${target.absolutePath}/\$(dirname \"\$REL\")'; cp -f \"\$F\" '${target.absolutePath}/\$REL' 2>/dev/null; done; ")
            append("chmod -R 755 '${target.absolutePath}' 2>/dev/null; echo VDEX_DONE")
        }
        val result = PrivilegedCommandGuard.runShell(
            action = "UnpackVdex",
            command = cmd,
            timeoutMs = 120_000L,
            pkg = pkg,
            description = "提取 VDEX/OAT 编译产物"
        )
        log.raw(result.output.takeLast(600))
        return DexForgeResult(
            ok = result.exitCode == 0,
            title = "VDEX / OAT 提取完成",
            detail = result.output.takeLast(1_000),
            logs = log.snapshot(),
            rootReady = true,
            engineLabel = request.engine.label
        )
    }

    private suspend fun runSo(
        context: Context,
        apks: List<File>,
        pkg: String,
        outDir: File,
        request: DexForgeRequest,
        log: DexForgeRunLog,
        packers: List<com.aicode.feature.unpack.PackerHit>
    ): DexForgeResult {
        log.info("先转储 APK 内置 SO 与运行时 maps SO；eBPF dumpso 仅在 maps 未取到且命中 native 壳特征时补充")
        val apkSo = File(outDir, "so/apk")
        apks.forEach { apk ->
            runCatching {
                ZipFile(apk).use { zip ->
                    zip.entries().asSequence()
                        .filter { entry -> !entry.isDirectory && entry.name.startsWith("lib/arm64-v8a/") && entry.name.endsWith(".so") }
                        .forEach { entry ->
                            val target = File(apkSo, entry.name.substringAfterLast('/'))
                            zip.getInputStream(entry).use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                        }
                }
            }
        }
        val runtimeSo = File(outDir, "so/runtime")
        val cmd = buildString {
            append("mkdir -p '${runtimeSo.absolutePath}'; ")
            append("PIDS=\$(pidof $pkg); ")
            append("for P in \$PIDS; do cat /proc/\$P/maps 2>/dev/null; done | grep -E '\\.so\\b' | awk '{print \$6}' | sort -u | while read -r S; do ")
            append("[ -f \"\$S\" ] && cp -f \"\$S\" '${runtimeSo.absolutePath}/\$(basename \"\$S\")' 2>/dev/null; done; ")
            append("chmod -R 755 '${File(outDir, "so").absolutePath}' 2>/dev/null; echo SO_DONE")
        }
        val shellResult = PrivilegedCommandGuard.runShell(
            action = "UnpackRuntimeSo",
            command = cmd,
            timeoutMs = 120_000L,
            pkg = pkg,
            description = "复制运行时 maps 中的 native SO"
        )
        log.raw(shellResult.output.takeLast(600))
        val mapsSo = collectFiles(outDir, listOf("so"))
        if (UnpackEngine.isRootReady() && mapsSo.isEmpty() && (ebpfSoRecommended(packers) || request.dumpSo)) {
            log.info("APK / runtime maps 未取到 SO；按 native 壳特征补充 eBPF dumpso")
            DexForgeEbpfEngine.dump(context, pkg, outDir, request.copy(dumpSo = true), log)
        }
        return DexForgeResult(
            ok = collectFiles(outDir, listOf("so")).isNotEmpty(),
            title = "SO 转储完成",
            detail = shellResult.output.takeLast(1_000),
            logs = log.snapshot(),
            rootReady = true,
            engineLabel = request.engine.label,
            selectedEngineId = request.engine.id,
            selectionReason = if (ebpfSoRecommended(packers)) "native 壳特征命中；先 maps SO，无产物再补充 eBPF dumpso" else "按 APK 内置库与运行时 maps 选择 SO 来源"
        )
    }

    private fun collectFiles(dir: File, suffixes: List<String>): List<DexForgeFileInfo> {
        return dir.walkTopDown()
            .filter { it.isFile && suffixes.any { suffix -> it.name.endsWith(".$suffix") } }
            .map { file ->
                DexForgeFileInfo(
                    relativePath = file.relativeTo(dir).path,
                    name = file.name,
                    sizeBytes = file.length(),
                    sha256 = sha256File(file),
                    source = friendlySource(file.parentFile?.name ?: dir.name)
                )
            }
            .sortedBy { it.relativePath }
            .toList()
    }

    private fun friendlySource(name: String): String = when (name) {
        "ebpf" -> "eBPF uprobe / maps-only"
        "memory" -> "内存 maps 扫描"
        "apk-static" -> "APK 静态提取"
        "private-files" -> "私有目录"
        "vdex-oat" -> "VDEX / OAT"
        "apk" -> "APK 内置 SO"
        "runtime" -> "运行时 maps SO"
        else -> name
    }

    private fun writeReport(
        outDir: File,
        request: DexForgeRequest,
        packers: List<com.aicode.feature.unpack.PackerHit>,
        result: DexForgeResult,
        dexFiles: List<DexForgeFileInfo>,
        soFiles: List<DexForgeFileInfo>,
        log: DexForgeRunLog
    ): File {
        val report = File(outDir, "report.txt")
        report.writeText(buildString {
            appendLine("DEXFORGE report")
            appendLine("package: ${request.packageName}")
            appendLine("engine: ${request.engine.label} (${request.engine.id})")
            appendLine("rootReady: ${result.rootReady}")
            appendLine("ok: ${result.ok}")
            appendLine("title: ${result.title}")
            appendLine()
            if (packers.isNotEmpty()) {
                appendLine("packers:")
                packers.forEach { hit ->
                    appendLine("- ${hit.name}: ${hit.evidence.joinToString(", ")}")
                }
                appendLine()
            }
            appendLine("DEX files (${dexFiles.size}):")
            dexFiles.forEach { appendLine("- ${it.relativePath} | ${it.sizeBytes} bytes | ${it.sha256}") }
            appendLine()
            appendLine("SO files (${soFiles.size}):")
            soFiles.forEach { appendLine("- ${it.relativePath} | ${it.sizeBytes} bytes | ${it.sha256}") }
            appendLine()
            appendLine("logs:")
            log.snapshot().takeLast(MAX_REPORT_LINES).forEach { appendLine(it) }
        })
        return report
    }

    private fun sha256File(file: File): String {
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrDefault("")
    }

    private fun errorResult(
        title: String,
        detail: String,
        log: DexForgeRunLog,
        rootReady: Boolean = false
    ): DexForgeResult = DexForgeResult(
        ok = false,
        title = title,
        detail = detail,
        logs = log.snapshot(),
        rootReady = rootReady
    )

    private fun safeName(pkg: String): String =
        pkg.replace(Regex("[^A-Za-z0-9._-]"), "_")

    private fun UnpackAppInfo.toDexForgeApp() = DexForgeAppInfo(
        packageName = packageName,
        label = label,
        versionName = versionName,
        apkPath = apkPath,
        isSystem = isSystem
    )
}
