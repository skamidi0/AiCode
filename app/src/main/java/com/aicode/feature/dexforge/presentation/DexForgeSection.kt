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
import com.aicode.feature.dexforge.domain.DexForgeAppInfo
import com.aicode.feature.dexforge.domain.DexForgeEngine
import com.aicode.feature.dexforge.domain.DexForgeFridaEngine
import com.aicode.feature.dexforge.domain.DexForgeFridaEnv
import com.aicode.feature.dexforge.domain.DexForgeFridaSetupResult
import com.aicode.feature.dexforge.domain.DexForgeRequest
import com.aicode.feature.dexforge.domain.DexForgeResult
import com.aicode.feature.dexforge.domain.DexForgeRunner
import com.aicode.feature.dexforge.domain.DexForgeSettingsRepository
import com.aicode.feature.dexforge.domain.DexForgeTerminalRuntimes
import com.aicode.feature.dexforge.domain.TerminalRuntime
import com.aicode.feature.dexforge.domain.DexForgeTargetStatus
import com.aicode.feature.dexforge.domain.DexForgeUpstreamChecker
import com.aicode.feature.dexforge.domain.DexForgeUpstreamResult
import com.aicode.feature.root.domain.RootDeviceStatus
import com.aicode.feature.root.domain.RootShell
import kotlinx.coroutines.launch

