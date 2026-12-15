package com.aicode.feature.virtualdisplay.presentation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.aicode.core.theme.Spacing
import com.aicode.core.theme.semanticColors
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayPrivilegeStatus
import com.aicode.feature.virtualdisplay.domain.VirtualDisplaySnapshot

/**
 * 独立虚拟屏页面骨架。
 *
 * 第一版只订阅会话快照、展示占位预览、接管开关和释放按钮；不创建系统 Display，也不启动应用到目标 Display。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VirtualDisplayScreen(
    snapshot: VirtualDisplaySnapshot,
    privilege: VirtualDisplayPrivilegeStatus.PrivilegeSummary,
    onEnsure: () -> Unit,
    onRelease: () -> Unit,
    onSetControlling: (Boolean) -> Unit,
    onNavigateBack: () -> Unit,
) {
    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("虚拟屏") },
                navigationIcon = {
                    OutlinedButton(onClick = onNavigateBack) { Text("返回") }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(innerPadding)
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md)
        ) {
            MasterSwitch(
                snapshot = snapshot,
                privilege = privilege,
                onEnsure = onEnsure,
                onRelease = onRelease,
            )

            PreviewCanvas(snapshot = snapshot)

            StatusRow(
                label = "会话",
                value = if (snapshot.active) "运行中" else "未启动"
            )
            StatusRow(
                label = "Display",
                value = if (snapshot.active) "displayId=${snapshot.displayId}" else "等待后端接入"
            )
            StatusRow(
                label = "后端绑定",
                value = when {
                    !snapshot.active -> "未启动"
                    snapshot.backendBound -> "真实 Display 已绑定（仍需 Root/系统能力才可能受信任）"
                    else -> "仅会话骨架，未绑定系统 Display"
                }
            )
            StatusRow(
                label = "Root 后端",
                value = if (privilege.rootReady) "uid 0 可用" else privilege.rootDetail.ifBlank { "未获得 Root" }
            )
            StatusRow(
                label = "Shizuku 后端",
                value = if (privilege.shizukuReady) "shell uid 2000 可用" else "未就绪：${privilege.shizukuDetail}"
            )
            StatusRow(
                label = "LSPosed 模块",
                value = if (privilege.lsposedModuleLoaded) "已加载" else "未加载或未启用"
            )
            StatusRow(
                label = "受信任标志",
                value = when {
                    !snapshot.active -> "未启动"
                    snapshot.trustedFlagsPresent -> "TRUSTED / OWN_FOCUS / STEAL_TOP_FOCUS_DISABLED 齐全"
                    snapshot.missingDisplayFlags.isNotBlank() -> "缺失 ${snapshot.missingDisplayFlags}"
                    else -> "尚未检查运行时标志"
                }
            )
            StatusRow(
                label = "授权通道",
                value = snapshot.privilegeChannel.ifBlank { "未检测" }
            )
            StatusRow(
                label = "应用",
                value = snapshot.appName.ifBlank { snapshot.packageName }.ifBlank { "未绑定" }
            )
            StatusRow(
                label = "预览尺寸",
                value = "${snapshot.width} × ${snapshot.height}"
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "手动接管",
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = when {
                            !snapshot.active -> "虚拟屏会话启动后才可手动接管"
                            snapshot.userControlling -> "AI 手势暂停，等待用户操作"
                            else -> "关闭接管后恢复 AI 操作"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.semanticColors.subtleText
                    )
                }
                AppSwitch(
                    checked = snapshot.userControlling,
                    onCheckedChange = onSetControlling,
                    enabled = snapshot.active
                )
            }

            snapshot.unavailableReason?.takeIf { it.isNotBlank() && !snapshot.active }?.let { reason ->
                Text(
                    text = reason,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            OutlinedButton(
                onClick = onEnsure,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
            ) {
                Text("检测特权通道并准备虚拟屏")
            }

            if (snapshot.active) {
                OutlinedButton(
                    onClick = onRelease,
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                ) {
                    Text("释放虚拟屏")
                }
            } else {
                Text(
                    text = "当前为页面骨架：真实 Display 创建、应用跨屏启动和节点查询按后端能力后续接入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.semanticColors.subtleText,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun PreviewCanvas(snapshot: VirtualDisplaySnapshot) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(snapshot.aspectRatio)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            modifier = Modifier.padding(Spacing.lg)
        ) {
            val frame = snapshot.frame
            if (frame != null) {
                Text(
                    text = "预览帧 #${snapshot.frameSequence}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            } else {
                Text(
                    text = "预览占位",
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = when {
                        !snapshot.active && snapshot.unavailableReason != null -> snapshot.unavailableReason!!
                        !snapshot.active -> "仅接受 Root、Shizuku、LSPosed 特权通道；普通应用通道已禁用"
                        snapshot.backendBound -> "会话已绑定特权 Display，等待帧流与跨屏手势接入"
                        else -> "会话已绑定，等待特权后端帧流接入"
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.semanticColors.subtleText,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

@Composable
private fun MasterSwitch(
    snapshot: VirtualDisplaySnapshot,
    privilege: VirtualDisplayPrivilegeStatus.PrivilegeSummary,
    onEnsure: () -> Unit,
    onRelease: () -> Unit,
) {
    val statusLine = listOf(
        if (privilege.rootReady) "Root 就绪" else "Root 未授权",
        if (privilege.shizukuReady) "Shizuku 就绪" else "Shizuku 未就绪",
        if (privilege.lsposedModuleLoaded) "LSPosed 已加载" else "LSPosed 未加载",
    ).joinToString("；")

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "虚拟屏总开关",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = statusLine,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.semanticColors.subtleText
            )
            if (snapshot.active) {
                Text(
                    text = "displayId=${snapshot.displayId}｜后端${if (snapshot.backendBound) "已绑定" else "未绑定"}",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.semanticColors.subtleText
                )
            }
        }
        AppSwitch(
            checked = snapshot.active,
            onCheckedChange = { enabled -> if (enabled) onEnsure() else onRelease() }
        )
    }
}

@Composable
private fun StatusRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.semanticColors.subtleText
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.widthIn(max = 220.dp)
        )
    }
}
