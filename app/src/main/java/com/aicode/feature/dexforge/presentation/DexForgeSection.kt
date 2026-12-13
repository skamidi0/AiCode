package com.aicode.feature.dexforge.presentation

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import android.content.ClipData
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.SegmentedTabs
import com.aicode.feature.dexforge.domain.DexForgeAppInfo
import com.aicode.feature.dexforge.domain.DexForgeCatalog
import com.aicode.feature.dexforge.domain.DexForgeEbpfEngine
import com.aicode.feature.dexforge.domain.DexForgeEngine
import com.aicode.feature.dexforge.domain.DexForgeFridaEngine
import com.aicode.feature.dexforge.domain.DexForgeFridaEnv
import com.aicode.feature.dexforge.domain.DexForgeFridaSetupResult
import com.aicode.feature.dexforge.domain.DexForgeRequest
import com.aicode.feature.dexforge.domain.DexForgeResult
import com.aicode.feature.dexforge.domain.DexForgeRunner
import com.aicode.feature.dexforge.domain.DexForgeSettingsRepository
import com.aicode.feature.dexforge.domain.DexForgeTerminalRuntimes
import com.aicode.feature.dexforge.domain.DexForgeTargetStatus
import com.aicode.feature.dexforge.domain.DexForgeUpstreamChecker
import com.aicode.feature.dexforge.domain.DexForgeUpstreamResult
import com.aicode.feature.dexforge.domain.PackerCatalogEntry
import com.aicode.feature.dexforge.domain.ScriptCatalogEntry
import com.aicode.feature.dexforge.domain.TerminalRuntime
import com.aicode.feature.agent.domain.tool.PrivilegedCommandGuard
import com.aicode.feature.root.domain.RootDeviceStatus
import com.aicode.feature.root.domain.RootShell
import com.aicode.feature.unpack.UnpackEngine
import kotlinx.coroutines.launch
import java.io.File

private enum class DexForgeTab(val label: String) {
    WORKBENCH("脱壳"),
    ENGINE("引擎"),
    LIBRARY("壳库"),
    SCRIPTS("脚本"),
    LOGS("日志"),
    SETTINGS("设置")
}

