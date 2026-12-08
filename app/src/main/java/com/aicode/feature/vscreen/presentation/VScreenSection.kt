package com.aicode.feature.vscreen.presentation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.core.ui.AppSwitch
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.settings.presentation.RootViewModel
import com.aicode.feature.settings.presentation.ShizukuViewModel
import com.aicode.feature.settings.presentation.component.SettingsDivider
import com.aicode.feature.settings.presentation.component.SettingsGroup
import com.aicode.feature.settings.presentation.component.SettingsGroupHeader
import com.aicode.feature.settings.presentation.component.SettingsRow
import com.aicode.feature.vscreen.domain.VScreenBackendPreference
import com.aicode.feature.vscreen.domain.VScreenOverlayAppearance
import compose.icons.FeatherIcons
import compose.icons.feathericons.Monitor

@Composable
fun VScreenSection(
    viewModel: VScreenViewModel = hiltViewModel(),
    shizukuViewModel: ShizukuViewModel = hiltViewModel(),
    rootViewModel: RootViewModel = hiltViewModel()
) {
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val shizukuState by shizukuViewModel.state.collectAsStateWithLifecycle()
    val rootStatus by rootViewModel.status.collectAsStateWithLifecycle()
    val rootDetecting by rootViewModel.detecting.collectAsStateWithLifecycle()
    val shizukuAction: (() -> Unit)? = when (shizukuState) {
        ShizukuState.READY -> null
        ShizukuState.PERMISSION_DENIED -> shizukuViewModel::requestPermission
        ShizukuState.NOT_INSTALLED, ShizukuState.NOT_RUNNING -> shizukuViewModel::openShizukuApp
    }
    val rootReady = rootStatus?.ready == true

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(Spacing.lg)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.settings_virtual_screen))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_virtual_screen_enabled),
                subtitle = stringResource(R.string.settings_virtual_screen_desc),
                trailing = {
                    AppSwitch(
                        checked = settings.enabled,
                        onCheckedChange = viewModel::setEnabled
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_virtual_screen_backend),
                subtitle = backendSubtitle(settings.backend),
                onClick = {
                    val next = when (settings.backend) {
                        VScreenBackendPreference.AUTO -> VScreenBackendPreference.SHIZUKU
                        VScreenBackendPreference.SHIZUKU -> VScreenBackendPreference.ROOT
                        VScreenBackendPreference.ROOT -> VScreenBackendPreference.AUTO
                    }
                    viewModel.setBackend(next)
                },
                trailing = {
                    Text(
                        text = backendLabel(settings.backend),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_shizuku),
                subtitle = shizukuHint(shizukuState),
                onClick = shizukuAction,
                trailing = {
                    Text(
                        text = stringResource(shizukuStatusRes(shizukuState)),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_root_permission),
                subtitle = rootSubtitle(rootReady, rootDetecting),
                onClick = { rootViewModel.detect(force = true) },
                trailing = {
                    Text(
                        text = stringResource(if (rootReady) R.string.root_status_ready else R.string.root_status_not_ready),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_virtual_screen_package_approval),
                subtitle = stringResource(R.string.settings_virtual_screen_package_approval_desc)
            )
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_virtual_screen_preview))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_virtual_screen_auto_collapse),
                subtitle = stringResource(R.string.settings_virtual_screen_auto_collapse_desc),
                trailing = {
                    AppSwitch(
                        checked = settings.overlay.autoCollapse,
                        onCheckedChange = { checked ->
                            viewModel.updateOverlay(settings.overlay.copy(autoCollapse = checked))
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_virtual_screen_background_only),
                subtitle = stringResource(R.string.settings_virtual_screen_background_only_desc),
                trailing = {
                    AppSwitch(
                        checked = settings.overlay.backgroundOnly,
                        onCheckedChange = { checked ->
                            viewModel.updateOverlay(settings.overlay.copy(backgroundOnly = checked))
                        }
                    )
                }
            )
            SettingsDivider()
            Column(Modifier.padding(horizontal = Spacing.lg, vertical = Spacing.sm)) {
                Text(
                    text = stringResource(R.string.settings_virtual_screen_opacity),
                    style = MaterialTheme.typography.bodyLarge
                )
                Slider(
                    value = settings.overlay.opacity,
                    onValueChange = { value ->
                        val appearance = settings.overlay.copy(
                            opacity = value.coerceIn(
                                VScreenOverlayAppearance.MIN_OPACITY,
                                VScreenOverlayAppearance.MAX_OPACITY
                            )
                        )
                        viewModel.updateOverlay(appearance)
                    },
                    valueRange = VScreenOverlayAppearance.MIN_OPACITY..VScreenOverlayAppearance.MAX_OPACITY
                )
                Text(
                    text = stringResource(R.string.settings_virtual_screen_width),
                    style = MaterialTheme.typography.bodyLarge
                )
                Slider(
                    value = settings.overlay.widthDp.toFloat(),
                    onValueChange = { value ->
                        val appearance = settings.overlay.copy(
                            widthDp = value.toInt().coerceIn(
                                VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP,
                                VScreenOverlayAppearance.MAX_PREVIEW_WIDTH_DP
                            )
                        )
                        viewModel.updateOverlay(appearance)
                    },
                    valueRange = VScreenOverlayAppearance.MIN_PREVIEW_WIDTH_DP.toFloat()..
                        VScreenOverlayAppearance.MAX_PREVIEW_WIDTH_DP.toFloat()
                )
                Text(
                    text = stringResource(R.string.settings_virtual_screen_height),
                    style = MaterialTheme.typography.bodyLarge
                )
                Slider(
                    value = settings.overlay.heightDp.toFloat(),
                    onValueChange = { value ->
                        val appearance = settings.overlay.copy(
                            heightDp = value.toInt().coerceIn(
                                VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP,
                                VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP
                            )
                        )
                        viewModel.updateOverlay(appearance)
                    },
                    valueRange = VScreenOverlayAppearance.MIN_PREVIEW_HEIGHT_DP.toFloat()..
                        VScreenOverlayAppearance.MAX_PREVIEW_HEIGHT_DP.toFloat()
                )
            }
        }

        SettingsGroupHeader(text = stringResource(R.string.settings_virtual_screen_app_scope))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_virtual_screen_allow_apps),
                subtitle = stringResource(
                    R.string.settings_virtual_screen_package_count,
                    settings.allowPackages.size
                )
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_virtual_screen_deny_apps),
                subtitle = stringResource(
                    R.string.settings_virtual_screen_package_count,
                    settings.denyPackages.size
                )
            )
        }
    }
}

