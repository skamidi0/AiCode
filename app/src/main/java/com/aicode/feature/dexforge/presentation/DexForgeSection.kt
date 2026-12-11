package com.aicode.feature.dexforge.presentation

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.ui.unit.dp
import com.aicode.core.theme.Spacing
import com.aicode.feature.dexforge.domain.DexForgeAppInfo
import com.aicode.feature.dexforge.domain.DexForgeEngine
import com.aicode.feature.dexforge.domain.DexForgeRequest
import com.aicode.feature.dexforge.domain.DexForgeResult
import com.aicode.feature.dexforge.domain.DexForgeRunner
import com.aicode.feature.dexforge.domain.DexForgeSettingsRepository
import com.aicode.feature.dexforge.domain.DexForgeUpstreamChecker
import com.aicode.feature.dexforge.domain.DexForgeUpstreamResult
import kotlinx.coroutines.launch

/** DEXFORGE 精简工作台：目标选择、Root 引擎参数、日志与产物清单；Agent 复用同一 Runner。 */
@Composable
fun DexForgeSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember(context) { DexForgeSettingsRepository(context) }

    var apps by remember { mutableStateOf<List<DexForgeAppInfo>>(emptyList()) }
    var packageName by remember { mutableStateOf("") }
    var selectedEngine by remember { mutableStateOf(DexForgeEngine.fromId(settings.engine)) }
    var waitSeconds by remember { mutableStateOf(settings.waitSeconds) }
    var rounds by remember { mutableStateOf(settings.rounds) }
    var launchIfNeeded by remember { mutableStateOf(settings.launchIfNeeded) }
    var export by remember { mutableStateOf(settings.export) }
    var dumpSo by remember { mutableStateOf(settings.dumpSo) }
    var includeSystem by remember { mutableStateOf(settings.includeSystemApps) }
    var maxScanMb by remember { mutableStateOf(settings.maxScanMb) }
    var busy by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<DexForgeResult?>(null) }
    var upstream by remember { mutableStateOf<DexForgeUpstreamResult?>(null) }
    var checkingUpstream by remember { mutableStateOf(false) }

    LaunchedEffect(includeSystem) {
        apps = DexForgeRunner.listApps(context, includeSystem)
    }

    fun saveSettings() {
        settings.engine = selectedEngine.id
        settings.waitSeconds = waitSeconds
        settings.rounds = rounds
        settings.launchIfNeeded = launchIfNeeded
        settings.export = export
        settings.dumpSo = dumpSo
        settings.includeSystemApps = includeSystem
        settings.maxScanMb = maxScanMb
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
            "Root maps 内存雕刻为主，配合私有目录、VDEX/OAT 与 SO 转储。APK 静态提取只是免 Root 备用通道；加固样本通常只能拿到壳 DEX。Frida 脚本已打包，注入能力放到二期。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        OutlinedTextField(
            value = packageName,
            onValueChange = { packageName = it },
            label = { Text("目标应用包名") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )

        if (apps.isNotEmpty()) {
            Text(
                "已安装应用（${if (includeSystem) "含系统应用" else "仅用户应用"}）",
                style = MaterialTheme.typography.bodyMedium
            )
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                apps.take(12).forEach { app ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(app.label, style = MaterialTheme.typography.bodyMedium)
                            Text(app.packageName, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        OutlinedButton(onClick = { packageName = app.packageName }) { Text("选择") }
                    }
                }
            }
        }

        Text("引擎", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            DexForgeEngine.entries.filter { it != DexForgeEngine.FRIDA }.forEach { engine ->
                FilterChip(
                    selected = selectedEngine == engine,
                    onClick = { selectedEngine = engine },
                    label = { Text(engine.label) }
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
                enabled = !busy && packageName.isNotBlank(),
                onClick = {
                    saveSettings()
                    busy = true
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
                            maxScanMb = maxScanMb
                        )
                        result = DexForgeRunner.run(context, request)
                        busy = false
                    }
                }
            ) { Text(if (busy) "运行中…" else "开始脱壳") }

            OutlinedButton(
                enabled = !checkingUpstream,
                onClick = {
                    checkingUpstream = true
                    scope.launch {
                        upstream = DexForgeUpstreamChecker.check()
                        checkingUpstream = false
                    }
                }
            ) { Text("检查上游") }
        }

        if (busy) Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.height(18.dp), strokeWidth = 2.dp)
            Text("DEXFORGE 正在执行，请保持前台或允许后台运行", style = MaterialTheme.typography.bodySmall)
        }

        upstream?.let { UpstreamPanel(it) }
        result?.let { ResultPanel(it) }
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
            if (state.changedCoreFiles.isNotEmpty()) {
                Text("变更核心文件：${state.changedCoreFiles.size}", style = MaterialTheme.typography.bodySmall)
            }
            if (state.changedScripts.isNotEmpty()) {
                Text("变更 Frida 脚本：${state.changedScripts.size}", style = MaterialTheme.typography.bodySmall)
            }
            Text("仅提示变更，不会自动覆盖本地适配代码。", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ResultPanel(result: DexForgeResult) {
    HorizontalDivider()
    Column(verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        Text(result.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
        result.outDir?.let { Text("输出目录：$it", style = MaterialTheme.typography.bodySmall) }
        result.exportedDir?.let { Text("外部副本：$it", style = MaterialTheme.typography.bodySmall) }
        Text("DEX：${result.dexFiles.size} 个；SO：${result.soFiles.size} 个", style = MaterialTheme.typography.bodySmall)
        result.dexFiles.take(12).forEach {
            Text("· ${it.relativePath}（${it.sizeBytes / 1024} KB）", style = MaterialTheme.typography.bodySmall)
        }
        result.soFiles.take(8).forEach {
            Text("· SO ${it.relativePath}（${it.sizeBytes / 1024} KB）", style = MaterialTheme.typography.bodySmall)
        }
        if (result.packers.isNotEmpty()) {
            Text("壳特征：${result.packers.joinToString { it.name }}", style = MaterialTheme.typography.bodySmall)
        }
        Text(
            result.detail.take(1_200),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