/** DEXFORGE 工作台：脱壳目标、引擎、壳库目录、脚本、日志与运行设置分页管理。 */
@Composable
fun DexForgeSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember(context) { DexForgeSettingsRepository(context) }

    var apps by remember { mutableStateOf<List<DexForgeAppInfo>>(emptyList()) }
    var loadingApps by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var selectedApp by remember { mutableStateOf<DexForgeAppInfo?>(null) }
    var targetStatus by remember { mutableStateOf<DexForgeTargetStatus?>(null) }
    var packageName by remember { mutableStateOf(settings.targetPackage) }
    var selectedEngine by remember { mutableStateOf(DexForgeEngine.fromId(settings.engine)) }
    var waitSeconds by remember { mutableStateOf(settings.waitSeconds) }
    var rounds by remember { mutableStateOf(settings.rounds) }
    var launchIfNeeded by remember { mutableStateOf(settings.launchIfNeeded) }
    var export by remember { mutableStateOf(settings.export) }
    var dumpSo by remember { mutableStateOf(settings.dumpSo) }
    var includeSystem by remember { mutableStateOf(settings.includeSystemApps) }
    var maxScanMb by remember { mutableStateOf(settings.maxScanMb) }
    var strongCapture by remember { mutableStateOf(settings.strongCapture) }
    var pollIntervalMs by remember { mutableStateOf(settings.pollIntervalMs) }
    var fridaScript by remember { mutableStateOf(settings.fridaScript.ifBlank { DexForgeFridaEngine.SCRIPT_NAMES.first() }) }
    var fridaDownloadSource by remember { mutableStateOf(settings.fridaDownloadSource) }
    var soFilter by remember { mutableStateOf(settings.soFilter) }
    var probeMode by remember { mutableStateOf(settings.probeMode) }
    var ebpfMapsFallback by remember { mutableStateOf(settings.ebpfMapsFallback) }
    var ebpfStatus by remember { mutableStateOf<DexForgeEbpfEngine.Status?>(null) }
    var fridaEnv by remember { mutableStateOf<DexForgeFridaEnv?>(null) }
    var terminalRuntimes by remember { mutableStateOf<List<TerminalRuntime>>(emptyList()) }
    var detectingFrida by remember { mutableStateOf(false) }
    var fridaSetupBusy by remember { mutableStateOf(false) }
    var fridaSetupResult by remember { mutableStateOf<DexForgeFridaSetupResult?>(null) }
    var busyLabel by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<DexForgeResult?>(null) }
    var upstream by remember { mutableStateOf<DexForgeUpstreamResult?>(null) }
    var checkingUpstream by remember { mutableStateOf(false) }
    var rootStatus by remember { mutableStateOf<RootDeviceStatus?>(null) }
    var detectingRoot by remember { mutableStateOf(false) }

    var activeTab by remember { mutableStateOf(DexForgeTab.WORKBENCH) }
    var codeScript by remember { mutableStateOf<ScriptCatalogEntry?>(null) }
    var exportedScript by remember { mutableStateOf("") }
    var antiNote by remember { mutableStateOf("") }
    var showHideGuide by remember { mutableStateOf(false) }
    var showAntiDebug by remember { mutableStateOf(false) }

    LaunchedEffect(includeSystem) {
        loadingApps = true
        apps = DexForgeRunner.listApps(context, includeSystem)
        loadingApps = false
    }

    LaunchedEffect(Unit) {
        detectingRoot = true
        rootStatus = RootShell.detect()
        detectingRoot = false
    }

    LaunchedEffect(Unit) {
        terminalRuntimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
    }

    LaunchedEffect(rootStatus?.ready, probeMode, selectedEngine) {
        if (selectedEngine != DexForgeEngine.EBPF) return@LaunchedEffect
        ebpfStatus = DexForgeEbpfEngine.status(context, rootStatus?.ready == true, probeMode)
    }

    LaunchedEffect(rootStatus?.ready, selectedEngine) {
        if (rootStatus?.ready != true || selectedEngine != DexForgeEngine.FRIDA) return@LaunchedEffect
        if (fridaEnv != null || detectingFrida) return@LaunchedEffect
        detectingFrida = true
        fridaEnv = DexForgeRunner.detectFridaEnv()
        terminalRuntimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
        detectingFrida = false
    }

    fun saveSettings() {
        settings.targetPackage = packageName
        settings.engine = selectedEngine.id
        settings.waitSeconds = waitSeconds
        settings.rounds = rounds
        settings.launchIfNeeded = launchIfNeeded
        settings.export = export
        settings.dumpSo = dumpSo
        settings.includeSystemApps = includeSystem
        settings.maxScanMb = maxScanMb
        settings.fridaScript = fridaScript
        settings.fridaDownloadSource = fridaDownloadSource
        settings.strongCapture = strongCapture
        settings.pollIntervalMs = pollIntervalMs
        settings.soFilter = soFilter
        settings.probeMode = probeMode
        settings.ebpfMapsFallback = ebpfMapsFallback
    }

    fun refreshTarget() {
        val pkg = packageName.trim()
        if (pkg.isBlank()) {
            targetStatus = null
            return
        }
        scope.launch {
            busyLabel = "检测目标"
            targetStatus = DexForgeRunner.inspectTarget(context, pkg)
            busyLabel = ""
        }
    }

    fun refreshFridaEnv() {
        scope.launch {
            detectingFrida = true
            fridaEnv = DexForgeRunner.detectFridaEnv()
            terminalRuntimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
            detectingFrida = false
        }
    }

    fun setupFridaEnv() {
        if (rootStatus?.ready != true) {
            fridaSetupResult = null
            return
        }
        fridaSetupBusy = true
        fridaSetupResult = null
        scope.launch {
            try {
                val setupResult = DexForgeRunner.setupFrida(context)
                fridaSetupResult = setupResult
                fridaEnv = setupResult.env ?: DexForgeRunner.detectFridaEnv()
                terminalRuntimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
            } finally {
                fridaSetupBusy = false
            }
        }
    }

    fun runNow() {
        saveSettings()
        busyLabel = "脱壳"
        result = null
        scope.launch {
            val request = DexForgeRequest(
                packageName = packageName.trim(),
                engine = selectedEngine,
                waitSeconds = waitSeconds,
                rounds = rounds,
                launchIfNeeded = launchIfNeeded,
                export = export,
                dumpSo = dumpSo,
                maxScanMb = maxScanMb,
                includeSystemApps = includeSystem,
                fridaScript = fridaScript,
                strongCapture = strongCapture,
                pollIntervalMs = pollIntervalMs,
                soFilter = soFilter,
                probeMode = probeMode,
                ebpfMapsFallback = ebpfMapsFallback
            )
            result = DexForgeRunner.run(context, request)
            fridaEnv = result?.fridaEnv ?: fridaEnv
            targetStatus = DexForgeRunner.inspectTarget(context, packageName.trim())
            busyLabel = ""
        }
    }

    fun applyPacker(entry: PackerCatalogEntry) {
        selectedEngine = DexForgeEngine.fromId(entry.engineId)
        fridaScript = entry.script
        waitSeconds = (settings.waitSeconds + entry.waitBonusSec).coerceIn(1, 60)
        if (entry.engineId == DexForgeEngine.DEEP.id || entry.engineId == DexForgeEngine.SO.id) {
            rounds = maxOf(rounds, 2)
        }
        activeTab = DexForgeTab.WORKBENCH
    }

    fun readScript(entry: ScriptCatalogEntry): String =
        context.assets.open("dexforge/scripts/${entry.name}").bufferedReader().use { it.readText() }

    fun exportScript(entry: ScriptCatalogEntry) {
        val scriptDir = File(context.filesDir, "dexforge/scripts")
        scriptDir.mkdirs()
        val target = File(scriptDir, entry.name)
        context.assets.open("dexforge/scripts/${entry.name}").use { input ->
            target.outputStream().use { output -> input.copyTo(output) }
        }
        scope.launch {
            val exported = UnpackEngine.exportToExternal(context, scriptDir, "dexforge-scripts")
            exportedScript = if (exported != null) File(exported, entry.name).absolutePath else target.absolutePath
        }
    }

    fun runDenyList(add: Boolean) {
        val pkg = packageName.trim()
        if (pkg.isBlank()) {
            antiNote = "先在「脱壳」页选择目标应用，再执行 Magisk DenyList。"
            return
        }
        if (rootStatus?.ready != true) {
            antiNote = "Root 未就绪；请先授权 su，再执行 DenyList 操作。"
            return
        }
        scope.launch {
            busyLabel = "隐藏检测"
            val verb = if (add) "add" else "rm"
            val output = PrivilegedCommandGuard.runShell(
                action = "DenyList",
                command = "magisk --denylist $verb $pkg",
                timeoutMs = 10_000L,
                pkg = pkg,
                description = "工作台 Magisk DenyList 更新"
            )
            antiNote = "命令：magisk --denylist $verb $pkg\n退出码：${output.exitCode}\n${output.output.ifBlank { "无输出" }}"
            busyLabel = ""
        }
    }

    @Composable
    fun WorkbenchPanel() {
        RootStatusCard(
            status = rootStatus,
            detecting = detectingRoot,
            onRefresh = {
                scope.launch {
                    detectingRoot = true
                    rootStatus = RootShell.detect(force = true)
                    detectingRoot = false
                }
            }
        )

        OutlinedTextField(
            value = packageName,
            onValueChange = {
                packageName = it
                selectedApp = null
                targetStatus = null
            },
            label = { Text("目标应用包名") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("搜索应用名 / 包名") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        if (loadingApps) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.height(18.dp), strokeWidth = 2.dp)
                Text("  正在枚举已安装应用…", style = MaterialTheme.typography.bodySmall)
            }
        } else {
            val filtered = apps.filter { app ->
                query.isBlank() || app.label.contains(query, true) || app.packageName.contains(query, true)
            }.take(3)
            Text(
                "共 ${apps.size} 个应用，当前显示 ${filtered.size} 个",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                filtered.forEach { app ->
                    val isSelected = selectedApp?.packageName == app.packageName
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                selectedApp = app
                                packageName = app.packageName
                                targetStatus = null
                                saveSettings()
                            }
                            .padding(vertical = Spacing.xs),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                if (isSelected) "● ${app.label}" else app.label,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                            )
                            Text(
                                app.packageName + if (app.versionName.isNotBlank()) " · ${app.versionName}" else "",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        OutlinedButton(onClick = {
                            selectedApp = app
                            packageName = app.packageName
                            targetStatus = null
                            saveSettings()
                        }) { Text("选择") }
                    }
                }
            }
        }

        TargetCard(
            status = targetStatus,
            packageName = packageName.trim(),
            busy = busyLabel == "检测目标",
            onInspect = ::refreshTarget,
            onLaunch = {
                scope.launch {
                    busyLabel = "启动应用"
                    DexForgeRunner.launchTarget(context, packageName.trim())
                    targetStatus = DexForgeRunner.inspectTarget(context, packageName.trim())
                    busyLabel = ""
                }
            }
        )

        Text(
            "引擎链路在「引擎」页选择，Frida 脚本在「脚本」页选择，等待、轮数、上限和隐藏检测参数在「设置」页配置。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = busyLabel.isBlank() && packageName.isNotBlank(),
                onClick = ::runNow
            ) { Text(if (busyLabel == "脱壳") "运行中…" else "开始脱壳") }

            OutlinedButton(
                enabled = !checkingUpstream,
                onClick = {
                    checkingUpstream = true
                    scope.launch {
                        upstream = DexForgeUpstreamChecker.check()
                        checkingUpstream = false
                    }
                }
            ) { Text(if (checkingUpstream) "检查中…" else "检查上游") }
        }

        if (busyLabel.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.height(18.dp), strokeWidth = 2.dp)
                Text("$busyLabel 进行中，请保持前台或允许后台运行", style = MaterialTheme.typography.bodySmall)
            }
        }

        upstream?.let { UpstreamPanel(it) }
    }

    @Composable
    fun EnginePanel() {
        Text(
            "9 条内置引擎链路：eBPF uprobe、内存映射、深度匿名内存、私有目录、VDEX/OAT、静态备用、SO 转储与 Frida Hook。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        DexForgeEngine.entries.forEach { engine ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs), modifier = Modifier.fillMaxWidth()) {
                FilterChip(
                    selected = selectedEngine == engine,
                    enabled = busyLabel.isBlank(),
                    onClick = { selectedEngine = engine },
                    label = { Text(engine.label) }
                )
                Text(engine.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(
                        if (engine.rootRequired) "ROOT" else "免 Root",
                        style = MaterialTheme.typography.labelMedium
                    )
                    Text(
                        if (engine.needsLaunch) "需要启动进程" else "静态 / 目录读取",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        ebpfStatus?.let { status ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs), modifier = Modifier.fillMaxWidth()) {
                HorizontalDivider()
                Text(
                    "eBPFDexDumper：已安装 ${status.installedVersion} · 内置 ${status.bundledVersion} · 资产${if (status.assetPresent) "就绪" else "缺失"}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium
                )
                Text(status.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    @Composable
    fun LibraryPanel() {
        val protectionCount = DexForgeCatalog.packers.flatMap { it.protections }.distinct().size
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.lg)) {
            StatColumn(DexForgeCatalog.packers.size.toString(), "厂商", Modifier.weight(1f))
            StatColumn(protectionCount.toString(), "保护层", Modifier.weight(1f))
            StatColumn(DexForgeEngine.entries.size.toString(), "引擎", Modifier.weight(1f))
            StatColumn(DexForgeCatalog.scripts.size.toString(), "脚本", Modifier.weight(1f))
        }
        Text(
            "逐家拆解官方企业加固的保护层、DEX 还原位置、推荐链路与专项脚本；点击卡片可把该链路带回脱壳工作台。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        DexForgeCatalog.packers.forEachIndexed { index, entry ->
            PackerCard(entry = entry, number = index + 1, onApply = { applyPacker(entry) })
        }
    }

    @Composable
    fun ScriptsPanel() {
        val rootReady = rootStatus?.ready == true
        val fridaVersion = DexForgeFridaEngine.BUNDLED_FRIDA_VERSION
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm), modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text("Frida 环境", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                Text(
                    fridaEnv?.summary ?: "尚未检测",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    enabled = !detectingFrida && !fridaSetupBusy,
                    onClick = { refreshFridaEnv() }
                ) { Text(if (detectingFrida) "检测中…" else "重新检测") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Button(
                    enabled = rootReady && !detectingFrida && !fridaSetupBusy,
                    onClick = { setupFridaEnv() }
                ) {
                    Text(when {
                        fridaSetupBusy -> "安装中…"
                        !rootReady -> "需 Root"
                        else -> "一键安装"
                    })
                }
                OutlinedButton(onClick = { activeTab = DexForgeTab.SETTINGS }) { Text("部署说明") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                FilterChip(
                    selected = fridaDownloadSource == DexForgeFridaEngine.DOWNLOAD_OFFICIAL,
                    enabled = !fridaSetupBusy,
                    onClick = {
                        fridaDownloadSource = DexForgeFridaEngine.DOWNLOAD_OFFICIAL
                        saveSettings()
                    },
                    label = { Text("官方 GitHub") }
                )
                FilterChip(
                    selected = fridaDownloadSource == DexForgeFridaEngine.DOWNLOAD_MIRROR,
                    enabled = !fridaSetupBusy,
                    onClick = {
                        fridaDownloadSource = DexForgeFridaEngine.DOWNLOAD_MIRROR
                        saveSettings()
                    },
                    label = { Text("项目镜像") }
                )
            }
            val installedRuntimes = terminalRuntimes.filter { it.installed }
            val deployedRuntime = installedRuntimes.firstOrNull { it.hasHost || it.hasTerminalClient }
            Text(
                when {
                    deployedRuntime != null -> "终端已部署：${deployedRuntime.name}"
                    installedRuntimes.isNotEmpty() -> "${installedRuntimes.size} 个终端已安装；Frida 宿主或原生客户端尚未部署"
                    else -> "Termux-X / Termux / ZeroTermux 均未安装"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "一键安装会自动下载并释放与内置 Python 绑定同版本 $fridaVersion 的 frida-server、frida-inject 到 /data/local/tmp；需要 Root 和网络。Python 宿主不可用时，Root 内存雕刻和原生 frida-inject 通道仍可独立工作。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            fridaSetupResult?.let { setupResult ->
                FridaSetupResultCard(setupResult)
            }
        }

        DexForgeCatalog.scripts.forEach { entry ->
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm), modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    Text(entry.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    Text(entry.tag, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text(entry.summary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    OutlinedButton(onClick = { codeScript = entry }) { Text("查看代码") }
                    OutlinedButton(onClick = { exportScript(entry) }) { Text("导出") }
                    Button(onClick = {
                        fridaScript = entry.name
                        selectedEngine = DexForgeEngine.FRIDA
                        activeTab = DexForgeTab.WORKBENCH
                        runNow()
                    }) { Text("注入运行") }
                }
                if (exportedScript.contains(entry.name)) {
                    Text(exportedScript, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }

    @Composable
    fun LogsPanel() {
        val current = result
        if (current == null) {
            Text(
                "暂无运行日志；运行脱壳后，DEX/SO 产物、错误原因、壳特征和扫描记录会显示在这里。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            ResultPanel(current)
        }
    }

    @Composable
    fun SettingsPanel() {
        StepperRow(
            title = "加载等待",
            subtitle = "启动后等待壳解密的最长时间",
            value = waitSeconds,
            unit = "s",
            min = 1,
            max = 60,
            step = 1,
            onChange = { waitSeconds = it }
        )
        StepperRow(
            title = "扫描上限",
            subtitle = "单个进程最多镜像的内存字节数",
            value = maxScanMb,
            unit = "MB",
            min = 16,
            max = 1024,
            step = 16,
            onChange = { maxScanMb = it }
        )
        SettingSwitch(title = "强力捕获", checked = strongCapture, onChange = { strongCapture = it })
        StepperRow(
            title = "捕获轮数",
            subtitle = "至少扫描几轮，轮数越多越稳",
            value = rounds,
            unit = "轮",
            min = 1,
            max = 3,
            step = 1,
            onChange = { rounds = it }
        )
        StepperRow(
            title = "轮询间隔",
            subtitle = "每轮之间让目标继续解密",
            value = pollIntervalMs,
            unit = "ms",
            min = 0,
            max = 10_000,
            step = 100,
            onChange = { pollIntervalMs = it }
        )

        SettingSwitch(title = "目标未运行时自动拉起", checked = launchIfNeeded, onChange = { launchIfNeeded = it })
        SettingSwitch(title = "导出产物到应用外部私有目录", checked = export, onChange = { export = it })
        SettingSwitch(title = "同时转储 native .so", checked = dumpSo, onChange = { dumpSo = it })
        SettingSwitch(title = "应用列表显示系统应用", checked = includeSystem, onChange = { includeSystem = it })

        HorizontalDivider()
        Text("eBPFDexDumper", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        OutlinedTextField(
            value = soFilter,
            onValueChange = { soFilter = it },
            label = { Text("SO 名称过滤（dumpso）") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            listOf("auto" to "自动", "uprobe" to "uprobe", "maps-only" to "maps-only").forEach { (mode, label) ->
                FilterChip(
                    selected = probeMode == mode,
                    enabled = busyLabel.isBlank(),
                    onClick = {
                        probeMode = mode
                        saveSettings()
                    },
                    label = { Text(label) }
                )
            }
        }
        SettingSwitch(title = "uprobe 无产物时回退 maps-only", checked = ebpfMapsFallback, onChange = { ebpfMapsFallback = it })

        HorizontalDivider()
        Text("对抗检测", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)

        ClickableSettingsRow(
            title = "ROOT 隐藏建议",
            subtitle = "Magisk DenyList / Shamiko / KernelSU",
            trailing = "查看",
            onClick = { showHideGuide = true }
        )
        ClickableSettingsRow(
            title = "Magisk 隐藏目标",
            subtitle = "DenyList · 需要开启 Zygisk",
            trailing = "执行",
            onClick = { runDenyList(add = true) }
        )
        ClickableSettingsRow(
            title = "解除目标隐藏",
            subtitle = "从 DenyList 中移除",
            trailing = "恢复",
            onClick = { runDenyList(add = false) }
        )
        ClickableSettingsRow(
            title = "反调试说明",
            subtitle = "检测到 ptrace / Frida 特征时自动脉冲捕获",
            trailing = "说明",
            onClick = { showAntiDebug = true }
        )

        if (antiNote.isNotBlank()) {
            SelectionContainer {
                Text(antiNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }

        FridaWizardPanel(rootReady = rootStatus?.ready == true, runtimes = terminalRuntimes)
    }

    codeScript?.let { entry ->
        AlertDialog(
            onDismissRequest = { codeScript = null },
            title = { Text(entry.title) },
            text = {
                SelectionContainer {
                    Text(readScript(entry), style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp))
                }
            },
            confirmButton = { TextButton(onClick = { codeScript = null }) { Text("关闭") } }
        )
    }

    if (showHideGuide) {
        AlertDialog(
            onDismissRequest = { showHideGuide = false },
            title = { Text("ROOT 隐藏建议") },
            text = {
                Text(
                    "Magisk：开启 Zygisk，并把目标应用加入 DenyList。\nShamiko：配合 Magisk DenyList 进一步隐藏 Root 痕迹。\nKernelSU：在管理器内配置对应应用的隐藏/隔离规则。\n\n隐藏只降低加固检测概率；脱壳仍需 Root 读取目标进程内存。",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = { TextButton(onClick = { showHideGuide = false }) { Text("关闭") } }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Text("DEXFORGE 脱壳工作台", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(
            "Root maps 内存雕刻为主，配合私有目录、VDEX/OAT、SO 转储、Frida 脚本与壳库推荐链路；APK 静态提取只是免 Root 备用通道。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        SegmentedTabs(
            selected = activeTab.ordinal,
            labels = DexForgeTab.entries.map { it.label },
            onSelect = { index -> activeTab = DexForgeTab.entries[index] }
        )

        when (activeTab) {
            DexForgeTab.WORKBENCH -> WorkbenchPanel()
            DexForgeTab.ENGINE -> EnginePanel()
            DexForgeTab.LIBRARY -> LibraryPanel()
            DexForgeTab.SCRIPTS -> ScriptsPanel()
            DexForgeTab.LOGS -> LogsPanel()
            DexForgeTab.SETTINGS -> SettingsPanel()
        }
    }

    if (showAntiDebug) {
        AlertDialog(
            onDismissRequest = { showAntiDebug = false },
            title = { Text("反调试说明") },
            text = {
                Text(
                    "强力捕获会在扫描窗口短暂冻结目标进程，完成后立即恢复；多轮增量扫描可覆盖延迟解密。脚本层反检测辅助只做温和 Java 层拦截，不修改目标业务逻辑。",
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = { TextButton(onClick = { showAntiDebug = false }) { Text("关闭") } }
        )
    }
}

@Composable
private fun StatColumn(value: String, label: String, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PackerCard(entry: PackerCatalogEntry, number: Int, onApply: () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm), modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(
                "$number",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Text(entry.vendor, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            if (entry.enterprise) {
                Text("企业加固", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Text(
            "${entry.alias} · 难度 ${entry.difficulty} · ${entry.protections.size} 组特征",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            entry.protections.forEach { protection ->
                FilterChip(selected = false, enabled = false, onClick = {}, label = { Text(protection) })
            }
        }
        Text("DEX 还原位置", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
        Text(entry.dexLocation, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("推荐链路", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
        Text(entry.chain.joinToString(" → "), style = MaterialTheme.typography.bodySmall)
        Text("脚本：${DexForgeCatalog.scriptEntry(entry.script).title}", style = MaterialTheme.typography.bodySmall)
        Text(entry.note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            FilterChip(
                selected = false,
                enabled = false,
                onClick = {},
                label = { Text(if (entry.engineId == DexForgeEngine.DEEP.id) "DEEP 优先" else DexForgeEngine.fromId(entry.engineId).label) }
            )
            FilterChip(selected = false, enabled = false, onClick = {}, label = { Text("+ ${entry.waitBonusSec}s 等待") })
            Button(onClick = onApply) { Text("用此厂商链路") }
        }
    }
}

@Composable
private fun StepperRow(
    title: String,
    subtitle: String,
    value: Int,
    unit: String,
    min: Int,
    max: Int,
    step: Int,
    onChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            OutlinedButton(onClick = { onChange((value - step).coerceIn(min, max)) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                Text("−")
            }
            Text("$value $unit", style = MaterialTheme.typography.bodyMedium)
            OutlinedButton(onClick = { onChange((value + step).coerceIn(min, max)) }, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                Text("+")
            }
        }
    }
}

@Composable
private fun ClickableSettingsRow(
    title: String,
    subtitle: String,
    trailing: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = Spacing.sm),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onClick) { Text(trailing) }
    }
}
@Composable
private fun RootStatusCard(
    status: RootDeviceStatus?,
    detecting: Boolean,
    onRefresh: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text("Root 状态", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                when {
                    detecting -> "正在检测 su / uid=0…"
                    status?.ready == true -> status.detail.ifBlank { "Root 已就绪" }
                    status == null -> "尚未检测"
                    else -> status.detail.ifBlank { "Root 未就绪" }
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        OutlinedButton(onClick = onRefresh, enabled = !detecting) { Text("重新检测") }
    }
}

@Composable
private fun TargetCard(
    status: DexForgeTargetStatus?,
    packageName: String,
    busy: Boolean,
    onInspect: () -> Unit,
    onLaunch: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Text("目标应用", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            if (status != null) {
                Text(
                    if (status.pids.isEmpty()) "未运行" else "PID ${status.pids.joinToString()}",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        if (packageName.isBlank()) {
            Text("先选择或输入目标包名。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        } else {
            Text(packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            status?.let {
                if (it.app != null) {
                    Text("${it.app.label} · ${it.app.versionName}", style = MaterialTheme.typography.bodySmall)
                    Text("APK：${it.app.apkPath}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Text("APK 分片：${it.apkCount} 个", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (it.packers.isNotEmpty()) {
                    it.packers.forEach { packer ->
                        Text(
                            "壳特征：${packer.name}（${packer.evidence.firstOrNull().orEmpty()}）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedButton(onClick = onInspect, enabled = !busy) { Text(if (busy) "检测中…" else "检测壳 / 进程") }
                OutlinedButton(onClick = onLaunch) { Text("启动应用") }
            }
        }
    }
}

@Composable
private fun SettingSwitch(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun FridaWizardPanel(
    rootReady: Boolean,
    runtimes: List<TerminalRuntime>
) {
    val fridaVersion = DexForgeFridaEngine.BUNDLED_FRIDA_VERSION
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        HorizontalDivider()
        Text(
            "Frida 终端部署",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            "Python frida 绑定只需在 Termux-X、官方 Termux 或 ZeroTermux 任一终端内完成；frida-server 与 frida-inject 是 Android 原生二进制，可放在 /data/local/tmp 或终端 usr/bin。下面每张卡片分别显示终端安装状态、Python 宿主部署状态和原生客户端检测结果。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (!rootReady) {
            Text(
                "读取终端私有前缀和 /data/local/tmp 需要 Root；未 Root 时请继续使用内存扫描或备用静态提取。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error
            )
        }
        TerminalRuntimePanel(runtimes, fridaVersion)
        Text(
            "Python 宿主不可用时，Root 内存雕刻和原生 frida-inject 通道仍可独立工作。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}


@Composable
private fun TerminalRuntimePanel(runtimes: List<TerminalRuntime>, fridaVersion: String) {
    var copiedCommand by remember { mutableStateOf("") }
    var expandedRuntimeIds by remember { mutableStateOf(setOf<String>()) }

    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text("终端应用（Termux-X / 官方 Termux / ZeroTermux）", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Text(
            "Termux-X、官方 Termux、ZeroTermux 都是 Termux 兼容 Linux 环境，部署命令相同。每张卡片单独显示 Python 宿主部署结果；按钮排成一排：启动、下载、源码、部署指导（可展开）；指导默认收起，展开后命令可逐条复制。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        runtimes.forEach { runtime ->
            TerminalRuntimeCard(
                runtime = runtime,
                fridaVersion = fridaVersion,
                expanded = expandedRuntimeIds.contains(runtime.id),
                onToggle = {
                    expandedRuntimeIds = if (expandedRuntimeIds.contains(runtime.id)) {
                        expandedRuntimeIds - runtime.id
                    } else {
                        expandedRuntimeIds + runtime.id
                    }
                },
                copiedCommand = copiedCommand,
                onCopy = { key, _ ->
                    copiedCommand = key
                }
            )
        }

        Text(
            "frida-server / frida-inject 是 Android 原生二进制，可放在 /data/local/tmp 或终端 usr/bin，不依赖 Python。Python 宿主不可用时，Root 内存雕刻和原生 frida-inject 通道仍可独立工作。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun TerminalRuntimeCard(
    runtime: TerminalRuntime,
    fridaVersion: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    copiedCommand: String,
    onCopy: (String, String) -> Unit
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val prefixDir = runtime.dataDir.ifBlank { "/data/data/${runtime.packageName}" }
    val steps = deploymentSteps(fridaVersion)

    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            Text(runtime.name, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
            Text(
                when {
                    runtime.installed && runtime.versionName.isNotBlank() -> "已安装 · ${runtime.versionName}"
                    runtime.installed -> "已安装"
                    else -> "未安装"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (runtime.installed) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error
            )
        }
        Text(runtime.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("扫描前缀：$prefixDir/files/usr/bin", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("推荐：${runtime.recommendedVersion}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TerminalRuntimeStatus(runtime)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
        ) {
            OutlinedButton(
                modifier = Modifier.weight(1f),
                enabled = runtime.installed && runtime.launchable,
                contentPadding = PaddingValues(horizontal = 1.dp, vertical = 2.dp),
                onClick = { DexForgeTerminalRuntimes.launch(context, runtime) }
            ) {
                CompactButtonText("启动")
            }
            OutlinedButton(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 1.dp, vertical = 2.dp),
                onClick = { uriHandler.openUri(runtime.downloadUrl) }
            ) {
                CompactButtonText("下载")
            }
            TextButton(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 1.dp, vertical = 2.dp),
                onClick = { uriHandler.openUri(runtime.sourceUrl) }
            ) {
                CompactButtonText("源码")
            }
            OutlinedButton(
                modifier = Modifier.weight(1.35f),
                contentPadding = PaddingValues(horizontal = 1.dp, vertical = 2.dp),
                onClick = onToggle
            ) {
                CompactButtonText(if (expanded) "收起(可展开)" else "部署指导(可展开)")
            }
        }

        if (expanded) {
            Text(
                "在 ${runtime.name} 内安装可选 Python Frida 绑定；三张终端的命令相同，因为它们都是 arm64 Termux 兼容环境。PyPI 官方 wheel 不匹配 Android/Termux bionic；不要直接跑 pip install frida==...，下面用同版本 Android devkit 生成绑定。按下面 4 个步骤顺序粘贴；每组命令必须整组复制，不要只复制单条。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            steps.forEachIndexed { stepIndex, step ->
                val groupKey = "step:$stepIndex"
                DeployStepBlock(
                    step = step,
                    groupCopied = copiedCommand == groupKey,
                    onCopyGroup = {
                        val payload = step.commands.joinToString("\n")
                        scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("dexforge-command", payload)))
                        }
                        onCopy(groupKey, payload)
                    }
                )
            }
            Text(
                "生成出的 Python 绑定必须与 frida-server、frida-inject 同为 $fridaVersion。不要在 Termux 内安装 frida-tools：它依赖 PyPI 官方 frida 包，会覆盖这里生成的本地绑定；App 的 Python 宿主只需要 import frida，不需要 frida-tools。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun TerminalRuntimeStatus(runtime: TerminalRuntime) {
    val statusText = when {
        !runtime.installed -> "终端未安装；部署命令暂不可用"
        runtime.hasHost -> "Python 宿主部署完成 · frida ${runtime.hostVersion}"
        runtime.hasTerminalClient -> "原生客户端已部署：server / cli / inject"
        runtime.hasHostPython -> "部署未完成：python3 已找到，frida 绑定导入失败"
        else -> "部署未完成：缺少 python3、frida 绑定或原生客户端"
    }
    val statusColor = when {
        !runtime.installed -> MaterialTheme.colorScheme.error
        runtime.hasHost || runtime.hasTerminalClient -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.error
    }
    Text(statusText, style = MaterialTheme.typography.bodySmall, color = statusColor)

    val clients = buildList {
        if (runtime.hasServer) add("server ✓")
        if (runtime.hasCli) add("cli ✓")
        if (runtime.hasInject) add("inject ✓")
    }
    Text(
        if (clients.isEmpty()) "终端内未检测到 frida-server / frida / frida-inject" else clients.joinToString(" · "),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
private fun CompactButtonText(label: String) {
    Text(
        label,
        fontSize = 10.sp,
        lineHeight = 12.sp,
        maxLines = 2,
        softWrap = true
    )
}

private data class FridaDeployStep(
    val title: String,
    val detail: String,
    val commands: List<String>
)

private fun deploymentSteps(fridaVersion: String): List<FridaDeployStep> = listOf(
    FridaDeployStep(
        title = "1. 安装编译依赖",
        detail = "先更新 Termux 软件源，再安装编译 Python Frida 绑定所需的工具和库。",
        commands = listOf(
            "pkg update",
            "pkg install python-pip git wget xz-utils clang glib g-ir-scanner gobject-introspection -y"
        )
    ),
    FridaDeployStep(
        title = "2. 下载并解压 Frida devkit",
        detail = "创建专用目录，进入目录后下载同版本 Android arm64 devkit 并解压。",
        commands = listOf(
            "mkdir -p \$HOME/frida-devkit",
            "cd \$HOME/frida-devkit",
            "wget https://github.com/frida/frida/releases/download/$fridaVersion/frida-core-devkit-$fridaVersion-android-arm64.tar.xz",
            "tar -xJf frida-core-devkit-$fridaVersion-android-arm64.tar.xz"
        )
    ),
    FridaDeployStep(
        title = "3. 编译安装 Python Frida 绑定",
        detail = "克隆 frida-python，进入源码目录后用上面解压的 devkit 本地编译安装。",
        commands = listOf(
            "git clone https://github.com/AbhiTheModder/frida-python.git \$HOME/frida-python",
            "cd \$HOME/frida-python",
            "FRIDA_VERSION=$fridaVersion FRIDA_CORE_DEVKIT=\$HOME/frida-devkit pip install ."
        )
    ),
    FridaDeployStep(
        title = "4. 验证 Frida 绑定",
        detail = "安装完成后执行这条命令，能打印版本号即表示 Python 绑定可用。",
        commands = listOf(
            "python3 -c \"import frida; print(frida.__version__)\""
        )
    )
)

@Composable
private fun FridaSetupResultCard(setupResult: DexForgeFridaSetupResult) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(
            setupResult.title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = if (setupResult.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
        )
        Text(
            "版本：${setupResult.selectedVersion.ifBlank { DexForgeFridaEngine.BUNDLED_FRIDA_VERSION }} · 架构：${setupResult.arch.ifBlank { "arm64" }}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        setupResult.env?.let { Text("环境：${it.summary}", style = MaterialTheme.typography.bodySmall) }
        if (setupResult.detail.isNotBlank()) {
            SelectionContainer {
                Text(setupResult.detail.take(1_000), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (setupResult.serverUrl.isNotBlank()) {
            Text("server 下载：${setupResult.serverUrl}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (setupResult.injectUrl.isNotBlank()) {
            Text("inject 下载：${setupResult.injectUrl}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (setupResult.logs.isNotEmpty()) {
            Text("安装日志", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            SelectionContainer {
                Text(
                    setupResult.logs.takeLast(120).joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun DeployStepBlock(
    step: FridaDeployStep,
    groupCopied: Boolean,
    onCopyGroup: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Text(
                step.title,
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium
            )
            TextButton(onClick = onCopyGroup) {
                Text(if (groupCopied) "已复制本组" else "复制本组")
            }
        }
        Text(step.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        step.commands.forEachIndexed { index, command ->
            CommandRow(index = index + 1, command = command)
        }
    }
}

@Composable
private fun CommandRow(index: Int, command: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "$index.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        SelectionContainer {
            Text(command, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun UpstreamPanel(state: DexForgeUpstreamResult) {
    HorizontalDivider()
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text("上游更新", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Text(
            state.message,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (state.checked) {
            Text("本地同步提交：${state.localCommit.take(12)}", style = MaterialTheme.typography.bodySmall)
            Text("上游最新提交：${state.latestCommit.take(12).ifBlank { "未知" }}", style = MaterialTheme.typography.bodySmall)
            if (state.commitMessage.isNotBlank()) {
                Text(state.commitMessage, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            }
            if (state.commitAuthor.isNotBlank() || state.commitDate.isNotBlank()) {
                Text(
                    "${state.commitAuthor.ifBlank { "未知作者" }} · ${state.commitDate}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (state.changedCoreFiles.isNotEmpty()) {
                Text("变更核心文件：${state.changedCoreFiles.size}", style = MaterialTheme.typography.bodySmall)
                state.changedCoreFiles.take(10).forEach { change ->
                    Text("· ${change.path}${if (change.note.isNotBlank()) "（${change.note}）" else ""}", style = MaterialTheme.typography.bodySmall)
                }
            }
            if (state.changedScripts.isNotEmpty()) {
                Text("变更 Frida 脚本 / 宿主：${state.changedScripts.size}", style = MaterialTheme.typography.bodySmall)
                state.changedScripts.take(10).forEach { change ->
                    Text("· ${change.path}${if (change.note.isNotBlank()) "（${change.note}）" else ""}", style = MaterialTheme.typography.bodySmall)
                }
            }
            Text("仅提示变更，不会自动覆盖本地适配代码。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ResultPanel(result: DexForgeResult) {
    HorizontalDivider()
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(
            result.title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = if (result.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
        )
        Text(
            "引擎：${result.engineLabel.ifBlank { "未指定" }} · Root：${if (result.rootReady) "已就绪" else "未使用 / 未就绪"}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (result.selectionReason.isNotBlank()) {
            Text(
                "选路：${result.selectedEngineId.ifBlank { result.engineLabel }} · ${result.selectionReason}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        result.outDir?.let { Text("输出目录：$it", style = MaterialTheme.typography.bodySmall) }
        result.exportedDir?.let { Text("外部副本：$it", style = MaterialTheme.typography.bodySmall) }
        result.fridaEnv?.let { Text("Frida：${it.summary}", style = MaterialTheme.typography.bodySmall) }
        Text("DEX：${result.dexFiles.size} 个；SO：${result.soFiles.size} 个", style = MaterialTheme.typography.bodySmall)

        if (result.dexFiles.isNotEmpty()) {
            Text("DEX 产物", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            result.dexFiles.take(20).forEach {
                Text(
                    "· ${it.relativePath}（${it.source} · ${it.sizeBytes / 1024} KB · ${it.sha256.take(12)}…）",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (result.soFiles.isNotEmpty()) {
            Text("SO 产物", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            result.soFiles.take(20).forEach {
                Text(
                    "· ${it.relativePath}（${it.source} · ${it.sizeBytes / 1024} KB · ${it.sha256.take(12)}…）",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (result.packers.isNotEmpty()) {
            Text("壳特征：${result.packers.joinToString { it.name }}", style = MaterialTheme.typography.bodySmall)
        }
        if (result.logs.isNotEmpty()) {
            Text("运行日志", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            SelectionContainer {
                Text(
                    result.logs.takeLast(120).joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (result.detail.isNotBlank()) {
            SelectionContainer {
                Text(
                    result.detail.take(1_200),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
