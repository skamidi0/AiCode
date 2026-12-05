package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import com.aicode.core.theme.Spacing
import com.aicode.feature.reverse.MirrorChannel
import com.aicode.feature.reverse.MirrorFilter
import com.aicode.feature.reverse.MirrorSource
import com.aicode.feature.reverse.ReverseDownloadConfig
import com.aicode.feature.reverse.ReverseDownloadMode
import com.aicode.feature.reverse.ReverseReleaseInfo
import com.aicode.feature.reverse.ReverseToolCatalog
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.settings.presentation.ReverseSettingsState
import com.aicode.feature.settings.presentation.ReverseToolsViewModel
import kotlinx.coroutines.launch

/** 逆向分析工具链：radare2、DexSQL、ddc、dae 一键装进容器，AI 可直接调用。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReverseToolsSection() {
    val viewModel = hiltViewModel<ReverseToolsViewModel>()
    val installer: ReverseToolsInstaller = viewModel.installer
    val state: ReverseSettingsState = viewModel.state
    val scope = rememberCoroutineScope()
    var busyTool by remember { mutableStateOf<String?>(null) }
    var log by remember { mutableStateOf("") }
    var showMirrors by remember { mutableStateOf(false) }
    var detectTick by remember { mutableStateOf(0) }

    // 读一次 detectTick，安装/重装后重算按钮状态。
    val containerReady = remember(detectTick) { installer.isContainerReady() }
    val r2Ready = remember(busyTool, detectTick) { installer.isR2Ready() }
    val dexsqlReady = remember(busyTool, detectTick) { installer.isDexSqlReady() }
    val daeReady = remember(busyTool, detectTick) { installer.isDaeReady() }
    val ddcReady = remember(busyTool, detectTick) { installer.isDdcReady() }
    val dexfinderReady = remember(busyTool, detectTick) { installer.isDexFinderReady() }
    val blutterReady = remember(busyTool, detectTick) { installer.isBlutterReady() }
    val installedVersions = mapOf(
        ReverseToolCatalog.R2 to installer.installedVersion(ReverseToolCatalog.R2),
        ReverseToolCatalog.DEXSQL to installer.installedVersion(ReverseToolCatalog.DEXSQL),
        ReverseToolCatalog.DAE to installer.installedVersion(ReverseToolCatalog.DAE),
        ReverseToolCatalog.DDC to installer.installedVersion(ReverseToolCatalog.DDC),
        ReverseToolCatalog.DEXFINDER to installer.installedVersion(ReverseToolCatalog.DEXFINDER),
        ReverseToolCatalog.BLUTTER to installer.installedVersion(ReverseToolCatalog.BLUTTER)
    )
    val readyMap = mapOf(
        ReverseToolCatalog.R2 to r2Ready,
        ReverseToolCatalog.DEXSQL to dexsqlReady,
        ReverseToolCatalog.DAE to daeReady,
        ReverseToolCatalog.DDC to ddcReady,
        ReverseToolCatalog.DEXFINDER to dexfinderReady,
        ReverseToolCatalog.BLUTTER to blutterReady
    )
    val updateCount = ReverseToolCatalog.SPECS.count { spec ->
        val installed = installedVersions[spec.id]
        val latest = state.updates[spec.id]
        installed != null && latest != null && hasUpdate(spec, latest.version, installed)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Text("逆向分析", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(
            "radare2：反汇编 / 函数分析；DexSQL：用 SQL 查类、方法、字符串与调用关系；" +
                "ddc 反编译 DEX；dae/Blutter 分析 Flutter libapp.so；dexfinder 检索方法/字段/字符串、追踪调用链并按 mapping 反混淆。装进容器后 AI 可直接调用。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(
                "容器状态：" + if (containerReady) "已就绪" else "未就绪（先去「终端」完成容器初始化）",
                style = MaterialTheme.typography.bodyMedium,
                color = if (containerReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { detectTick++ }) { Text("重新检测") }
        }

        DownloadEnvironmentCard(
            config = state.config,
            checking = state.checkingUpdates,
            updateCount = updateCount,
            updateErrors = state.updateErrors,
            onMode = viewModel::setMode,
            onFilter = viewModel::setFilter,
            onFallback = viewModel::setFallbackToOfficial,
            onManageMirrors = { showMirrors = true },
            onCheckUpdates = { viewModel.checkUpdates(force = true) }
        )

        HorizontalDivider()

        RuntimeTraceSettingsRow(
            title = "Binder/IPC trace",
            description = "Root shell 调用 am trace-ipc；只保留时序文本，Parcel 参数不解码。",
            checked = state.binderTraceEnabled,
            onCheckedChange = viewModel::setBinderTraceEnabled
        )
        RuntimeTraceSettingsRow(
            title = "网络连接记录器",
            description = "loopback 代理记录地址、端口和字节量；不解密 HTTPS，不绕过证书绑定。",
            checked = state.networkRecorderEnabled,
            onCheckedChange = viewModel::setNetworkRecorderEnabled
        )
        RuntimeTraceSettingsRow(
            title = "DEX 类模型（可选，默认关闭）",
            description = "开启后才解析类继承、接口、字段和方法原型；样本较大时更占内存，默认不启用。",
            checked = state.dexModelEnabled,
            onCheckedChange = viewModel::setDexModelEnabled
        )
        ToolCard(
            spec = ReverseToolCatalog.spec(ReverseToolCatalog.R2)!!,
            description = "反汇编 / 函数分析，官方 Linux arm64 Debian 包，约 8MB。",
            installed = r2Ready,
            installedVersion = installedVersions[ReverseToolCatalog.R2],
            latest = state.updates[ReverseToolCatalog.R2],
            containerReady = containerReady,
            busy = busyTool != null,
            sizeText = "约 8MB",
            onInstall = { release, force ->
                scope.launch {
                    busyTool = ReverseToolCatalog.R2
                    installer.installR2(release, force) { log = it }
                    busyTool = null
                    detectTick++
                }
            },
            onSelfTest = {
                scope.launch {
                    busyTool = ReverseToolCatalog.R2
                    val f = java.io.File(installer.workDir, "test.txt").apply {
                        parentFile?.mkdirs(); writeText("aicode r2 test")
                    }
                    log = installer.runR2(f, "izz~aicode", 60_000)
                    busyTool = null
                }
            }
        )

        HorizontalDivider()

        ToolCard(
            spec = ReverseToolCatalog.spec(ReverseToolCatalog.DEXSQL)!!,
            description = "用 SQL 查询 APK/DEX 的类、方法、字符串和调用关系。glibc 版，Ubuntu/Debian 容器可用。",
            installed = dexsqlReady,
            installedVersion = installedVersions[ReverseToolCatalog.DEXSQL],
            latest = state.updates[ReverseToolCatalog.DEXSQL],
            containerReady = containerReady,
            busy = busyTool != null,
            sizeText = "约 19MB",
            onInstall = { release, force ->
                scope.launch {
                    busyTool = ReverseToolCatalog.DEXSQL
                    installer.installDexSql(release, force) { log = it }
                    busyTool = null
                    detectTick++
                }
            }
        )

        HorizontalDivider()

        ToolCard(
            spec = ReverseToolCatalog.spec(ReverseToolCatalog.DAE)!!,
            description = "Flutter 专用：分析 libapp.so（Dart AOT snapshot），导出符号给 IDA/r2/Frida，也能反编译成 Dart。",
            installed = daeReady,
            installedVersion = installedVersions[ReverseToolCatalog.DAE],
            latest = state.updates[ReverseToolCatalog.DAE],
            containerReady = containerReady,
            busy = busyTool != null,
            sizeText = "约 16MB",
            onInstall = { release, force ->
                scope.launch {
                    busyTool = ReverseToolCatalog.DAE
                    installer.installDae(release, force) { log = it }
                    busyTool = null
                    detectTick++
                }
            }
        )

        HorizontalDivider()

        ToolCard(
            spec = ReverseToolCatalog.spec(ReverseToolCatalog.BLUTTER)!!,
            description = "Flutter Dart AOT 分析：支持 APK 或含 libapp.so/libflutter.so 的 arm64-v8a 目录；源码按 Git main 拉取更新，首次分析会编译对应 Dart VM。",
            installed = blutterReady,
            installedVersion = installedVersions[ReverseToolCatalog.BLUTTER],
            latest = state.updates[ReverseToolCatalog.BLUTTER],
            containerReady = containerReady,
            busy = busyTool != null,
            sizeText = "源码约数 MB，Dart VM 构建缓存随目标版本生成",
            onInstall = { release, force ->
                scope.launch {
                    busyTool = ReverseToolCatalog.BLUTTER
                    installer.installBlutter(release, force) { log = it }
                    busyTool = null
                    detectTick++
                }
            }
        )

        HorizontalDivider()

        ToolCard(
            spec = ReverseToolCatalog.spec(ReverseToolCatalog.DDC)!!,
            description = "DEX → Java 反编译，输出可用 javac 校验；适合脱壳后的业务 dex。",
            installed = ddcReady,
            installedVersion = installedVersions[ReverseToolCatalog.DDC],
            latest = state.updates[ReverseToolCatalog.DDC],
            containerReady = containerReady,
            busy = busyTool != null,
            sizeText = "约 4MB",
            onInstall = { release, force ->
                scope.launch {
                    busyTool = ReverseToolCatalog.DDC
                    installer.installDdc(release, force) { log = it }
                    busyTool = null
                    detectTick++
                }
            }
        )

        HorizontalDivider()

        ToolCard(
            spec = ReverseToolCatalog.spec(ReverseToolCatalog.DEXFINDER)!!,
            description = "方法、字段和字符串检索，调用链追踪；加载 ProGuard/R8 mapping.txt 后反混淆类名与方法名。静态 Linux arm64 Go 二进制。",
            installed = dexfinderReady,
            installedVersion = installedVersions[ReverseToolCatalog.DEXFINDER],
            latest = state.updates[ReverseToolCatalog.DEXFINDER],
            containerReady = containerReady,
            busy = busyTool != null,
            sizeText = "约 1MB 压缩包",
            onInstall = { release, force ->
                scope.launch {
                    busyTool = ReverseToolCatalog.DEXFINDER
                    installer.installDexFinder(release, force) { log = it }
                    busyTool = null
                    detectTick++
                }
            }
        )

        if (busyTool != null) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.width(18.dp).height(18.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(Spacing.sm))
                Text("安装中，可在下方日志查看进度", style = MaterialTheme.typography.bodySmall)
            }
        }

        if (log.isNotBlank()) {
            SelectionContainer {
                Text(log, style = MaterialTheme.typography.bodySmall, modifier = Modifier.fillMaxWidth())
            }
        }

        Text(
            "装好后直接跟 AI 说：「用 dexsql 查这个 apk 里所有包含 /api/ 的字符串」或「用 r2 分析这个 so 的函数」即可。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    if (showMirrors) {
        MirrorManagerSheet(
            config = state.config,
            testing = state.testingMirrors,
            onTestOne = { id -> viewModel.testMirror(id) { log = it } },
            onTestAll = { viewModel.testAllMirrors { log = it } },
            onSelect = viewModel::selectMirror,
            onToggle = viewModel::setMirrorEnabled,
            onDelete = viewModel::deleteMirror,
            onAdd = { name, template, channel -> viewModel.addMirror(name, template, channel) },
            onDismiss = { showMirrors = false }
        )
    }
}

@Composable
internal fun DownloadEnvironmentCard(
    config: ReverseDownloadConfig,
    checking: Boolean,
    updateCount: Int,
    updateErrors: List<String>,
    onMode: (ReverseDownloadMode) -> Unit,
    onFilter: (MirrorFilter) -> Unit,
    onFallback: (Boolean) -> Unit,
    onManageMirrors: () -> Unit,
    onCheckUpdates: () -> Unit,
    showCheckButton: Boolean = true
) {
    Text("下载环境", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
    Text(
        "镜像只负责加速传输，下载完成后会用 GitHub Release 的 SHA-256 校验；校验不通过不会替换现有文件。",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )

    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        ReverseDownloadMode.entries.forEach { mode ->
            FilterChip(
                selected = config.mode == mode,
                onClick = { onMode(mode) },
                label = { Text(mode.label) }
            )
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        MirrorFilter.entries.forEach { filter ->
            FilterChip(
                selected = config.filter == filter,
                onClick = { onFilter(filter) },
                label = { Text(filter.label) }
            )
        }
    }

    val sourceText = when (config.mode) {
        ReverseDownloadMode.OFFICIAL -> "当前：GitHub 官方直连"
        ReverseDownloadMode.MIRROR -> "当前镜像：${config.activeMirror()?.name ?: "未选择"}"
        ReverseDownloadMode.AUTO -> {
            val best = config.autoMirrors().firstOrNull()
            if (best == null) "当前：没有可用镜像，走官方"
            else "自动择优：${best.name}（${best.speedLabel}）"
        }
    }
    Text(sourceText, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)

    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Text("失败自动回退官方", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = config.fallbackToOfficial, onCheckedChange = onFallback)
    }

    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        OutlinedButton(onClick = onManageMirrors) {
            Text("镜像源管理（${config.mirrors.count { it.enabled }}/${config.mirrors.size}）")
        }
        if (showCheckButton) {
            OutlinedButton(onClick = onCheckUpdates, enabled = !checking) {
                Text(if (checking) "检查中…" else if (updateCount > 0) "发现 $updateCount 个更新" else "检查上游更新")
            }
        }
    }

    if (showCheckButton && updateCount > 0) {
        Text(
            "上游有 $updateCount 个工具可更新，点对应工具的「更新」即可直接走当前下载环境。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary
        )
    }
    if (showCheckButton) {
        updateErrors.take(2).forEach {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun RuntimeTraceSettingsRow(
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun ToolCard(
    spec: ReverseToolCatalog.ToolSpec,
    description: String,
    installed: Boolean,
    installedVersion: String?,
    latest: ReverseReleaseInfo?,
    containerReady: Boolean,
    busy: Boolean,
    sizeText: String,
    onInstall: (ReverseReleaseInfo?, Boolean) -> Unit,
    onSelfTest: (() -> Unit)? = null
) {
    val updateAvailable = installed && installedVersion != null &&
        latest != null && hasUpdate(spec, latest.version, installedVersion)
    val displayVersion = installedVersion ?: spec.currentVersion
    Text("${spec.label} ${displayVersion}", style = MaterialTheme.typography.titleMedium)
    Text(
        if (installed) "已安装" + (latest?.let { " · 上游 ${it.version}" } ?: "")
        else "未安装（$sizeText）" + (latest?.let { " · 上游 ${it.version}" } ?: ""),
        style = MaterialTheme.typography.bodySmall
    )
    if (updateAvailable) {
        Text(
            "发现上游新版本 ${latest!!.version}，可直接更新",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary
        )
    } else if (installed && latest != null) {
        Text("已是最新版本", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

    Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Button(
            enabled = !busy && containerReady,
            onClick = {
                val target = if (updateAvailable) latest else null
                onInstall(target, installed)
            }
        ) {
            Text(
                when {
                    !installed -> "安装"
                    updateAvailable -> "更新到 ${latest!!.version}"
                    else -> "重装"
                }
            )
        }
        if (onSelfTest != null) {
            OutlinedButton(enabled = installed && !busy, onClick = onSelfTest) { Text("自检") }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MirrorManagerSheet(
    config: ReverseDownloadConfig,
    testing: Boolean,
    onTestOne: (String) -> Unit,
    onTestAll: () -> Unit,
    onSelect: (String) -> Unit,
    onToggle: (String, Boolean) -> Unit,
    onDelete: (String) -> Unit,
    onAdd: (String, String, MirrorChannel) -> String?,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var newName by remember { mutableStateOf("") }
    var newTemplate by remember { mutableStateOf("") }
    var newChannel by remember { mutableStateOf(MirrorChannel.FAST) }
    var addError by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            Text("镜像源管理", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
            Text(
                "支持 {url}（完整链接）和 {url_no_scheme}（去掉 https://）两个占位符；不写占位符时按“前缀 + 原链接”拼接。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedButton(onClick = onTestAll, enabled = !testing) {
                    Text(if (testing) "测速中…" else "全部测速")
                }
                Text(
                    if (testing) "正在测速，日志会显示在页面底部" else "按下载速度自动排序",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            config.mirrors.forEach { mirror ->
                MirrorRow(
                    mirror = mirror,
                    selected = config.selectedMirrorId == mirror.id,
                    testing = testing,
                    onTest = { onTestOne(mirror.id) },
                    onSelect = { onSelect(mirror.id) },
                    onToggle = { onToggle(mirror.id, it) },
                    onDelete = { onDelete(mirror.id) }
                )
            }

            HorizontalDivider()
            Text("添加镜像", style = MaterialTheme.typography.titleMedium)
            OutlinedTextField(
                value = newName,
                onValueChange = { newName = it },
                label = { Text("名称") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            OutlinedTextField(
                value = newTemplate,
                onValueChange = { newTemplate = it },
                label = { Text("地址模板，例如 https://gh-proxy.com/{url}") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                MirrorChannel.entries.forEach { channel ->
                    FilterChip(
                        selected = newChannel == channel,
                        onClick = { newChannel = channel },
                        label = { Text(channel.label) }
                    )
                }
            }
            addError?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            Button(onClick = {
                addError = onAdd(newName, newTemplate, newChannel)
                if (addError == null) {
                    newName = ""
                    newTemplate = ""
                }
            }) { Text("添加") }
        }
    }
}

@Composable
private fun MirrorRow(
    mirror: MirrorSource,
    selected: Boolean,
    testing: Boolean,
    onTest: () -> Unit,
    onSelect: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            Text(
                mirror.name,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f)
            )
            Text(
                mirror.channel.label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.width(Spacing.sm))
            Switch(checked = mirror.enabled, onCheckedChange = onToggle)
        }
        Text(
            mirror.urlTemplate,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            mirror.speedLabel + if (mirror.lastTestError.isNullOrBlank()) "" else "（${mirror.lastTestError}）",
            style = MaterialTheme.typography.bodySmall,
            color = if (mirror.lastTestError.isNullOrBlank()) MaterialTheme.colorScheme.onSurfaceVariant
            else MaterialTheme.colorScheme.error
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            TextButton(enabled = !testing, onClick = onTest) { Text("测速") }
            TextButton(enabled = mirror.enabled, onClick = onSelect) {
                Text(if (selected) "当前" else "设为当前")
            }
            TextButton(onClick = onDelete) { Text("删除") }
        }
        HorizontalDivider()
    }
}

private fun hasUpdate(spec: ReverseToolCatalog.ToolSpec, candidate: String, current: String): Boolean {
    if (spec.source == ReverseToolCatalog.ToolSource.GIT) return candidate.isNotBlank() && candidate != current
    return isNewerVersion(candidate, current)
}

private fun isNewerVersion(candidate: String, current: String): Boolean {
    val a = versionParts(candidate)
    val b = versionParts(current)
    if (a.isEmpty() || b.isEmpty()) return false
    val size = maxOf(a.size, b.size)
    for (i in 0 until size) {
        val left = a.getOrElse(i) { 0 }
        val right = b.getOrElse(i) { 0 }
        if (left != right) return left > right
    }
    return false
}

private fun versionParts(value: String): List<Int> =
    Regex("\\d+").findAll(value.removePrefix("v")).mapNotNull { it.value.toIntOrNull() }.toList()
