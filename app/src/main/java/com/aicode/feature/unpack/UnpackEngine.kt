package com.aicode.feature.unpack

import android.content.Context
import android.content.pm.PackageManager
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.root.domain.RootRunResult
import com.aicode.feature.root.domain.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipFile

/** 可供脱壳的目标应用。 */
data class UnpackAppInfo(
    val packageName: String,
    val label: String,
    val versionName: String,
    val apkPath: String,
    val isSystem: Boolean,
    val isRunning: Boolean = false
)

/** 命中的加固壳特征。 */
data class PackerHit(val name: String, val evidence: List<String>)

/** 一次脱壳执行的结果。 */
data class UnpackOutcome(
    val ok: Boolean,
    val title: String,
    val detail: String,
    val outDir: String? = null,
    val dexFiles: List<String> = emptyList(),
    val packers: List<PackerHit> = emptyList()
)

/**
 * 脱壳引擎：取包 / 壳检测 / 静态提取 / root 内存 dump。
 *
 * 通道能力（重要，别在 UI 里含糊）：
 * - root：可读目标进程内存，能拿到运行时解密后的 dex（真脱壳）。
 * - shizuku / 免 root：SELinux 不允许读别的进程内存，只能「取包 + 静态提取」，
 *   对已加固的包拿不到业务 dex —— 这是系统限制，不是实现偷懒。
 */
object UnpackEngine {

    private const val TAG = "UnpackEngine"
    private const val DUMPER_ASSET = "unpack/dumper.dex"
    private const val EBPF_ASSET = "unpack/eBPFDexDumper"
    private const val DUMPER_REMOTE = "/data/local/tmp/aicode_unpack/dumper.dex"
    private const val MAX_STATIC_DEX = 200

    /** 已知壳的特征：zip 条目路径里出现即判定。 */
    private val PACKER_SIGNATURES: List<Pair<String, List<String>>> = listOf(
        "360加固" to listOf("libjiagu", "libjiagu_art", "libjiagu_x86", "libprotectclass"),
        "腾讯乐固" to listOf("libshella", "libshellx", "libshell-super", "0oo00l111l1l", "libtosprotection"),
        "梆梆加固" to listOf("libdexhelper", "libsecexe", "libsecmain", "secneo", "libddog"),
        "爱加密" to listOf("libexec.so", "libexecmain", "ijiami.dat", "ijiami"),
        "网易易盾" to listOf("libnesec", "libnqshield"),
        "阿里聚安全" to listOf("libmobisec", "libmobisec.so"),
        "百度加固" to listOf("libbaiduprotect", "baiduprotect"),
        "娜迦" to listOf("libfdog", "libedog"),
        "顶象" to listOf("libx3g", "libx3g.so"),
        "DexProtector" to listOf("dexprotector", "libdexprotector"),
        "AppSealing" to listOf("libappsealing", "appsealing"),
        "Virbox" to listOf("libvdog", "virbox"),
        "几维安全" to listOf("libkwscmm", "libkwscr"),
        "珊瑚灵御" to listOf("libcoral", "coralreef")
    )

    suspend fun listApps(context: Context, includeSystem: Boolean = false): List<UnpackAppInfo> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val apps = runCatching {
                pm.getInstalledApplications(0)
            }.getOrDefault(emptyList())

            apps.asSequence()
                .filter { includeSystem || (it.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) == 0 }
                .filter { pm.getLaunchIntentForPackage(it.packageName) != null }
                .map { ai ->
                    UnpackAppInfo(
                        packageName = ai.packageName,
                        label = runCatching { ai.loadLabel(pm).toString() }.getOrDefault(ai.packageName),
                        versionName = runCatching {
                            pm.getPackageInfo(ai.packageName, 0).versionName.orEmpty()
                        }.getOrDefault(""),
                        apkPath = ai.sourceDir.orEmpty(),
                        isSystem = (ai.flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0
                    )
                }
                .sortedBy { it.label.lowercase() }
                .toList()
        }

