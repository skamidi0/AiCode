package com.aicode.feature.settings.presentation.component

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import com.aicode.core.ui.AdaptiveModalBottomSheet
import com.aicode.core.ui.AppSwitch
import com.aicode.core.ui.AppTextField
import com.aicode.core.ui.dialogTextFieldColors
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.aicode.R
import com.aicode.core.theme.Spacing
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.agent.overlay.AgentOverlayService
import com.aicode.feature.phonecontrol.data.OverlayPrefs
import com.aicode.feature.phonecontrol.data.PhoneControlSettings
import com.aicode.feature.phonecontrol.domain.VendorSettings
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayPrivilegeStatus
import com.aicode.feature.virtualdisplay.domain.VirtualDisplaySnapshot
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.AlertCircle
import compose.icons.feathericons.Bell
import compose.icons.feathericons.CheckCircle
import compose.icons.feathericons.Download
import compose.icons.feathericons.Eye
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Monitor
import compose.icons.feathericons.Moon
import compose.icons.feathericons.Power
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Smartphone
import compose.icons.feathericons.Sun
import compose.icons.feathericons.Terminal
import compose.icons.feathericons.Zap

/**
 * 「软件权限」二级页：集中展示并管理系统级权限。
 * - 安装未知应用：展示授权状态，未授权点击跳转系统设置开启。
 * - 访问存储空间：展示授权状态，未授权点击申请运行时权限；已被永久拒绝时同样引导去系统设置。
 * - 忽略电池优化 / 自启动管理：跳转系统设置。
 * - Shizuku：展示 adb shell 授权状态，未就绪时点击安装/启动/申请授权。
 * 页面恢复（含从系统设置页或 Shizuku 应用返回）时刷新各权限状态。
 */
@Composable
internal fun AppPermissionsSection(
    shizukuState: ShizukuState,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizuku: () -> Unit,
    onRefreshShizuku: () -> Unit
) {
    val context = LocalContext.current

    var apkInstallAllowed by remember { mutableStateOf(context.packageManager.canRequestPackageInstalls()) }
    var storageGranted by remember { mutableStateOf(checkStorageGranted(context)) }
    var batteryExempt by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }
    var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }

    var showStorageDeniedDialog by remember { mutableStateOf(false) }

    // 从系统权限设置页返回时刷新状态。
    LifecycleResumeEffect(Unit) {
        apkInstallAllowed = context.packageManager.canRequestPackageInstalls()
        storageGranted = checkStorageGranted(context)
        batteryExempt = isIgnoringBatteryOptimizations(context)
        overlayAllowed = Settings.canDrawOverlays(context)
        onRefreshShizuku()
        onPauseOrDispose { }
    }

    val storageLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { result ->
        storageGranted = checkStorageGranted(context)
        // 被拒且系统不再弹授权框（永久拒绝）→ 引导去系统设置手动开启。
        val permanentlyDenied = result.filterValues { !it }.keys.any {
            !shouldShowRationale(context, it)
        }
        if (!storageGranted && permanentlyDenied) showStorageDeniedDialog = true
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        SettingsGroupHeader(text = stringResource(R.string.settings_category_system_permissions))
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Download,
                title = stringResource(R.string.settings_permission_apk_install),
                subtitle = stringResource(R.string.settings_permission_apk_install_desc),
                onClick = {
                    if (!apkInstallAllowed) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        }
                    }
                },
                trailing = { PermissionStatusText(allowed = apkInstallAllowed) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Folder,
                title = stringResource(R.string.settings_permission_storage),
                subtitle = stringResource(R.string.settings_permission_storage_desc),
                onClick = {
                    if (!storageGranted) {
                        storageLauncher.launch(
                            arrayOf(
                                Manifest.permission.READ_EXTERNAL_STORAGE,
                                Manifest.permission.WRITE_EXTERNAL_STORAGE
                            )
                        )
                    }
                },
                trailing = { PermissionStatusText(allowed = storageGranted) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.settings_permission_battery),
                subtitle = stringResource(R.string.settings_permission_battery_desc),
                onClick = {
                    if (!batteryExempt) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        }
                    }
                },
                trailing = { PermissionStatusText(allowed = batteryExempt) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_permission_overlay),
                subtitle = stringResource(R.string.settings_permission_overlay_desc),
                onClick = {
                    if (!overlayAllowed) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        }
                    }
                },
                trailing = { PermissionStatusText(allowed = overlayAllowed) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Power,
                title = stringResource(R.string.settings_autostart_title),
                subtitle = stringResource(R.string.settings_autostart_subtitle),
                onClick = { OemAutoStartGuide.openAutoStartSettings(context) }
            )
            SettingsDivider()
            val shizukuAction: (() -> Unit)? = when (shizukuState) {
                ShizukuState.NOT_INSTALLED, ShizukuState.NOT_RUNNING -> onOpenShizuku
                ShizukuState.PERMISSION_DENIED -> onRequestShizukuPermission
                ShizukuState.READY -> null
            }
            SettingsRow(
                icon = FeatherIcons.Terminal,
                title = stringResource(R.string.settings_shizuku),
                subtitle = stringResource(shizukuState.hintRes()),
                onClick = shizukuAction,
                trailing = {
                    Text(
                        text = stringResource(shizukuState.statusRes()),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
        }
    }

    if (showStorageDeniedDialog) {
        PermissionDeniedDialog(
            title = stringResource(R.string.settings_permission_storage),
            message = stringResource(R.string.settings_permission_storage_denied_desc),
            onGoToSettings = { OemAutoStartGuide.openAppDetails(context) },
            onDismiss = { showStorageDeniedDialog = false }
        )
    }
}

