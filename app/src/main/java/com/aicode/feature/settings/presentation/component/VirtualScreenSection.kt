package com.aicode.feature.settings.presentation.component

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.virtualscreen.presentation.VirtualScreenViewModel
import compose.icons.FeatherIcons
import compose.icons.feathericons.Zap

/** 设置 → 虚拟屏：AI 后台操作悬浮窗与通道开关。 */
@Composable
internal fun VirtualScreenSection(viewModel: VirtualScreenViewModel) {
    val context = LocalContext.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val shizukuState by viewModel.shizukuState.collectAsStateWithLifecycle()
    val rootReady by viewModel.rootReady.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.virtual_screen_group_basic))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.virtual_screen_enable_title),
                subtitle = stringResource(R.string.virtual_screen_enable_desc),
                onClick = null,
                trailing = {
                    AppSwitch(checked = settings.enabled, onCheckedChange = viewModel::setEnabled)
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.virtual_screen_shizuku_channel_title),
                subtitle = shizukuStateHint(shizukuState),
                onClick = null,
                trailing = {
                    AppSwitch(
                        checked = settings.shizukuChannel,
                        onCheckedChange = viewModel::setShizukuChannel,
                        enabled = settings.enabled
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.virtual_screen_root_channel_title),
                subtitle = if (rootReady) stringResource(R.string.virtual_screen_root_ready) else stringResource(R.string.virtual_screen_root_not_ready),
                onClick = null,
                trailing = {
                    AppSwitch(
                        checked = settings.rootChannel,
                        onCheckedChange = viewModel::setRootChannel,
                        enabled = settings.enabled
                    )
                }
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.virtual_screen_group_size))
        SettingsGroup {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                listOf(360 to 640, 400 to 720, 480 to 800).forEach { (width, height) ->
                    Button(onClick = { viewModel.setSize(width, height) }) {
                        Text("$width×$height")
                    }
                }
            }
            SettingsRow(
                icon = null,
                title = stringResource(R.string.virtual_screen_current_size_title),
                subtitle = "${settings.widthDp} × ${settings.heightDp} dp",
                onClick = null
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.virtual_screen_group_status))
        SettingsGroup {
            SettingsRow(
                icon = null,
                title = stringResource(R.string.virtual_screen_display_id_title),
                subtitle = if (settings.displayId >= 0) settings.displayId.toString() else stringResource(R.string.virtual_screen_not_created),
                onClick = null
            )
            SettingsDivider()
            SettingsRow(
                icon = null,
                title = stringResource(R.string.virtual_screen_last_action_title),
                subtitle = settings.lastAction.ifBlank { stringResource(R.string.virtual_screen_waiting) },
                onClick = null
            )
            if (settings.lastDetail.isNotBlank()) {
                SettingsDivider()
                SettingsRow(
                    icon = null,
                    title = stringResource(R.string.virtual_screen_last_detail_title),
                    subtitle = settings.lastDetail,
                    onClick = null
                )
            }
        }

        SettingsGroup {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Spacing.lg, vertical = Spacing.md),
                horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
            ) {
                Button(onClick = viewModel::showOverlay, enabled = settings.enabled) {
                    Text(stringResource(R.string.virtual_screen_show_overlay))
                }
                Button(onClick = viewModel::hideOverlay, enabled = settings.enabled) {
                    Text(stringResource(R.string.virtual_screen_hide_overlay))
                }
                Button(onClick = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.fromParts("package", context.packageName, null)
                    )
                    context.startActivity(intent)
                }) {
                    Text(stringResource(R.string.virtual_screen_overlay_permission))
                }
            }
        }

        Text(
            text = stringResource(R.string.virtual_screen_isolation_note),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = Spacing.sm)
        )
    }
}

private fun shizukuStateHint(state: ShizukuState): String = when (state) {
    ShizukuState.READY -> "Shizuku ready"
    ShizukuState.NOT_INSTALLED -> "Shizuku not installed"
    ShizukuState.NOT_RUNNING -> "Shizuku not running"
    ShizukuState.PERMISSION_DENIED -> "Shizuku permission denied"
}