/** DEXFORGE 精简工作台：目标选择、Root 引擎参数、日志与产物清单；Agent 复用同一 Runner。 */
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
    var fridaScript by remember { mutableStateOf(settings.fridaScript.ifBlank { DexForgeFridaEngine.SCRIPT_NAMES.first() }) }
    var fridaEnv by remember { mutableStateOf<DexForgeFridaEnv?>(null) }
    var terminalRuntimes by remember { mutableStateOf<List<TerminalRuntime>>(emptyList()) }
    var detectingFrida by remember { mutableStateOf(false) }
    var setupResult by remember { mutableStateOf<DexForgeFridaSetupResult?>(null) }
    var settingUp by remember { mutableStateOf(false) }
    var busyLabel by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<DexForgeResult?>(null) }
    var upstream by remember { mutableStateOf<DexForgeUpstreamResult?>(null) }
    var checkingUpstream by remember { mutableStateOf(false) }
    var rootStatus by remember { mutableStateOf<RootDeviceStatus?>(null) }
    var detectingRoot by remember { mutableStateOf(false) }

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

    LaunchedEffect(rootStatus?.ready, selectedEngine) {
        if (rootStatus?.ready != true || selectedEngine != DexForgeEngine.FRIDA) return@LaunchedEffect
        if (fridaEnv != null || detectingFrida) return@LaunchedEffect
        detectingFrida = true
        fridaEnv = DexForgeRunner.detectFridaEnv()
        terminalRuntimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
        detectingFrida = false
    }

    LaunchedEffect(selectedEngine, context) {
        if (selectedEngine == DexForgeEngine.FRIDA) {
            terminalRuntimes = DexForgeTerminalRuntimes.detect(context)
        }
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Text("DEXFORGE 脱壳工作台", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(
            "Root maps 内存雕刻为主，配合私有目录、VDEX/OAT 与 SO 转储。APK 静态提取只是免 Root 备用通道；加固样本通常只能拿到壳 DEX。Frida 检测设备已有 server/CLI/inject 并推送脚本，无产物时回退内存雕刻。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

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

        Text("引擎", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            DexForgeEngine.entries.forEach { engine ->
                FilterChip(
                    selected = selectedEngine == engine,
                    enabled = busyLabel.isBlank(),
                    onClick = { selectedEngine = engine },
                    label = { Text(engine.label) }
                )
            }
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Text(selectedEngine.description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                Text(
                    if (selectedEngine.rootRequired) "ROOT" else "免 Root",
                    style = MaterialTheme.typography.labelMedium
                )
                Text(
                    if (selectedEngine.needsLaunch) "需要启动进程" else "静态 / 目录读取",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        if (selectedEngine == DexForgeEngine.APK) {
            Text(
                "备用静态提取：未 Root 或内存扫描失败时使用；加固包通常只能解出壳 DEX，业务 DEX 需要 Root 内存引擎。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (selectedEngine == DexForgeEngine.FRIDA) {
            val deployedHosts = terminalRuntimes.count { it.hasHost }
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                Text("Frida 环境", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                Text(
                    fridaEnv?.summary ?: "尚未检测",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedButton(
                    enabled = !detectingFrida,
                    onClick = {
                        scope.launch {
                            detectingFrida = true
                            fridaEnv = DexForgeRunner.detectFridaEnv()
                            terminalRuntimes = DexForgeRunner.inspectTerminalRuntimes(DexForgeTerminalRuntimes.detect(context))
                            detectingFrida = false
                        }
                    }
                ) { Text(if (detectingFrida) "检测中…" else "检测") }
            }
            Text(
                "终端 Python 宿主：$deployedHosts/${terminalRuntimes.size} 已部署；每张卡片会单独显示该终端的完成状态。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            FridaWizardPanel(state = setupResult, rootReady = rootStatus?.ready == true, runtimes = terminalRuntimes)
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                verticalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                DexForgeFridaEngine.SCRIPT_NAMES.forEach { name ->
                    FilterChip(
                        selected = fridaScript == name,
                        enabled = busyLabel.isBlank(),
                        onClick = { fridaScript = name },
                        label = { Text(name.substringBefore('.')) }
                    )
                }
            }
            Text(
                "脚本通过 send() 回传的 DEX/SO 需要外部宿主（Python frida + dexforge_host.py）接收落盘；APK 内不保存二进制消息，Frida 执行后会继续 Root 内存雕刻兜底。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        SettingSwitch(
            title = "目标未运行时自动拉起",
            checked = launchIfNeeded,
            onChange = { launchIfNeeded = it }
        )
        SettingSwitch(
            title = "导出产物到应用外部私有目录",
            checked = export,
            onChange = { export = it }
        )
        SettingSwitch(
            title = "同时转储 native .so",
            checked = dumpSo,
            onChange = { dumpSo = it }
        )
        SettingSwitch(
            title = "应用列表显示系统应用",
            checked = includeSystem,
            onChange = { includeSystem = it }
        )

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
            OutlinedTextField(
                value = waitSeconds.toString(),
                onValueChange = { waitSeconds = it.toIntOrNull()?.coerceIn(1, 60) ?: waitSeconds },
                label = { Text("等待秒数") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            OutlinedTextField(
                value = rounds.toString(),
                onValueChange = { rounds = it.toIntOrNull()?.coerceIn(1, 3) ?: rounds },
                label = { Text("扫描轮数") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
            OutlinedTextField(
                value = maxScanMb.toString(),
                onValueChange = { maxScanMb = it.toIntOrNull()?.coerceIn(16, 1024) ?: maxScanMb },
                label = { Text("上限 MB") },
                modifier = Modifier.weight(1f),
                singleLine = true
            )
        }

        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.md), verticalAlignment = Alignment.CenterVertically) {
            Button(
                enabled = busyLabel.isBlank() && packageName.isNotBlank(),
                onClick = {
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
                            fridaScript = fridaScript
                        )
                        result = DexForgeRunner.run(context, request)
                        fridaEnv = result?.fridaEnv ?: fridaEnv
                        targetStatus = DexForgeRunner.inspectTarget(context, packageName.trim())
                        busyLabel = ""
                    }
                }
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
        result?.let { ResultPanel(it) }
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
    state: DexForgeFridaSetupResult?,
    rootReady: Boolean,
    runtimes: List<TerminalRuntime>
) {
    val uriHandler = LocalUriHandler.current
    val fridaVersion = state?.selectedVersion?.ifBlank { state.serverVersion }
        ?.ifBlank { DexForgeFridaEngine.BUNDLED_FRIDA_VERSION }
        ?: DexForgeFridaEngine.BUNDLED_FRIDA_VERSION
    val archLabel = state?.arch?.ifBlank { "arm64" } ?: "arm64"
    val detectedServerVersion = state?.serverVersion.orEmpty()
    val versionNote = when {
        detectedServerVersion.isNotBlank() ->
            "检测到已有 frida-server $detectedServerVersion；frida-inject 和 Python frida 绑定跟随这个版本，避免 server 与客户端版本错配。"
        else ->
            "未检测到已有 server；向导使用默认 Frida $fridaVersion，下载文件跟随这个版本；Python 绑定在终端内用同版本 devkit 本地生成并对齐该版本。"
    }
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        if (state == null) {
            Text(
                "Python frida 绑定部署在 Termux-X、官方 Termux 或 ZeroTermux 内；frida-server、frida-inject 是 Android 原生二进制，可放在 /data/local/tmp，也可放在终端 usr/bin。下面每张卡片单独检测该终端内的 python3、frida 绑定和客户端二进制。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "缺少 Python 宿主时，Root 内存雕刻和原生 frida-inject 通道仍可独立工作；缺少 CLI/inject 入口时不能发起 Hook。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!rootReady) {
                Text("读取终端私有前缀和 /data/local/tmp 需要 Root；未 Root 时请继续使用内存扫描或备用静态提取。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            TerminalRuntimePanel(runtimes, fridaVersion)
            return
        }

        Text(
            state.title,
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = if (state.ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error
        )
        Text(state.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(versionNote, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

        if (state.deviceAbi.isNotBlank() || state.selectedVersion.isNotBlank()) {
            Text(
                "ABI：${state.deviceAbi.ifBlank { "未知" }} · 架构：${state.arch.ifBlank { "未知" }}",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "匹配版本：${state.selectedVersion.ifBlank { "未知" }} · server 版本：${state.serverVersion.ifBlank { "未读取" }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (state.releaseUrl.isNotBlank()) {
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                Text("官方发布页", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { uriHandler.openUri(state.releaseUrl) }) { Text("打开") }
            }
        }
        FridaAssetRow(
            label = "frida-server",
            version = fridaVersion,
            arch = archLabel,
            sourceUrl = state.serverUrl
        )
        FridaAssetRow(
            label = "frida-inject",
            version = fridaVersion,
            arch = archLabel,
            sourceUrl = state.injectUrl
        )
        if (state.logs.isNotEmpty()) {
            Text("向导日志", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            SelectionContainer {
                Text(
                    state.logs.joinToString("\n"),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        TerminalRuntimePanel(runtimes, fridaVersion)

        Text("手动备用步骤", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
        val archLabel = state.arch.ifBlank { "arm64" }
        val versionLabel = fridaVersion
        val steps = listOf(
            "1. 确认架构：${state.deviceAbi.ifBlank { "arm64-v8a" }} → $archLabel；本 App 安装包只含 arm64-v8a。",
            "2. 打开官方发布页，下载 frida-inject-$versionLabel-android-$archLabel.xz；若 server 也缺失，再下载同名 frida-server .xz。",
            "3. 解压 .xz，把解压后的 frida-inject 放到 /data/local/tmp/；frida-server 也放到同一目录。",
            "4. 将权限设为可执行（755），回到本页点“检测”。",
            "5. Termux-X / ZeroTermux / Termux 的原生前缀都会被通配扫描：/data/data/*/files/usr/bin；里面的 frida、frida-inject、python3 都会被识别。",
            "6. 如果 Frida 工具装在 Kali/proot 容器内部，通常不能直接 Hook 手机宿主 App；这种情况优先使用向导下载 Android 原生 frida-inject。",
            "7. Python 宿主是可选接收端：Termux 无官方 PyPI frida wheel；如需手动安装，使用与 server/inject 同版本的 Android devkit 和 frida-python 绑定生成器。Python 宿主不可用时，Root 内存雕刻和原生 frida-inject 通道仍可独立工作。"
        )
        steps.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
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
                onCopy = { command ->
                    copiedCommand = command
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
    onCopy: (String) -> Unit
) {
    val context = LocalContext.current
    val uriHandler = LocalUriHandler.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val prefixDir = runtime.dataDir.ifBlank { "/data/data/${runtime.packageName}" }
    val commands = deploymentCommands(fridaVersion)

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
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                onClick = { DexForgeTerminalRuntimes.launch(context, runtime) }
            ) {
                CompactButtonText("启动")
            }
            OutlinedButton(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                onClick = { uriHandler.openUri(runtime.downloadUrl) }
            ) {
                CompactButtonText("下载")
            }
            TextButton(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                onClick = { uriHandler.openUri(runtime.sourceUrl) }
            ) {
                CompactButtonText("源码")
            }
            OutlinedButton(
                modifier = Modifier.weight(1.45f),
                contentPadding = PaddingValues(horizontal = 2.dp, vertical = 4.dp),
                onClick = onToggle
            ) {
                CompactButtonText(if (expanded) "收起(可展开)" else "部署指导(可展开)")
            }
        }

        if (expanded) {
            Text(
                "在 ${runtime.name} 内安装可选 Python Frida 绑定；三张终端的命令相同，因为它们都是 arm64 Termux 兼容环境。PyPI 官方 wheel 不匹配 Android/Termux bionic；不要直接跑 pip install frida==...，下面用同版本 Android devkit 生成绑定。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            commands.forEach { command ->
                CommandCopyRow(command = command, copied = copiedCommand == command) { selected ->
                    scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("dexforge-command", selected)))
                    }
                    onCopy(selected)
                }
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
        runtime.hasHostPython -> "部署未完成：python3 已找到，frida 绑定导入失败"
        else -> "部署未完成：缺少 python3 或 frida 绑定"
    }
    val statusColor = when {
        !runtime.installed -> MaterialTheme.colorScheme.error
        runtime.hasHost -> MaterialTheme.colorScheme.primary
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
        fontSize = 11.sp,
        lineHeight = 13.sp,
        maxLines = 1,
        softWrap = false
    )
}

private fun deploymentCommands(fridaVersion: String): List<String> = listOf(
    "pkg update",
    "pkg install python-pip git wget xz-utils clang glib g-ir-scanner gobject-introspection -y",
    "mkdir -p \$HOME/frida-devkit",
    "cd \$HOME/frida-devkit",
    "wget https://github.com/frida/frida/releases/download/$fridaVersion/frida-core-devkit-$fridaVersion-android-arm64.tar.xz",
    "tar -xJf frida-core-devkit-$fridaVersion-android-arm64.tar.xz",
    "git clone https://github.com/AbhiTheModder/frida-python.git \$HOME/frida-python",
    "cd \$HOME/frida-python",
    "FRIDA_VERSION=$fridaVersion FRIDA_CORE_DEVKIT=\$HOME/frida-devkit pip install .",
    "python3 -c \"import frida; print(frida.__version__)\""
)

@Composable
private fun FridaAssetRow(label: String, version: String, arch: String, sourceUrl: String) {
    val uriHandler = LocalUriHandler.current
    val fileName = "$label-$version-android-$arch.xz"
    val url = DexForgeFridaEngine.releaseAssetUrl(label, version, arch)
    Row(
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            SelectionContainer { Text(fileName, style = MaterialTheme.typography.bodySmall) }
            if (sourceUrl.isNotBlank()) {
                Text("向导来源：$sourceUrl", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        OutlinedButton(onClick = { uriHandler.openUri(url) }) { Text("下载") }
    }
}

@Composable
private fun CommandCopyRow(command: String, copied: Boolean, onCopy: (String) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
        SelectionContainer {
            Text(command, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = { onCopy(command) }) { Text(if (copied) "已复制" else "复制") }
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
        result.outDir?.let { Text("输出目录：$it", style = MaterialTheme.typography.bodySmall) }
        result.exportedDir?.let { Text("外部副本：$it", style = MaterialTheme.typography.bodySmall) }
        result.fridaEnv?.let { Text("Frida：${it.summary}", style = MaterialTheme.typography.bodySmall) }
        Text("DEX：${result.dexFiles.size} 个；SO：${result.soFiles.size} 个", style = MaterialTheme.typography.bodySmall)

        if (result.dexFiles.isNotEmpty()) {
            Text("DEX 产物", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            result.dexFiles.take(20).forEach {
                Text(
                    "· ${it.relativePath}（${it.sizeBytes / 1024} KB · ${it.sha256.take(12)}…）",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
        if (result.soFiles.isNotEmpty()) {
            Text("SO 产物", style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Medium)
            result.soFiles.take(20).forEach {
                Text(
                    "· ${it.relativePath}（${it.sizeBytes / 1024} KB · ${it.sha256.take(12)}…）",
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