    /** 取目标应用的全部 APK（base + split）。免 root 直接读 sourceDir，多数系统允许。 */
    suspend fun acquireApks(context: Context, packageName: String): List<File> =
        withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val info = runCatching {
                pm.getApplicationInfo(packageName, 0)
            }.getOrNull() ?: return@withContext emptyList()
            val paths = linkedSetOf<String>()
            info.sourceDir?.let(paths::add)
            info.splitSourceDirs?.let(paths::addAll)
            paths.map { File(it) }.filter { it.exists() && it.length() > 0 }
        }

    suspend fun detectPackers(apks: List<File>): List<PackerHit> = withContext(Dispatchers.IO) {
        val evidenceByName = linkedMapOf<String, MutableList<String>>()
        apks.forEach { apk ->
            runCatching {
                ZipFile(apk).use { zip ->
                    zip.entries().asSequence().forEach { entry ->
                        val name = entry.name.lowercase()
                        PACKER_SIGNATURES.forEach { (packer, keys) ->
                            if (keys.any { name.contains(it) }) {
                                evidenceByName.getOrPut(packer) { mutableListOf() }
                                    .add("${apk.name}: ${entry.name}")
                            }
                        }
                    }
                }
            }
        }
        evidenceByName.map { (name, ev) ->
            PackerHit(name, ev.distinct().take(6))
        }
    }

    /** 静态提取：把 apk 内 classes*.dex 原样取出。对加固包通常只有壳的 dex。 */
    suspend fun staticExtract(apks: List<File>, outDir: File): List<File> = withContext(Dispatchers.IO) {
        outDir.mkdirs()
        val written = mutableListOf<File>()
        apks.forEachIndexed { index, apk ->
            runCatching {
                ZipFile(apk).use { zip ->
                    zip.entries().asSequence()
                        .filter { entry ->
                            val n = entry.name
                            !entry.isDirectory && n.endsWith(".dex") && n.count { it == '/' } == 0
                        }
                        .take(MAX_STATIC_DEX)
                        .forEach { entry ->
                            val name = if (apks.size > 1) "apk${index}_${entry.name}" else entry.name
                            val target = File(outDir, name)
                            zip.getInputStream(entry).use { input ->
                                target.outputStream().use { output -> input.copyTo(output) }
                            }
                            if (isValidDex(target)) written.add(target) else target.delete()
                        }
                }
            }
        }
        written
    }

    /**
     * root 内存脱壳：把 dumper.dex 推到 /data/local/tmp，用 app_process 以 uid0 扫描目标进程内存。
     * 目标未运行时先拉起，等 5 秒再取 pid。
     */
    suspend fun rootMemoryDump(
        context: Context,
        packageName: String,
        outDir: File,
        launchIfNeeded: Boolean = true,
        waitSeconds: Int = 8,
        timeoutMs: Long = 240_000L
    ): UnpackOutcome = withContext(Dispatchers.IO) {
        val dumper = ensureDumperAsset(context)
            ?: return@withContext UnpackOutcome(
                ok = false, title = "脱壳失败", detail = "内置 dumper.dex 缺失（assets/unpack/dumper.dex）"
            )

        outDir.mkdirs()
        // 运行时脱壳：目标进程必须在跑（壳在启动后才把 dex 解密进内存）。
        // pidof 会返回同包的所有进程（主进程 + :push 之类），逐个扫，各自落到 pid_<pid>/ 下。
        val cmd = buildString {
            append("D=/data/local/tmp/aicode_unpack; mkdir -p \$D; ")
            append("cp '${dumper.absolutePath}' \$D/dumper.dex; chmod 644 \$D/dumper.dex; ")
            append("PIDS=\$(pidof $packageName); ")
            if (launchIfNeeded) {
                append("if [ -z \"\$PIDS\" ]; then monkey -p $packageName -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep $waitSeconds; PIDS=\$(pidof $packageName); fi; ")
            }
            append("if [ -z \"\$PIDS\" ]; then echo NO_PID; exit 3; fi; ")
            append("echo TARGET_PIDS=\$PIDS; ")
            append("for P in \$PIDS; do echo SCAN_PID=\$P; mkdir -p '${outDir.absolutePath}'/pid_\$P; ")
            append("CLASSPATH=\$D/dumper.dex /system/bin app_process /system/bin com.aicode.unpack.Dumper \$P '${outDir.absolutePath}'/pid_\$P; done; ")
            append("chmod -R 755 '${outDir.absolutePath}' 2>/dev/null; echo ALL_DONE")
        }

        val result = PrivilegedCommandGuard.runShell(
            action = "RootMemoryDump",
            command = cmd,
            timeoutMs = timeoutMs,
            pkg = packageName,
            description = "运行时内存扫描脱壳"
        )
        val dexFiles = outDir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".dex") }
            .sortedBy { it.path }
            .toList()
        val noPid = result.output.contains("NO_PID")
        val dumpedLine = result.output.lineSequence().firstOrNull { it.startsWith("RESULT ") }

        UnpackOutcome(
            ok = dexFiles.isNotEmpty(),
            title = when {
                dexFiles.isNotEmpty() -> "root 运行时脱壳完成"
                noPid -> "目标进程未启动"
                else -> "未 dump 到 dex"
            },
            detail = buildString {
                append(result.output.takeLast(1400))
                if (dumpedLine == null && dexFiles.isNotEmpty()) append("\n落盘 ${dexFiles.size} 个 dex")
            }.trim(),
            outDir = outDir.absolutePath,
            dexFiles = dexFiles.map { it.relativeTo(outDir).path }
        )
    }

    /**
     * 首选 root 引擎：eBPFDexDumper（github.com/chinleez/eBPFDexDumper-rs，GPL-3.0）。
     *
     * 和裸内存扫描的区别：它用 eBPF uprobe 挂在 ART 解释器/Nterp 上，边跑边记录「真正执行过的方法」，
     * 退出时把被壳抽掉的 code_item 字节码回填进 dex —— 指令抽取壳（360/爱加密那类）只有这样才修得回来。
     * 所以必须让目标真的跑起来并操作一段时间（durationSeconds），不是静态读一次内存。
     */
    suspend fun rootEbpfDump(
        context: Context,
        packageName: String,
        outDir: File,
        durationSeconds: Int = 20,
        launchIfNeeded: Boolean = true,
        rounds: Int = 1,
        dumpSo: Boolean = false,
        soFilter: String = "libapp.so",
        probeMode: String = "auto",
        mapsFallback: Boolean = true,
        timeoutMs: Long = (durationSeconds + 90).toLong() * rounds.coerceIn(1, 3)
    ): UnpackOutcome = withContext(Dispatchers.IO) {
        val bin = ensureEbpfAsset(context)
            ?: return@withContext UnpackOutcome(false, "eBPF 引擎缺失", "assets/unpack/eBPFDexDumper 不存在")
        outDir.mkdirs()
        val r = rounds.coerceIn(1, 3)
        val mapsOnlyMode = probeMode.trim().equals("maps-only", ignoreCase = true)
        val out = outDir.absolutePath
        val cmd = buildString {
            append("D=/data/local/tmp/aicode_ebpf; mkdir -p \$D; ")
            append("cp '${bin.absolutePath}' \$D/ebpf; chmod 755 \$D/ebpf; ")
            if (launchIfNeeded) {
                append("if [ -z \"\$(pidof $packageName)\" ]; then monkey -p $packageName -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 4; fi; ")
            }
            append("mkdir -p '$out'; cd '$out'; ")
            if (!mapsOnlyMode) for (i in 1..r) {
                append("mkdir -p round$i; ( cd round$i; ")
                append("\$D/ebpf dump -n $packageName -o '$out/round$i' > '$out/round$i/run.log' 2>&1 & EP=\$!; ")
                append("echo EBPF_PID=\$EP; sleep $durationSeconds; ")
                append("kill -INT \$EP 2>/dev/null; n=0; while kill -0 \$EP 2>/dev/null; do n=\$((n+1)); [ \$n -gt 40 ] && break; sleep 1; done; ")
                append("kill -9 \$EP 2>/dev/null; wait \$EP 2>/dev/null; echo ROUND${i}_EXIT=\$? ); ")
            }
            if (dumpSo) {
                val filter = soFilter.trim()
                append("mkdir -p '$out/so'; ( cd so; ")
                append("\$D/ebpf dumpso -n $packageName -o '$out/so' ")
                if (filter.isNotBlank()) append("--lib '$filter' ")
                append("--auto-fix --watch --watch-interval 2 --watch-timeout $durationSeconds > '$out/so/run.log' 2>&1 || true ); ")
            }
            append("chmod -R 755 '$out' 2>/dev/null; echo ---LOG---; tail -n 120 '$out/round1/run.log'")
        }
        val result = PrivilegedCommandGuard.runShell(
            action = "EBPFDump",
            command = cmd,
            timeoutMs = timeoutMs,
            pkg = packageName,
            description = "eBPFDexDumper 运行时采样与 DEX/SO 转储"
        )
        var post = DexPostProcessor.process(outDir)
        var fallbackOutput = ""
        var fallbackAttempted = false
        var fallbackExit = -1
        // eBPF uprobe 在部分 Android 内核/ROM 上会 attach 失败，或者目标壳根本不给
        // ART 解释器执行机会。此时再用 maps-only：不挂 uprobe，只扫目标进程 maps，
        // 至少把已经加载/解密到内存的 DEX 捞出来，避免“root 了但什么都没产出”。
        if (post.uniqueCount == 0 && mapsFallback) {
            fallbackAttempted = true
            val fallback = PrivilegedCommandGuard.runShell(
                action = "EBPFMapsFallback",
                command = buildString {
                    append("D=/data/local/tmp/aicode_ebpf; mkdir -p \$D; ")
                    append("cp '${bin.absolutePath}' \$D/ebpf; chmod 755 \$D/ebpf; ")
                    if (launchIfNeeded) {
                        append("if [ -z \"\$(pidof $packageName)\" ]; then monkey -p $packageName -c android.intent.category.LAUNCHER 1 >/dev/null 2>&1; sleep 4; fi; ")
                    }
                    append("mkdir -p '$out/maps-only'; cd '$out/maps-only'; ")
                    append("\$D/ebpf dump -n $packageName -o '$out/maps-only' --probe-mode maps-only > run.log 2>&1; ")
                    append("echo MAPS_EXIT=\$?; tail -n 120 run.log")
                },
                timeoutMs = timeoutMs,
                pkg = packageName,
                description = "eBPF maps-only 兜底扫描"
            )
            fallbackExit = fallback.exitCode
            fallbackOutput = fallback.output
            post = DexPostProcessor.process(outDir)
        }
        val soFiles = if (dumpSo) {
            outDir.walkTopDown().filter { it.isFile && it.name.endsWith(".so") }.toList()
        } else emptyList()
        UnpackOutcome(
            ok = post.uniqueCount > 0,
            title = when {
                post.uniqueCount > 0 && fallbackAttempted ->
                    "maps-only 内存扫描完成（业务 ${post.businessCount} / 壳 ${post.shellCount}）"
                post.uniqueCount > 0 -> "eBPF 运行时脱壳完成（业务 ${post.businessCount} / 壳 ${post.shellCount}）"
                else -> "eBPF 与 maps-only 都未产出 dex"
            },
            detail = buildString {
                append("eBPF exit=${result.exitCode}\n")
                append(result.output.takeLast(1200).trim())
                if (fallbackAttempted) {
                    append("\n\n--- maps-only 兜底（exit=$fallbackExit）---\n")
                    append(fallbackOutput.takeLast(1200).trim())
                }
                if (soFiles.isNotEmpty()) {
                    append("\n\n.so 抓取 ${soFiles.size} 个：")
                    soFiles.take(6).forEach { append("\n· ").append(it.name) }
                }
                append("\n\n").append(post.summary)
            },
            outDir = out,
            dexFiles = post.uniqueDex.map { it.relativeTo(outDir).path }
        )
    }

    /** 在 root 环境里跑一次 `--version`，确认更新后的二进制真的能在这台机器上启动。 */
    suspend fun testEbpfEngine(context: Context, timeoutMs: Long = 30_000L): RootRunResult {
        val bin = ensureEbpfAsset(context)
            ?: return RootRunResult("eBPF 引擎缺失", -1)
        val cmd = buildString {
            append("D=/data/local/tmp/aicode_ebpf_test; mkdir -p \$D; ")
            append("cp '${bin.absolutePath}' \$D/ebpf; chmod 755 \$D/ebpf; ")
            append("\$D/ebpf --version 2>&1")
        }
        return PrivilegedCommandGuard.runShell(
            action = "EBPFTest",
            command = cmd,
            timeoutMs = timeoutMs,
            description = "自检 eBPF 二进制能否启动"
        )
    }

    private fun ensureEbpfAsset(context: Context): File? = runCatching {
        val target = File(context.filesDir, "unpack-tools/eBPFDexDumper")
        target.parentFile?.mkdirs()
        val prefs = context.getSharedPreferences("unpack_installed_versions", Context.MODE_PRIVATE)
        val installed = prefs.getString(UnpackToolCatalog.EBPF_ID, null)
        // 已经在线更新到比 APK 内置版本更新的版本时，不能被 assets 里的旧包覆盖。
        if (target.exists() && installed != null &&
            !UnpackToolCatalog.isNewer(UnpackToolCatalog.EBPF_VERSION, installed)
        ) {
            return@runCatching target
        }
        val bytes = context.assets.open(EBPF_ASSET).use { it.readBytes() }
        val needsBundled = !target.exists() ||
            target.length().toInt() != bytes.size ||
            (installed != null && UnpackToolCatalog.isNewer(UnpackToolCatalog.EBPF_VERSION, installed))
        if (needsBundled) {
            target.writeBytes(bytes)
            prefs.edit().putString(UnpackToolCatalog.EBPF_ID, UnpackToolCatalog.EBPF_VERSION).apply()
        } else if (installed == null) {
            prefs.edit().putString(UnpackToolCatalog.EBPF_ID, UnpackToolCatalog.EBPF_VERSION).apply()
        }
        target
    }.getOrNull()

    /**
     * 取回 LSP 模块的产出：模块把 dex 写在目标应用自己的外部目录，
     * 这里用 root 复制到本应用目录（模块进程 uid 不同，普通读取拿不到）。
     */
    suspend fun collectLspDumps(
        context: Context,
        packageName: String,
        outDir: File,
        timeoutMs: Long = 60_000L
    ): UnpackOutcome = withContext(Dispatchers.IO) {
        outDir.mkdirs()
        val src = "/sdcard/Android/data/$packageName/files/aicode_lsp"
        val cmd = buildString {
            append("if [ -d '$src' ]; then cp -r '$src/.' '${outDir.absolutePath}/'; echo COPIED; else echo NO_DIR; fi; ")
            append("chmod -R 755 '${outDir.absolutePath}' 2>/dev/null; ")
            append("echo ---LIST---; ls -R '${outDir.absolutePath}' | head -n 200")
        }
        val result = PrivilegedCommandGuard.runShell(
            action = "CollectLspDumps",
            command = cmd,
            timeoutMs = timeoutMs,
            pkg = packageName,
            description = "复制 LSPosed 模块产出的 DEX"
        )
        val dexFiles = outDir.walkTopDown().filter { it.isFile && it.name.endsWith(".dex") }
            .sortedBy { it.path }.toList()
        UnpackOutcome(
            ok = dexFiles.isNotEmpty(),
            title = if (dexFiles.isNotEmpty()) "LSP 结果已取回" else "没有 LSP 产出",
            detail = if (result.output.contains("NO_DIR")) {
                "目标目录不存在：先在 LSPosed 里启用 aicode 模块、勾选 $packageName，再冷启动目标应用，等 20 秒后重试。\n" + result.output.takeLast(600)
            } else result.output.takeLast(1200),
            outDir = outDir.absolutePath,
            dexFiles = dexFiles.map { it.relativeTo(outDir).path }
        )
    }

    /** 把内部产物同步一份到外部目录（/sdcard/Android/data/<pkg>/files/unpack），方便文件管理器查看。 */
    suspend fun exportToExternal(context: Context, sourceDir: File, tag: String): File? =
        withContext(Dispatchers.IO) {
            val root = context.getExternalFilesDir("unpack") ?: return@withContext null
            val dest = File(root, tag)
            dest.mkdirs()
            sourceDir.listFiles().orEmpty().forEach { f ->
                runCatching {
                    if (f.isFile) f.copyTo(File(dest, f.name), overwrite = true)
                }
            }
            dest
        }

    suspend fun isRootReady(): Boolean = RootShell.detect().ready

    private fun ensureDumperAsset(context: Context): File? = runCatching {
        val target = File(context.filesDir, "unpack-tools/dumper.dex")
        target.parentFile?.mkdirs()
        val assetBytes = context.assets.open(DUMPER_ASSET).use { it.readBytes() }
        val same = target.exists() && target.length().toInt() == assetBytes.size &&
            target.readBytes().contentEquals(assetBytes)
        if (!same) target.writeBytes(assetBytes)
        target
    }.getOrNull()

    private fun isValidDex(file: File): Boolean = runCatching {
        if (file.length() < 0x70) return false
        file.inputStream().use { input ->
            val magic = ByteArray(8)
            if (input.read(magic) != 8) return false
            magic[0] == 'd'.code.toByte() && magic[1] == 'e'.code.toByte() &&
                magic[2] == 'x'.code.toByte() && magic[3] == '\n'.code.toByte()
        }
    }.getOrDefault(false)

    fun md5(file: File): String = runCatching {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")
}
