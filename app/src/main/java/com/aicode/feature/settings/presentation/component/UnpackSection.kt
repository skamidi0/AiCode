package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.compose.ui.unit.dp
import com.aicode.core.theme.Spacing
import com.aicode.feature.unpack.PackerHit
import com.aicode.feature.unpack.UnpackAppInfo
import com.aicode.feature.unpack.UnpackEngine
import com.aicode.feature.unpack.UnpackToolCatalog
import com.aicode.feature.smali.presentation.AxmlPatchInfoCard
import com.aicode.feature.smali.presentation.SmaliPatchInfoCard
import com.aicode.feature.settings.presentation.UnpackToolsViewModel
import kotlinx.coroutines.launch
import java.io.File

/**
 * 脱壳入口。
 *
 * 通道说明必须写清楚：只有 root 能读别的进程内存，Shizuku / 免 root 只能取包后静态提取。
 * 这一版没有接 LSPosed 模块，界面里明确标注。
 */
@Composable
fun UnpackSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val unpackTools = hiltViewModel<UnpackToolsViewModel>()
    val toolState = unpackTools.state
    var showMirrors by remember { mutableStateOf(false) }
    val engineUpdatable = toolState.latest?.let {
        UnpackToolCatalog.isNewer(it.version, toolState.installedVersion)
    } == true

    var apps by remember { mutableStateOf<List<UnpackAppInfo>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<UnpackAppInfo?>(null) }
    var rootReady by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf("") }
    var log by remember { mutableStateOf("") }
    var packers by remember { mutableStateOf<List<PackerHit>>(emptyList()) }
    var autoLaunch by remember { mutableStateOf(true) }
    var duration by remember { mutableStateOf(20) }
    var rounds by remember { mutableStateOf(1) }
    var dumpSo by remember { mutableStateOf(false) }
    var soFilter by remember { mutableStateOf("libapp.so") }

    LaunchedEffect(Unit) {
        rootReady = UnpackEngine.isRootReady()
        apps = UnpackEngine.listApps(context)
        loading = false
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Text("脱壳工具", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(
            "取包 + 壳检测 + 静态 dex 提取 + root 内存脱壳。完成后可在文件管理器或让 AI 直接读输出目录。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        SmaliPatchInfoCard()

        AxmlPatchInfoCard()

        DownloadEnvironmentCard(
            config = toolState.config,
            checking = toolState.checking,
            updateCount = 0,
            updateErrors = emptyList(),
            onMode = unpackTools::setMode,
            onFilter = unpackTools::setFilter,
            onFallback = unpackTools::setFallbackToOfficial,
            onManageMirrors = { showMirrors = true },
            onCheckUpdates = {},
            showCheckButton = false
        )

        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                "脱壳引擎 eBPFDexDumper ${toolState.installedVersion}",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f)
            )
            OutlinedButton(
                enabled = !toolState.checking,
                onClick = { unpackTools.checkUpdates(force = true) }
            ) {
                Text(if (toolState.checking) "检查中…" else "检查更新")
            }
        }
        Text(
            when {
                toolState.checking && toolState.latest == null -> "正在检查上游版本…"
                toolState.latest == null -> "上游版本检查失败，可点「检查更新」重试"
                engineUpdatable -> "上游已有 ${toolState.latest!!.version}，可直接更新"
                else -> "上游 ${toolState.latest!!.version} · 已是最新"
            },
            style = MaterialTheme.typography.bodySmall,
            color = if (engineUpdatable) MaterialTheme.colorScheme.primary
            else MaterialTheme.colorScheme.onSurfaceVariant
        )
        toolState.error?.let {
            Text("检查失败：$it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
        if (engineUpdatable) {
            Button(
                enabled = busy.isBlank(),
                onClick = {
                    scope.launch {
                        busy = "更新引擎"
                        log = "正在更新 eBPFDexDumper ${toolState.latest?.version.orEmpty()}…"
                        unpackTools.update(
                            onLog = { log = it },
                            onDone = { ok ->
                                busy = ""
                                if (ok) {
                                    log = "eBPFDexDumper 更新完成。"
                                    if (rootReady) {
                                        scope.launch {
                                            busy = "引擎自检"
                                            val self = UnpackEngine.testEbpfEngine(context)
                                            log = buildString {
                                                append("eBPFDexDumper 更新完成，root 自检退出码 ${self.exitCode}。")
                                                if (self.output.isNotBlank()) append("\n").append(self.output.takeLast(800))
                                                if (self.exitCode != 0) append("\n自检未通过，请检查 root 授权或引擎兼容性。")
                                            }
                                            busy = ""
                                        }
                                    } else {
                                        log = "eBPFDexDumper 更新完成。当前没有 root，无法运行自检；root 后可直接用于脱壳。"
                                    }
                                }
                            }
                        )
                    }
                }
            ) { Text("更新引擎到 ${toolState.latest?.version.orEmpty()}") }
        }
        if (rootReady) {
            TextButton(
                enabled = busy.isBlank(),
                onClick = {
                    scope.launch {
                        busy = "引擎自检"
                        log = "正在以 root 运行 eBPFDexDumper --version…"
                        val self = UnpackEngine.testEbpfEngine(context)
                        log = buildString {
                            append("exit=${self.exitCode}\n")
                            append(self.output.takeLast(800))
                        }
                        busy = ""
                    }
                }
            ) { Text("自检引擎") }
        }

        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            ChannelBadge("Root", rootReady)
            ChannelBadge("Shizuku", true, hint = "仅取包")
            ChannelBadge("LSPosed", true, hint = "需启用模块")
        }

        Text(
            "通道能力：root = 读进程内存，能拿到解密后的业务 dex；Shizuku / 免 root = 只能取包 + 静态提取，" +
                "加固包通常只有壳的 dex（SELinux 不允许读别的进程内存）；LSPosed = 内置模块，需在 LSPosed 里启用并勾选目标应用。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        HorizontalDivider()

        if (loading) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.height(20.dp))
                Spacer(Modifier.height(0.dp))
                Text("  正在枚举已安装应用…", style = MaterialTheme.typography.bodyMedium)
            }
        } else {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                label = { Text("搜索应用名 / 包名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            val filtered = apps.filter {
                query.isBlank() || it.label.contains(query, true) || it.packageName.contains(query, true)
            }.take(60)

            Text(
                "共 ${apps.size} 个可启动应用，当前显示 ${filtered.size} 个",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            filtered.forEach { app ->
                val isSelected = selected?.packageName == app.packageName
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            selected = app
                            packers = emptyList()
                            log = ""
                        }
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.fillMaxWidth(0.85f)) {
                        Text(
                            text = if (isSelected) "● ${app.label}" else app.label,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                        )
                        Text(
                            app.packageName + if (app.versionName.isNotBlank()) " · ${app.versionName}" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            HorizontalDivider()

            val current = selected
            if (current == null) {
                Text("先在上面选一个应用。", style = MaterialTheme.typography.bodyMedium)
            } else {
                Text("目标：${current.label}", style = MaterialTheme.typography.titleMedium)
                Text(current.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(
                    "APK：${current.apkPath}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (packers.isNotEmpty()) {
                    Text("壳检测：", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
                    packers.forEach { hit ->
                        Text(
                            "· ${hit.name}  (${hit.evidence.firstOrNull().orEmpty()})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    Text("采样时长", style = MaterialTheme.typography.bodySmall)
                    listOf(15, 30, 60).forEach { sec ->
                        OutlinedButton(
                            enabled = busy.isBlank(),
                            onClick = { duration = sec }
                        ) { Text(if (duration == sec) "● ${sec}s" else "${sec}s") }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
                    Text("采样轮数", style = MaterialTheme.typography.bodySmall)
                    listOf(1, 2, 3).forEach { n ->
                        OutlinedButton(
                            enabled = busy.isBlank(),
                            onClick = { rounds = n }
                        ) { Text(if (rounds == n) "● ${n}轮" else "${n}轮") }
                    }
                    Text("强壳用 2~3 轮增量", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = dumpSo, onCheckedChange = { dumpSo = it })
                    Text(
                        "  同时 dump .so（Flutter 的 libapp.so 就靠这个，抓到后可用 dae 分析）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                if (dumpSo) {
                    OutlinedTextField(
                        value = soFilter,
                        onValueChange = { soFilter = it },
                        label = { Text("so 过滤子串（留空 = 全部）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = autoLaunch, onCheckedChange = { autoLaunch = it })
                    Text(
                        "  未运行则自动拉起（等 8 秒）。建议先把目标 App 打开到主界面再点，壳解密更完整；关掉则只 dump 当前正在跑的进程。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    OutlinedButton(
                        enabled = busy.isBlank(),
                        onClick = {
                            scope.launch {
                                busy = "检测"
                                log = "正在扫描 APK 内的壳特征…"
                                val apks = UnpackEngine.acquireApks(context, current.packageName)
                                packers = UnpackEngine.detectPackers(apks)
                                log = if (apks.isEmpty()) {
                                    "取不到 APK：系统限制了访问，请改用 root 通道"
                                } else {
                                    "APK 文件 ${apks.size} 个；" + if (packers.isEmpty()) {
                                        "未命中已知壳特征（可能未加固，或用了未知壳）"
                                    } else {
                                        "命中：${packers.joinToString { it.name }}"
                                    }
                                }
                                busy = ""
                            }
                        }
                    ) { Text("检测壳") }

                    OutlinedButton(
                        enabled = busy.isBlank(),
                        onClick = {
                            scope.launch {
                                busy = "静态"
                                log = "正在取包…"
                                val apks = UnpackEngine.acquireApks(context, current.packageName)
                                if (apks.isEmpty()) {
                                    log = "取不到 APK（Android 11+ 对他人 APK 的读取可能被限制）"
                                    busy = ""
                                    return@launch
                                }
                                val out = File(context.filesDir, "unpack/${current.packageName}/static")
                                out.deleteRecursively()
                                log = "正在提取 classes*.dex…"
                                val dex = UnpackEngine.staticExtract(apks, out)
                                val ext = UnpackEngine.exportToExternal(context, out, "${current.packageName}-static")
                                log = buildString {
                                    append("静态提取完成：${dex.size} 个 dex\n")
                                    dex.forEach { append("· ${it.name}  ${it.length() / 1024} KB\n") }
                                    append("目录：${out.absolutePath}")
                                    if (ext != null) append("\n外部副本：${ext.absolutePath}")
                                    if (dex.isEmpty()) append("\n（没有可用 dex，说明是加固包，换 root 内存脱壳）")
                                }
                                busy = ""
                            }
                        }
                    ) { Text("静态提取") }

                    Button(
                        enabled = busy.isBlank() && rootReady,
                        onClick = {
                            scope.launch {
                                busy = "root"
                                log = "eBPF 引擎启动中：${rounds} 轮 × ${duration} 秒，边跑边记并回填字节码" +
                                    (if (dumpSo) "，同时抓 .so（过滤：${soFilter.ifBlank { "全部" }}）" else "") +
                                    "…（首次可能弹 su 授权）"
                                val stamp = System.currentTimeMillis()
                                val out = File(context.filesDir, "unpack/${current.packageName}/ebpf-$stamp")
                                val first = UnpackEngine.rootEbpfDump(
                                    context, current.packageName, out, duration, autoLaunch,
                                    rounds = rounds, dumpSo = dumpSo, soFilter = soFilter
                                )
                                var used = "eBPF"
                                var outcome = first
                                if (!first.ok) {
                                    // 内核没开 BPF / 内核版本太旧时退回到裸内存扫描
                                    log = "eBPF 未产出 dex，改用内存扫描兜底…\n" + first.detail
                                    val fallback = File(context.filesDir, "unpack/${current.packageName}/scan-$stamp")
                                    outcome = UnpackEngine.rootMemoryDump(
                                        context, current.packageName, fallback, launchIfNeeded = false
                                    )
                                    used = "内存扫描兜底"
                                }
                                val extDir = if (outcome.ok) File(outcome.outDir.orEmpty()) else out
                                val ext = UnpackEngine.exportToExternal(context, extDir, "${current.packageName}-root-$stamp")
                                log = buildString {
                                    append("[").append(used).append("] ").append(outcome.title).append('\n')
                                    append(outcome.detail)
                                    if (outcome.dexFiles.isNotEmpty()) {
                                        append("\n\n共 ${outcome.dexFiles.size} 个 dex：\n")
                                        outcome.dexFiles.forEach { append("· $it\n") }
                                    }
                                    append("\n目录：${outcome.outDir}")
                                    if (ext != null) append("\n外部副本：${ext.absolutePath}")
                                    append("\n引擎：eBPFDexDumper v0.2.8（GPL-3.0，github.com/chinleez/eBPFDexDumper-rs）")
                                    append("\n后处理：已按 MD5 去重、区分壳/业务 dex、生成 report.txt 与 classes.tsv")
                                }
                                busy = ""
                            }
                        }
                    ) { Text(if (rootReady) "Root 运行时脱壳" else "Root 不可用") }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    OutlinedButton(
                        enabled = busy.isBlank(),
                        onClick = {
                            scope.launch {
                                busy = "lsp"
                                log = "正在用 root 取回 LSP 模块产出…"
                                val out = File(context.filesDir, "unpack/${current.packageName}/lsp-${System.currentTimeMillis()}")
                                val outcome = UnpackEngine.collectLspDumps(context, current.packageName, out)
                                val ext = UnpackEngine.exportToExternal(context, out, "${current.packageName}-lsp")
                                log = buildString {
                                    append(outcome.title).append('\n').append(outcome.detail)
                                    if (outcome.dexFiles.isNotEmpty()) {
                                        append("\n\n共 ${outcome.dexFiles.size} 个 dex：\n")
                                        outcome.dexFiles.take(30).forEach { append("· $it\n") }
                                    }
                                    append("\n目录：${outcome.outDir}")
                                    if (ext != null) append("\n外部副本：${ext.absolutePath}")
                                }
                                busy = ""
                            }
                        }
                    ) { Text("收集 LSP 结果") }
                }

                Text(
                    "LSP 通道用法：在 LSPosed 里启用「AiCode」模块 → 勾选目标应用 → 冷启动目标应用（模块会在 6 秒和 20 秒各扫一次内存）→ " +
                        "回到这里点「收集 LSP 结果」。模块只 dump 内存 dex，不修复抽取壳的字节码，强壳仍建议用 eBPF。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (busy.isNotBlank()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(modifier = Modifier.height(18.dp))
                        Text("  $busy 进行中…", style = MaterialTheme.typography.bodySmall)
                    }
                }

                if (log.isNotBlank()) {
                    SelectionContainer {
                        Text(
                            log,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = Spacing.sm)
                        )
                    }
                }
            }
        }
    }

    if (showMirrors) {
        MirrorManagerSheet(
            config = toolState.config,
            testing = toolState.testingMirrors,
            onTestOne = { id -> unpackTools.testMirror(id) { log = it } },
            onTestAll = { unpackTools.testAllMirrors { log = it } },
            onSelect = unpackTools::selectMirror,
            onToggle = unpackTools::setMirrorEnabled,
            onDelete = unpackTools::deleteMirror,
            onAdd = { name, template, channel -> unpackTools.addMirror(name, template, channel) },
            onDismiss = { showMirrors = false }
        )
    }
}

@Composable
private fun ChannelBadge(name: String, ok: Boolean, hint: String? = null) {
    val color = if (ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline
    Text(
        text = "$name ${if (ok) "✓" else "✗"}${hint?.let { " ($it)" } ?: ""}",
        style = MaterialTheme.typography.labelMedium,
        color = color
    )
}
