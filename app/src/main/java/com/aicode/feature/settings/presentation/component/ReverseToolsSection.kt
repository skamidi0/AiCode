package com.aicode.feature.settings.presentation.component

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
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
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.settings.presentation.ReverseToolsViewModel
import kotlinx.coroutines.launch

/** 逆向分析工具链：radare2 + DexSQL 一键装进容器，AI 可调用（R2 / DexSql 工具）。 */
@Composable
fun ReverseToolsSection() {
    val installer: ReverseToolsInstaller = hiltViewModel<ReverseToolsViewModel>().installer
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var log by remember { mutableStateOf("") }
    var r2Ready by remember { mutableStateOf(installer.isR2Ready()) }
    var dexsqlReady by remember { mutableStateOf(installer.isDexSqlReady()) }
    var daeReady by remember { mutableStateOf(installer.isDaeReady()) }
    var ddcReady by remember { mutableStateOf(installer.isDdcReady()) }
    val containerReady = installer.isContainerReady()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)
    ) {
        Text("逆向分析", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
        Text(
            "radare2：反汇编 / 函数分析；DexSQL：用 SQL 查类、方法、字符串与调用关系。两者都跑在 Linux 容器里，" +
                "AI 通过 R2 / DexSql 两个工具直接调用。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        Text(
            "容器状态：" + if (containerReady) "已就绪" else "未就绪（先去「终端」完成容器初始化）",
            style = MaterialTheme.typography.bodyMedium,
            color = if (containerReady) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )

        HorizontalDivider()

        Text("radare2 ${ReverseToolsInstaller.R2_VERSION}", style = MaterialTheme.typography.titleMedium)
        Text(
            if (r2Ready) "已安装：${installer.r2Bin.absolutePath}" else "未安装（官方 android-aarch64 包，约 25MB）",
            style = MaterialTheme.typography.bodySmall
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Spacing.sm)) {
            Button(
                enabled = !busy && containerReady,
                onClick = {
                    scope.launch {
                        busy = true
                        r2Ready = installer.installR2 { log = it }
                        busy = false
                    }
                }
            ) { Text(if (r2Ready) "重装 radare2" else "安装 radare2") }
            OutlinedButton(
                enabled = r2Ready && !busy,
                onClick = {
                    scope.launch {
                        busy = true
                        val f = java.io.File(installer.workDir, "test.txt").apply {
                            parentFile?.mkdirs(); writeText("aicode r2 test")
                        }
                        log = installer.runR2(f, "izz~aicode", 60_000)
                        busy = false
                    }
                }
            ) { Text("自检") }
        }

        HorizontalDivider()

        Text("DexSQL ${ReverseToolsInstaller.DEXSQL_VERSION}", style = MaterialTheme.typography.titleMedium)
        Text(
            if (dexsqlReady) "已安装：${installer.dexsqlBin.absolutePath}"
            else "未安装（官方 linux-arm64 / glibc，约 19MB）",
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            "注意：DexSQL 是 glibc 二进制。容器必须是 Ubuntu / Debian；Alpine（musl）跑不了，会在自检时报 libc 错误。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error
        )
        Button(
            enabled = !busy && containerReady,
            onClick = {
                scope.launch {
                    busy = true
                    dexsqlReady = installer.installDexSql { log = it }
                    busy = false
                }
            }
        ) { Text(if (dexsqlReady) "重装 DexSQL" else "安装 DexSQL") }

        HorizontalDivider()

        Text("ddc ${ReverseToolsInstaller.DDC_VERSION}", style = MaterialTheme.typography.titleMedium)
        Text(
            if (ddcReady) "已安装：${installer.ddcBin.absolutePath}" else "未安装（musl 静态版，约 4MB，Alpine 也能跑）",
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            "DEX → Java 反编译，输出可用 javac 校验；适合脱壳后的业务 dex。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(
            enabled = !busy && containerReady,
            onClick = {
                scope.launch {
                    busy = true
                    ddcReady = installer.installDdc { log = it }
                    busy = false
                }
            }
        ) { Text(if (ddcReady) "重装 ddc" else "安装 ddc") }

        HorizontalDivider()

        Text("dae ${ReverseToolsInstaller.DAE_VERSION}", style = MaterialTheme.typography.titleMedium)
        Text(
            if (daeReady) "已安装：${installer.daeBin.absolutePath}" else "未安装（Linux arm64，约 16MB；需 Ubuntu/Debian 容器）",
            style = MaterialTheme.typography.bodySmall
        )
        Text(
            "Flutter 专用：分析 libapp.so（Dart AOT snapshot），导出符号给 IDA/r2/Frida，也能反编译成 Dart。" +
                "配合 eBPF 的 dumpso 先把 libapp.so 从内存抓出来。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Button(
            enabled = !busy && containerReady,
            onClick = {
                scope.launch {
                    busy = true
                    daeReady = installer.installDae { log = it }
                    busy = false
                }
            }
        ) { Text(if (daeReady) "重装 dae" else "安装 dae") }

        if (busy) {
            Text("安装中…（下载走 GitHub，慢的话挂代理）", style = MaterialTheme.typography.bodySmall)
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
}