/**
 * 「后台运行」二级页：保活、屏幕常亮、Agent 完成通知、实时通知四个开关。
 * 需要通知权限的开关（保活、提示音、实时通知）开启前先检测并申请通知权限（Android 13+），
 * 系统不再弹授权框时弹窗引导去系统设置手动开启。
 */
@Composable
internal fun BackgroundRunSection(
    keepaliveEnabled: Boolean,
    onToggleKeepalive: (Boolean) -> Unit,
    screenOnEnabled: Boolean,
    onToggleScreenOn: (Boolean) -> Unit,
    agentSoundEnabled: Boolean,
    onToggleAgentSound: (Boolean) -> Unit,
    liveNotificationEnabled: Boolean,
    onToggleLiveNotification: (Boolean) -> Unit,
    approvalNotificationEnabled: Boolean,
    onToggleApprovalNotification: (Boolean) -> Unit,
    phoneControlSettings: PhoneControlSettings,
    onTogglePhoneControlEnabled: (Boolean) -> Unit,
    onToggleOverlayEnabled: (Boolean) -> Unit,
    onToggleBackgroundOnly: (Boolean) -> Unit,
    onToggleConfirmSensitive: (Boolean) -> Unit,
    onOpacityChange: (Float) -> Unit,
    onBallSizeChange: (Int) -> Unit,
    onAddDenyPackage: (String) -> Unit,
    onRemoveDenyPackage: (String) -> Unit,
    onReleaseControl: () -> Unit,
    shizukuState: ShizukuState,
    accessibilityEnabled: Boolean,
    onRefreshPhoneControlPermissions: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizuku: () -> Unit,
    onGrantShizuku: () -> Unit,
    onGrantRoot: () -> Unit,
    virtualDisplayState: VirtualDisplaySnapshot,
    onReleaseVirtualDisplay: () -> Unit,
    onSetVirtualDisplayControlling: (Boolean) -> Unit,
    onEnsureVirtualDisplay: () -> Unit,
    onOpenVirtualDisplay: () -> Unit,
    virtualPrivilege: VirtualDisplayPrivilegeStatus.PrivilegeSummary,
) {
    val context = LocalContext.current
    var showNotificationDeniedDialog by remember { mutableStateOf(false) }
    // 通知权限申请成功后要打开的目标开关回调。
    var pendingNotificationToggle by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    var showNetworkGuide by remember { mutableStateOf(false) }
    var showDenyPackageDialog by remember { mutableStateOf(false) }
    var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }

    LifecycleResumeEffect(Unit) {
        overlayAllowed = Settings.canDrawOverlays(context)
        onRefreshPhoneControlPermissions()
        // 回到设置页时按悬浮球开关/权限恢复审批悬浮窗；禁用或权限被收回时由服务自身退出。
        if (phoneControlSettings.overlayEnabled && overlayAllowed) {
            AgentOverlayService.show(context)
        } else {
            AgentOverlayService.hide(context)
        }
        onPauseOrDispose { }
    }

    // targetSdk 28 在 Android 13+ 上申请通知权限系统不弹框、直接回调 denied，
    // 此时只能引导用户去系统设置手动开启。
    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val pending = pendingNotificationToggle
        pendingNotificationToggle = null
        if (granted) {
            pending?.invoke(true)
        } else {
            showNotificationDeniedDialog = true
        }
    }

    fun toggleWithNotificationPermission(onToggle: (Boolean) -> Unit, enabled: Boolean) {
        if (!enabled || notificationsGranted(context)) {
            onToggle(enabled)
            return
        }
        pendingNotificationToggle = onToggle
        notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    val controlReady = phoneControlSettings.enabled && accessibilityEnabled
    val standbyRunning = notificationsGranted(context)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
        // 操控状态面板：手机操控、无障碍、待机保护三组本地状态行。
        SettingsGroup {
            SettingsRow(
                icon = if (controlReady) FeatherIcons.CheckCircle else FeatherIcons.AlertCircle,
                title = "手机操控",
                trailing = {
                    Text(
                        if (controlReady) "就绪" else "尚未就绪",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = if (accessibilityEnabled) FeatherIcons.CheckCircle else FeatherIcons.AlertCircle,
                title = "无障碍",
                trailing = {
                    Text(
                        if (accessibilityEnabled) "已连接" else "未开启",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Moon,
                title = "待机保护",
                trailing = {
                    Text(
                        if (standbyRunning) "运行中" else "未运行",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            OutlinedButton(
                onClick = onReleaseControl,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
            ) {
                Text("释放操作")
            }
        }
        val virtualSubtitle = when {
            virtualDisplayState.active -> {
                virtualDisplayState.appName.ifBlank { virtualDisplayState.packageName }.ifBlank { "会话运行中" }
            }
            virtualDisplayState.unavailableReason != null -> virtualDisplayState.unavailableReason!!
            else -> listOfNotNull(
                if (virtualPrivilege.rootReady) "Root 就绪" else null,
                if (virtualPrivilege.shizukuReady) "Shizuku 就绪" else null,
                if (virtualPrivilege.lsposedModuleLoaded) "LSPosed 已加载" else null,
            ).joinToString("；").ifBlank { "等待 Root / Shizuku / LSPosed 特权通道" }
        }
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = "后台虚拟屏",
                onClick = onEnsureVirtualDisplay,
                subtitle = virtualSubtitle,
                trailing = {
                    Text(
                        if (virtualDisplayState.active) "运行中" else "未启动",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Eye,
                title = "预览接管",
                subtitle = if (virtualDisplayState.active) {
                    if (virtualDisplayState.userControlling) "手动接管中：AI 手势暂停" else "关闭手动接管，恢复 AI 操作"
                } else {
                    "虚拟屏会话启动后才可手动接管"
                },
                trailing = {
                    AppSwitch(
                        checked = virtualDisplayState.userControlling,
                        onCheckedChange = onSetVirtualDisplayControlling,
                        enabled = virtualDisplayState.active
                    )
                }
            )
            if (virtualDisplayState.active) {
                SettingsDivider()
                OutlinedButton(
                    onClick = onReleaseVirtualDisplay,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.md, vertical = Spacing.sm),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                ) {
                    Text("释放虚拟屏")
                }
            }
        }
        SettingsGroup {
            SettingsRow(
                icon = FeatherIcons.RefreshCw,
                title = stringResource(R.string.settings_keepalive_title),
                subtitle = stringResource(R.string.settings_keepalive_subtitle),
                trailing = {
                    AppSwitch(
                        checked = keepaliveEnabled,
                        onCheckedChange = { enabled ->
                            toggleWithNotificationPermission(onToggleKeepalive, enabled)
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Sun,
                title = stringResource(R.string.settings_screen_on_title),
                subtitle = stringResource(R.string.settings_screen_on_subtitle),
                trailing = {
                    AppSwitch(
                        checked = screenOnEnabled,
                        onCheckedChange = onToggleScreenOn
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Bell,
                title = stringResource(R.string.settings_agent_sound_title),
                subtitle = stringResource(R.string.settings_agent_sound_subtitle),
                trailing = {
                    AppSwitch(
                        checked = agentSoundEnabled,
                        onCheckedChange = { enabled ->
                            toggleWithNotificationPermission(onToggleAgentSound, enabled)
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Activity,
                title = stringResource(R.string.settings_live_notification_title),
                subtitle = stringResource(R.string.settings_live_notification_subtitle),
                trailing = {
                    AppSwitch(
                        checked = liveNotificationEnabled,
                        onCheckedChange = { enabled ->
                            toggleWithNotificationPermission(onToggleLiveNotification, enabled)
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = stringResource(R.string.settings_approval_notification_title),
                subtitle = stringResource(R.string.settings_approval_notification_subtitle),
                trailing = {
                    AppSwitch(
                        checked = approvalNotificationEnabled,
                        onCheckedChange = { enabled ->
                            toggleWithNotificationPermission(onToggleApprovalNotification, enabled)
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_overlay_enabled),
                subtitle = if (overlayAllowed) {
                    "审批/进度悬浮球；只显示状态，不授予点击、滑动、输入能力"
                } else {
                    "缺少悬浮窗权限：先开启“显示在其他应用上层”，再打开悬浮球开关"
                },
                onClick = {
                    if (!overlayAllowed) {
                        runCatching {
                            context.startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}")
                                )
                            )
                        }
                    }
                },
                trailing = {
                    AppSwitch(
                        checked = phoneControlSettings.overlayEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled && !overlayAllowed) {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    )
                                }
                            } else {
                                onToggleOverlayEnabled(enabled)
                            }
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_overlay_opacity),
                trailing = {
                    Slider(
                        modifier = Modifier.weight(0.85f),
                        value = phoneControlSettings.overlay.idleOpacity,
                        onValueChange = onOpacityChange,
                        valueRange = OverlayPrefs.MIN_OPACITY..OverlayPrefs.MAX_OPACITY
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Smartphone,
                title = "悬浮球大小",
                subtitle = "当前 ${phoneControlSettings.overlay.ballSizeDp} dp",
                trailing = {
                    Slider(
                        modifier = Modifier.weight(0.85f),
                        value = phoneControlSettings.overlay.ballSizeDp.toFloat(),
                        onValueChange = { onBallSizeChange(it.toInt()) },
                        valueRange = OverlayPrefs.MIN_BALL_SIZE_DP.toFloat()..OverlayPrefs.MAX_BALL_SIZE_DP.toFloat()
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Activity,
                title = "允许 AI 操作这台手机",
                subtitle = if (accessibilityEnabled) {
                    "无障碍服务已开启"
                } else {
                    "无障碍未开启；可进入系统设置，或用下方 Shizuku/Root 一键授权"
                },
                onClick = {
                    runCatching {
                        context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    }
                },
                trailing = {
                    AppSwitch(
                        checked = phoneControlSettings.enabled,
                        onCheckedChange = onTogglePhoneControlEnabled
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = "敏感操作前二次确认",
                subtitle = "涉及支付、账号等敏感动作前先请求确认",
                trailing = {
                    AppSwitch(
                        checked = phoneControlSettings.confirmSensitive,
                        onCheckedChange = onToggleConfirmSensitive
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Terminal,
                title = "Shizuku 一键授权",
                subtitle = when (shizukuState) {
                    ShizukuState.NOT_INSTALLED -> "未安装 Shizuku，点击前往安装"
                    ShizukuState.NOT_RUNNING -> "Shizuku 服务未运行，点击打开 Shizuku 启动"
                    ShizukuState.PERMISSION_DENIED -> "点击申请 Shizuku 授权"
                    ShizukuState.READY -> "已就绪：授权系统写入并开启无障碍服务"
                },
                onClick = {
                    when (shizukuState) {
                        ShizukuState.READY -> onGrantShizuku()
                        ShizukuState.PERMISSION_DENIED -> onRequestShizukuPermission()
                        else -> onOpenShizuku()
                    }
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Power,
                title = "Root 一键授权",
                subtitle = "需要设备已 root 并授予 su；授权系统写入并开启无障碍服务",
                onClick = onGrantRoot
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Bell,
                title = stringResource(R.string.settings_overlay_background_only),
                subtitle = "主应用前台时隐藏悬浮球；退到后台再显示，审批/进度链路不中断",
                trailing = {
                    AppSwitch(
                        checked = phoneControlSettings.backgroundOnly,
                        onCheckedChange = onToggleBackgroundOnly
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = "禁止应用规则",
                subtitle = "不碰应用：${phoneControlSettings.denyPackages.size} 个；支付/银行/券商默认禁止",
                onClick = { showDenyPackageDialog = true }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Power,
                title = "厂商省电策略与自启动",
                subtitle = "对齐参考实现：按厂商跳转省电策略/后台限制页，失败回退应用详情",
                onClick = { VendorSettings.openVendorBatterySettings(context) }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Zap,
                title = stringResource(R.string.settings_network_guide_title),
                subtitle = stringResource(R.string.settings_network_guide_subtitle),
                onClick = { showNetworkGuide = true }
            )
        }
    }

    if (showDenyPackageDialog) {
        PackageRuleDialog(
            title = "禁止应用规则",
            packages = phoneControlSettings.denyPackages,
            onAdd = onAddDenyPackage,
            onRemove = onRemoveDenyPackage,
            onDismiss = { showDenyPackageDialog = false }
        )
    }

    if (showNetworkGuide) {
        NetworkGuideSheet(onDismiss = { showNetworkGuide = false })
    }

    if (showNotificationDeniedDialog) {
        PermissionDeniedDialog(
            title = stringResource(R.string.settings_permission_notification_title),
            message = stringResource(R.string.settings_permission_notification_denied_desc),
            onGoToSettings = { OemAutoStartGuide.openAppDetails(context) },
            onDismiss = { showNotificationDeniedDialog = false }
        )
    }
}

/** Shizuku 状态对应的右侧状态文字。 */
@StringRes
private fun ShizukuState.statusRes(): Int = when (this) {
    ShizukuState.NOT_INSTALLED -> R.string.settings_shizuku_status_not_installed
    ShizukuState.NOT_RUNNING -> R.string.settings_shizuku_status_not_running
    ShizukuState.PERMISSION_DENIED -> R.string.settings_shizuku_status_denied
    ShizukuState.READY -> R.string.settings_shizuku_status_ready
}

/** Shizuku 状态对应的副标题（点击提示）。 */
@StringRes
private fun ShizukuState.hintRes(): Int = when (this) {
    ShizukuState.NOT_INSTALLED -> R.string.settings_shizuku_hint_not_installed
    ShizukuState.NOT_RUNNING -> R.string.settings_shizuku_hint_not_running
    ShizukuState.PERMISSION_DENIED -> R.string.settings_shizuku_hint_denied
    ShizukuState.READY -> R.string.settings_shizuku_hint_ready
}

@Composable
private fun PackageRuleDialog(
    title: String,
    packages: Set<String>,
    onAdd: (String) -> Unit,
    onRemove: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var packageName by remember { mutableStateOf("") }
    val validPackage = packageName.trim().matches(Regex("^[A-Za-z0-9_][A-Za-z0-9_.]*$"))
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                AppTextField(
                    value = packageName,
                    onValueChange = { packageName = it },
                    placeholder = "输入应用包名，如 com.example.app",
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = dialogTextFieldColors()
                )
                Spacer(modifier = Modifier.height(Spacing.sm))
                packages.sorted().forEach { pkg ->
                    androidx.compose.foundation.layout.Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = pkg,
                            modifier = Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall
                        )
                        TextButton(onClick = { onRemove(pkg) }) { Text("移除") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    onAdd(packageName.trim())
                    packageName = ""
                },
                enabled = validPackage
            ) { Text("添加") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        }
    )
}

/** 权限无法通过系统弹框授予时，提醒用户去系统设置手动开启。 */
@Composable
private fun PermissionDeniedDialog(
    title: String,
    message: String,
    onGoToSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onGoToSettings()
                }
            ) {
                Text(stringResource(R.string.common_go_to_settings))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        }
    )
}

/** Android 13+ 需通知权限；更低版本无需。 */
private fun notificationsGranted(context: android.content.Context): Boolean =
    Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

/** 系统是否还会为权限弹授权框（false 且未授予即永久拒绝）。 */
private fun shouldShowRationale(context: android.content.Context, permission: String): Boolean =
    (context as? android.app.Activity)?.shouldShowRequestPermissionRationale(permission) ?: false

/** 权限行右侧状态文字：已允许 / 未允许。 */
@Composable
private fun PermissionStatusText(allowed: Boolean) {
    Text(
        text = stringResource(
            if (allowed) R.string.settings_permission_granted else R.string.settings_permission_denied
        ),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

private fun checkStorageGranted(context: android.content.Context): Boolean =
    ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

private fun isIgnoringBatteryOptimizations(context: android.content.Context): Boolean {
    val pm = context.getSystemService(android.content.Context.POWER_SERVICE) as PowerManager
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

/** 「后台断网排查」指引：列出保活三件事与常见品牌的后台/省电设置路径。 */
@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun NetworkGuideSheet(onDismiss: () -> Unit) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.lg)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Text(
                text = stringResource(R.string.settings_network_guide_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = stringResource(R.string.settings_network_guide_intro),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            listOf(
                R.string.settings_network_guide_step_keepalive,
                R.string.settings_network_guide_step_lock,
                R.string.settings_network_guide_step_battery,
                R.string.settings_network_guide_brand_huawei,
                R.string.settings_network_guide_brand_xiaomi,
                R.string.settings_network_guide_brand_oppo,
                R.string.settings_network_guide_brand_vivo,
                R.string.settings_network_guide_brand_samsung,
                R.string.settings_network_guide_more
            ).forEach { res ->
                Text(
                    text = stringResource(res),
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        }
    }
}