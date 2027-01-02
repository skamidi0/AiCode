package com.aicode.feature.agent.presentation.component

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.feature.settings.presentation.component.SettingsDivider
import com.aicode.feature.settings.presentation.component.SettingsGroup
import com.aicode.feature.settings.presentation.component.SettingsGroupHeader
import com.aicode.feature.settings.presentation.component.SettingsRow
import com.aicode.feature.settings.presentation.component.SettingsSection
import compose.icons.FeatherIcons
import compose.icons.feathericons.Cpu
import compose.icons.feathericons.Globe
import compose.icons.feathericons.Lock
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.Package
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Zap

/**
 * 右侧（End）抽屉里的设置分区快捷列表。
 *
 * 抽屉只负责把点击映射到分区 key；功能页仍由设置页本体承载（见 [SettingsSection.fromKey]）。
 * 左侧会话 / 文件抽屉保持原样，本组件不参与左侧抽屉组合。
 */
@Composable
fun SettingsShortcutDrawer(
    onOpenSettingsSection: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.md)
            .padding(bottom = Spacing.xl)
    ) {
        // ── 运行环境 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_environment))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Package,
                title = stringResource(SettingsSection.Unpack.titleRes),
                subtitle = "取包 / 壳检测 / root 内存脱壳，AI 可调用",
                onClick = { onOpenSettingsSection("unpack") }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Cpu,
                title = stringResource(SettingsSection.Reverse.titleRes),
                subtitle = "radare2 / DexSQL，AI 可调用",
                onClick = { onOpenSettingsSection("reverse") }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Cpu,
                title = stringResource(SettingsSection.DexForge.titleRes),
                subtitle = "DEXFORGE 内存 DEX 脱壳，AI 可调用",
                onClick = { onOpenSettingsSection("dexforge") }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Cpu,
                title = stringResource(SettingsSection.LogHunter.titleRes),
                subtitle = "方法调用 Hook / 日志采集分析，AI 可调用",
                onClick = { onOpenSettingsSection("loghunter") }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Globe,
                title = stringResource(SettingsSection.YuCapture.titleRes),
                subtitle = "伴侣应用/MCP 桥接、抓包摘要与 HAR 导入",
                onClick = { onOpenSettingsSection("yucapture") }
            )
        }

        // ── 权限与后台 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_permissions))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Lock,
                title = stringResource(SettingsSection.Permissions.titleRes),
                onClick = { onOpenSettingsSection("permissions") }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = stringResource(SettingsSection.AppPermissions.titleRes),
                onClick = { onOpenSettingsSection("app_permissions") }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.RefreshCw,
                title = stringResource(SettingsSection.BackgroundRun.titleRes),
                onClick = { onOpenSettingsSection("background_run") }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(SettingsSection.PhoneControl.titleRes),
                onClick = { onOpenSettingsSection("phone_control") }
            )
        }

        // ── 数据与诊断 ──
        SettingsGroupHeader(text = stringResource(R.string.settings_category_data))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.MessageSquare,
                title = stringResource(SettingsSection.SessionManagement.titleRes),
                onClick = { onOpenSettingsSection("session_management") }
            )
        }
    }
}
