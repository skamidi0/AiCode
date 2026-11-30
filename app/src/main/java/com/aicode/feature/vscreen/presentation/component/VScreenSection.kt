package com.aicode.feature.vscreen.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.root.domain.RootDeviceStatus
import com.aicode.feature.vscreen.domain.VScreenChannel
import com.aicode.feature.settings.presentation.component.SettingsDivider
import com.aicode.feature.settings.presentation.component.SettingsGroup
import com.aicode.feature.settings.presentation.component.SettingsGroupHeader
import com.aicode.feature.settings.presentation.component.SettingsRow
import com.aicode.feature.vscreen.presentation.VScreenViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.CheckCircle
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.XCircle

/**
 * 设置 → 虚拟屏。
 *
 * 通道模型对齐参考开源项目：Shizuku 与 Root 二选一；本页只保存选择并探测现有通道状态，
 * 后台屏、帧镜像、输入注入和 AI 工具由后续虚拟屏模块逐步接入。
 */
@Composable
internal fun VScreenSection(
    state: VScreenViewModel.SettingsState,
    onEnabledChange: (Boolean) -> Unit,
    onChannelSelect: (VScreenChannel) -> Unit,
    onRefreshRoot: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizuku: () -> Unit
) {
    val enabled = state.settings.enabled
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.vscreen_group_basic))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Cpu,
                title = stringResource(R.string.vscreen_enable_title),
                subtitle = stringResource(R.string.vscreen_enable_desc),
                enabled = true,
                onClick = null,
                trailing = {
                    AppSwitch(
                        checked = enabled,
                        onCheckedChange = onEnabledChange
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.vscreen_group_channel))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Cpu,
                title = stringResource(R.string.vscreen_channel_shizuku),
                subtitle = shizukuStatusText(state.shizukuState),
                enabled = enabled,
                onClick = { onChannelSelect(VScreenChannel.SHIZUKU) },
                trailing = {
                    ChannelCheck(selected = state.settings.channel == VScreenChannel.SHIZUKU)
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Cpu,
                title = stringResource(R.string.vscreen_channel_root),
                subtitle = rootStatusText(state.rootStatus, state.rootDetecting),
                enabled = enabled,
                onClick = { onChannelSelect(VScreenChannel.ROOT) },
                trailing = {
                    ChannelCheck(selected = state.settings.channel == VScreenChannel.ROOT)
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.vscreen_group_permissions))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                .padding(horizontal = Spacing.lg, vertical = Spacing.md)
        ) {
            Text(
                text = stringResource(R.string.vscreen_permission_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.width(Spacing.md))
            if (state.settings.channel == VScreenChannel.SHIZUKU) {
                TextButton(onClick = onOpenShizuku) {
                    Text(stringResource(R.string.settings_shizuku))
                }
            } else {
                TextButton(onClick = onRefreshRoot) {
                    Text(stringResource(R.string.root_redetect))
                }
            }
        }

        if (state.settings.channel == VScreenChannel.SHIZUKU &&
            state.shizukuState == ShizukuState.PERMISSION_DENIED
        ) {
            TextButton(onClick = onRequestShizukuPermission) {
                Text(stringResource(R.string.vscreen_request_shizuku))
            }
        }
    }
}

@Composable
private fun ChannelCheck(selected: Boolean) {
    Icon(
        imageVector = if (selected) FeatherIcons.CheckCircle else FeatherIcons.XCircle,
        contentDescription = null,
        tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.size(18.dp)
    )
}

@Composable
private fun shizukuStatusText(state: ShizukuState): String = when (state) {
    ShizukuState.NOT_INSTALLED -> stringResource(R.string.settings_shizuku_status_not_installed)
    ShizukuState.NOT_RUNNING -> stringResource(R.string.settings_shizuku_status_not_running)
    ShizukuState.PERMISSION_DENIED -> stringResource(R.string.settings_shizuku_status_denied)
    ShizukuState.READY -> stringResource(R.string.settings_shizuku_status_ready)
}

@Composable
private fun rootStatusText(status: RootDeviceStatus?, detecting: Boolean): String {
    if (detecting) return stringResource(R.string.root_detecting)
    return when {
        status == null -> stringResource(R.string.root_status_unknown)
        status.ready -> status.detail.ifBlank { stringResource(R.string.root_status_ready) }
        else -> status.detail.ifBlank { stringResource(R.string.root_status_not_ready) }
    }
}