@Composable
private fun backendLabel(backend: VScreenBackendPreference): String = when (backend) {
    VScreenBackendPreference.AUTO -> stringResource(R.string.settings_virtual_screen_backend_auto)
    VScreenBackendPreference.SHIZUKU -> stringResource(R.string.settings_shizuku)
    VScreenBackendPreference.ROOT -> stringResource(R.string.settings_root_permission)
}

@Composable
private fun backendSubtitle(backend: VScreenBackendPreference): String = when (backend) {
    VScreenBackendPreference.AUTO -> stringResource(R.string.settings_virtual_screen_backend_auto_desc)
    VScreenBackendPreference.SHIZUKU -> stringResource(R.string.settings_virtual_screen_backend_shizuku_desc)
    VScreenBackendPreference.ROOT -> stringResource(R.string.settings_virtual_screen_backend_root_desc)
}

private fun shizukuStatusRes(state: ShizukuState): Int = when (state) {
    ShizukuState.NOT_INSTALLED -> R.string.settings_shizuku_status_not_installed
    ShizukuState.NOT_RUNNING -> R.string.settings_shizuku_status_not_running
    ShizukuState.PERMISSION_DENIED -> R.string.settings_shizuku_status_denied
    ShizukuState.READY -> R.string.settings_shizuku_status_ready
}

@Composable
private fun shizukuHint(state: ShizukuState): String = when (state) {
    ShizukuState.NOT_INSTALLED -> stringResource(R.string.settings_shizuku_hint_not_installed)
    ShizukuState.NOT_RUNNING -> stringResource(R.string.settings_shizuku_hint_not_running)
    ShizukuState.PERMISSION_DENIED -> stringResource(R.string.settings_shizuku_hint_denied)
    ShizukuState.READY -> stringResource(R.string.settings_shizuku_hint_ready)
}

@Composable
private fun rootSubtitle(ready: Boolean, detecting: Boolean): String = when {
    detecting -> stringResource(R.string.root_detecting)
    ready -> stringResource(R.string.root_status_ready)
    else -> stringResource(R.string.root_status_not_ready)
}
