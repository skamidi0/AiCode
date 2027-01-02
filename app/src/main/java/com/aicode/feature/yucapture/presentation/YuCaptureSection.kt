package com.aicode.feature.yucapture.presentation

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aicode.core.theme.Spacing
import com.aicode.feature.settings.presentation.component.SettingsDivider
import com.aicode.feature.settings.presentation.component.SettingsGroup
import com.aicode.feature.settings.presentation.component.SettingsGroupHeader
import com.aicode.feature.settings.presentation.component.SettingsRow
import com.aicode.feature.yucapture.domain.AndroidYuCapturePackageProbe
import com.aicode.feature.yucapture.domain.YuCaptureBridge
import com.aicode.feature.yucapture.domain.YuCaptureConfig
import com.aicode.feature.yucapture.domain.YuCaptureImportResult
import com.aicode.feature.yucapture.domain.YuCaptureMcpClient
import com.aicode.feature.yucapture.domain.YuCaptureQuery
import com.aicode.feature.yucapture.domain.YuCaptureRecordSummary
import com.aicode.feature.yucapture.domain.YuCaptureSettingsRepository
import com.aicode.feature.yucapture.domain.YuCaptureStatus
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

@Composable
fun YuCaptureSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val settings = remember { YuCaptureSettingsRepository(context) }
    val probe = remember { AndroidYuCapturePackageProbe(context) }
    val bridge = remember {
        val http = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()
        YuCaptureBridge(
            probe,
            YuCaptureMcpClient(http) { settings.current() },
            settings
        )
    }

    var config by remember { mutableStateOf(settings.current()) }
    var status by remember { mutableStateOf<YuCaptureStatus?>(null) }
    var records by remember { mutableStateOf<List<YuCaptureRecordSummary>>(emptyList()) }
    var imported by remember { mutableStateOf<YuCaptureImportResult?>(null) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var baseUrl by remember { mutableStateOf(config.baseUrl) }
    var token by remember { mutableStateOf(config.token) }
    var lanConfirmed by remember { mutableStateOf(config.lanConfirmed) }
    var keyword by remember { mutableStateOf(settings.lastQuery().keyword) }
    var method by remember { mutableStateOf(settings.lastQuery().method) }
    var host by remember { mutableStateOf(settings.lastQuery().host) }
    var statusFilter by remember { mutableStateOf(settings.lastQuery().status?.toString().orEmpty()) }
    var limit by remember { mutableStateOf(settings.lastQuery().limit.toString()) }
    var pendingHar by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<String?>(null) }

    fun showResult(ok: Boolean, text: String, code: String? = null) {
        message = if (ok) text else ""
        error = if (ok) null else "$text${code?.let { "（$it）" }.orEmpty()}"
    }

    suspend fun refresh() {
        busy = true
        val result = bridge.status()
        busy = false
        status = result.data
        if (result.ok) {
            showResult(true, result.message)
        } else {
            showResult(false, result.message, result.code)
        }
    }

    suspend fun loadRecords() {
        val parsedStatus = statusFilter.trim().toIntOrNull()
        val query = YuCaptureQuery(
            keyword = keyword,
            method = method,
            host = host,
            status = parsedStatus,
            limit = limit.trim().toIntOrNull() ?: 20
        )
        settings.saveLastQuery(query)
        busy = true
        val result = bridge.records(query)
        busy = false
        if (result.ok) {
            records = result.data.orEmpty()
            imported = null
            showResult(true, result.message)
        } else {
            showResult(false, result.message, result.code)
        }
    }

    suspend fun control(action: String) {
        busy = true
        val result = if (action == "start") bridge.startCapture() else bridge.stopCapture()
        busy = false
        showResult(result.ok, result.message, result.code)
        if (result.ok) refresh()
    }

    fun saveConfig() {
        val result = bridge.updateConfig(baseUrl, token, lanConfirmed)
        if (result.ok && result.data != null) {
            config = result.data
            baseUrl = result.data.baseUrl
            token = result.data.token
            lanConfirmed = result.data.lanConfirmed
            showResult(true, result.message)
        } else {
            showResult(false, result.message, result.code)
        }
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri: Uri? ->
        val content = pendingHar
        if (uri != null && content.isNotBlank()) {
            runCatching {
                context.contentResolver.openOutputStream(uri)?.use { output ->
                    output.write(content.toByteArray(Charsets.UTF_8))
                }
            }.onSuccess { showResult(true, "HAR 已保存到所选文件") }
                .onFailure { showResult(false, "保存 HAR 失败：${it.message}") }
        }
        pendingHar = ""
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                input.readBytes().toString(Charsets.UTF_8)
            }.orEmpty()
        }.onSuccess { text ->
            val name = uri.lastPathSegment?.substringAfter('/') ?: "imported.har"
            val result = bridge.importRecords(text, name)
            if (result.ok && result.data != null) {
                imported = result.data
                records = emptyList()
                showResult(true, result.message)
            } else {
                showResult(false, result.message, result.code)
            }
        }.onFailure { showResult(false, "读取文件失败：${it.message}") }
    }

    LaunchedEffect(Unit) {
        refresh()
        loadRecords()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.lg)
    ) {
        Text(
            text = "YuCapture 抓包桥接",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "AiCode 不内嵌抓包引擎或 YuCapture APK；这里只检测伴侣应用、连接其本机 MCP，并提供摘要、导出与外部 HAR/JSON 导入。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = Spacing.sm, bottom = Spacing.md)
        )

        if (busy) {
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                CircularProgressIndicator(modifier = Modifier.height(18.dp).padding(end = Spacing.sm), strokeWidth = 2.dp)
                Text("正在连接 YuCapture…", style = MaterialTheme.typography.bodySmall)
            }
        }

        error?.let {
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.md)) {
                Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(Spacing.md))
            }
        }
        message.takeIf { it.isNotBlank() }?.let {
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = Spacing.md)) {
                Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(Spacing.md))
            }
        }

        SettingsGroupHeader("伴侣应用")
        SettingsGroup {
            val installed = status?.installed ?: bridge.isInstalled()
            SettingsRow(
                title = if (installed) "YuCapture 已安装" else "未检测到 YuCapture",
                subtitle = status?.let {
                    if (!it.serviceReachable) "应用已安装，但 MCP/抓包服务未响应"
                    else "MCP 已连接 · ${if (it.capturing) "抓包中" else "未抓包"} · ${it.recordCount} 条记录"
                } ?: "安装状态检测中",
                trailing = {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                        if (installed) {
                            OutlinedButton(onClick = { bridge.openCompanion() }) { Text("打开") }
                        } else {
                            Button(onClick = { bridge.openInstallGuide() }) { Text("安装引导") }
                        }
                    }
                }
            )
            SettingsDivider()
            SettingsRow(
                title = "刷新状态",
                subtitle = "检测安装、MCP 连通性、抓包状态和记录数",
                onClick = { scope.launch { refresh() } }
            )
        }

        SettingsGroupHeader("MCP 连接")
        SettingsGroup {
            Column(modifier = Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                OutlinedTextField(
                    value = baseUrl,
                    onValueChange = { baseUrl = it },
                    label = { Text("MCP 地址") },
                    supportingText = { Text("默认 http://127.0.0.1:18765；局域网模式需显式开启并配置 token。") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it },
                    label = { Text("MCP Token（可选，但局域网写操作通常需要）") },
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically
                ) {
                    Switch(checked = lanConfirmed, onCheckedChange = { lanConfirmed = it })
                    Text(
                        "我确认使用非 loopback 地址，并了解该地址可能暴露抓包服务。",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(start = Spacing.sm)
                    )
                }
                Button(onClick = { saveConfig() }, modifier = Modifier.fillMaxWidth()) { Text("保存连接配置") }
            }
        }

        SettingsGroupHeader("抓包控制")
        SettingsGroup {
            SettingsRow(
                title = "启动抓包",
                subtitle = "可能需要在 YuCapture 中完成 VPN 授权；AI 调用同样必须经你确认。",
                onClick = { scope.launch { control("start") } },
                enabled = !busy
            )
            SettingsDivider()
            SettingsRow(
                title = "停止抓包",
                subtitle = "停止当前 YuCapture 抓包会话。",
                onClick = { scope.launch { control("stop") } },
                enabled = !busy
            )
        }

        SettingsGroupHeader("规则过滤与最近摘要")
        SettingsGroup {
            Column(modifier = Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Spacing.sm), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
                    FilterField(keyword, { keyword = it }, "关键词")
                    FilterField(method, { method = it }, "方法")
                    FilterField(host, { host = it }, "主机")
                    FilterField(statusFilter, { statusFilter = it.filter(Char::isDigit) }, "状态码")
                    FilterField(limit, { limit = it.filter(Char::isDigit) }, "条数")
                }
                Button(onClick = { scope.launch { loadRecords() } }, modifier = Modifier.fillMaxWidth()) {
                    Text("读取最近摘要")
                }
            }
        }

        val shown = imported?.records ?: records
        if (shown.isNotEmpty()) {
            SettingsGroupHeader(if (imported != null) "导入文件摘要（${imported?.sourceName}）" else "最近记录（脱敏摘要）")
            SettingsGroup {
                shown.take(50).forEachIndexed { index, record ->
                    if (index > 0) SettingsDivider()
                    RecordCard(
                        record = record,
                        onDetail = { detail = recordDetailText(record) }
                    )
                }
            }
        }

        SettingsGroupHeader("导出 / 导入兜底")
        SettingsGroup {
            SettingsRow(
                title = "导出 HAR",
                subtitle = "调用 YuCapture export_har 并保存为文件；最多 1000 条，实际限制以伴侣应用为准。",
                onClick = {
                    scope.launch {
                        busy = true
                        val result = bridge.exportHar(200)
                        busy = false
                        if (result.ok && !result.data.isNullOrBlank()) {
                            pendingHar = result.data
                            exportLauncher.launch("yucapture-records.har")
                        } else {
                            showResult(false, result.message, result.code)
                        }
                    }
                },
                enabled = !busy
            )
            SettingsDivider()
            SettingsRow(
                title = "导入外部 HAR/JSON",
                subtitle = "不连接实时抓包；仅解析用户主动选择的 HAR 1.2 或记录 JSON。",
                onClick = { importLauncher.launch(arrayOf("*/*")) },
                enabled = !busy
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = Spacing.md))
        Text(
            "边界：当前不包含 YuCapture 引擎、VPN 实现、证书安装或系统级 HTTPS 解密；未安装、未启动、MCP 不可达、未授权和协议错误均会显示为可操作状态。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }

    detail?.let { text ->
        AlertDialog(
            onDismissRequest = { detail = null },
            title = { Text("记录摘要详情") },
            text = { Text(text, style = MaterialTheme.typography.bodySmall) },
            confirmButton = { TextButton(onClick = { detail = null }) { Text("关闭") } }
        )
    }
}

@Composable
private fun FilterField(value: String, onChange: (String) -> Unit, label: String) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(0.45f)
    )
}

@Composable
private fun RecordCard(record: YuCaptureRecordSummary, onDetail: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(Spacing.md),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        Text(
            "${record.method} ${record.url}",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold
        )
        Text(
            "状态 ${record.status} ${record.state} · ${record.host} · ${record.durationMs}ms · ${record.app.ifBlank { record.appId }}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        if (record.note.isNotBlank()) {
            Text(record.note.take(240), style = MaterialTheme.typography.bodySmall)
        }
        TextButton(onClick = onDetail) { Text("查看摘要详情") }
    }
}

private fun recordDetailText(record: YuCaptureRecordSummary): String = buildString {
    append(record.note.ifBlank { "未提供备注" })
    append("\nid=").append(record.id)
    append(" · ").append(record.method).append(' ').append(record.url)
    append("\n状态=").append(record.status).append(' ').append(record.state)
    append("\n类型=").append(record.type).append(' ').append(record.contentType)
    append("\n耗时=").append(record.durationMs).append("ms")
    append("\n请求体=").append(record.reqBodyBytes).append("B，响应体=").append(record.respBodyBytes).append("B")
}
