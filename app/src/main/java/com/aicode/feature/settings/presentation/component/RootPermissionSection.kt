package com.aicode.feature.settings.presentation.component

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
import androidx.compose.material3.CircularProgressIndicator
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
import compose.icons.FeatherIcons
import compose.icons.feathericons.AlertCircle
import compose.icons.feathericons.CheckCircle
import compose.icons.feathericons.Lock
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.User
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.root.domain.RootDeviceStatus
import com.aicode.feature.root.domain.RootSettings

/**
 * 设置 → Root 权限。
 *
 * 结构对齐参考实现的四段：设备状态（可重新检测）/ 基本（总开关）/ 权限范围（两项细分）/
 * 风险提示。所有开关都即时落盘，Root 工具的可派发状态随之实时变化。
 */
@Composable
internal fun RootPermissionSection(
    settings: RootSettings,
    status: RootDeviceStatus?,
    detecting: Boolean,
    onDetect: () -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onSetAllowOtherAppData: (Boolean) -> Unit,
    onSetSkipConfirm: (Boolean) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        // ── 设备状态 ──
        SettingsGroup {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = if (status?.ready == true) FeatherIcons.CheckCircle else FeatherIcons.AlertCircle,
                    contentDescription = null,
                    tint = if (status?.ready == true) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.error,
                    modifier = Modifier.size(16.dp)
                )
                Spacer(Modifier.width(Spacing.md))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.root_device_status),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = when {
                            detecting -> stringResource(R.string.root_detecting)
                            status?.ready == true -> status.detail.ifBlank { stringResource(R.string.root_status_ready) }
                            status == null -> stringResource(R.string.root_status_unknown)
                            else -> status.detail.ifBlank { stringResource(R.string.root_status_not_ready) }
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (detecting) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    TextButton(onClick = onDetect) {
                        Text(stringResource(R.string.root_redetect))
                    }
                }
            }
        }

        // ── 基本 ──
        SettingsGroupHeader(text = stringResource(R.string.root_group_basic))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Terminal,
                title = stringResource(R.string.root_enable_title),
                subtitle = stringResource(R.string.root_enable_desc),
                onClick = null,
                trailing = {
                    AppSwitch(
                        checked = settings.enabled,
                        onCheckedChange = { onSetEnabled(it) },
                        enabled = !detecting
                    )
                }
            )
        }

        // ── 权限范围 ──
        SettingsGroupHeader(text = stringResource(R.string.root_group_scope))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Lock,
                title = stringResource(R.string.root_other_app_data_title),
                subtitle = stringResource(R.string.root_other_app_data_desc),
                onClick = null,
                trailing = {
                    AppSwitch(
                        checked = settings.allowOtherAppData,
                        onCheckedChange = { onSetAllowOtherAppData(it) },
                        enabled = settings.enabled
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.User,
                title = stringResource(R.string.root_skip_confirm_title),
                subtitle = stringResource(R.string.root_skip_confirm_desc),
                onClick = null,
                trailing = {
                    AppSwitch(
                        checked = settings.skipConfirm,
                        onCheckedChange = { onSetSkipConfirm(it) },
                        enabled = settings.enabled
                    )
                }
            )
        }

        // ── 风险提示 ──
        SettingsGroupHeader(text = stringResource(R.string.root_risk_title))
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.error.copy(alpha = 0.08f))
                .padding(horizontal = Spacing.lg, vertical = Spacing.md)
        ) {
            Text(
                text = stringResource(R.string.root_risk_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                fontWeight = FontWeight.Normal
            )
        }
    }
}
