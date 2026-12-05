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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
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
import com.aicode.feature.phonecontrol.data.PhoneControlSettings
import com.aicode.feature.phonecontrol.domain.VendorSettings
import compose.icons.FeatherIcons
import compose.icons.feathericons.Activity
import compose.icons.feathericons.Bell
import compose.icons.feathericons.Download
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Monitor
import compose.icons.feathericons.Power
import compose.icons.feathericons.RefreshCw
import compose.icons.feathericons.Shield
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
    onToggleOverlayEnabled: (Boolean) -> Unit,
    onTogglePhoneControlEnabled: (Boolean) -> Unit,
    onBallSizeChange: (Int) -> Unit,
    onOpacityChange: (Float) -> Unit,
    onToggleAutoCollapse: (Boolean) -> Unit,
    onToggleBackgroundOnly: (Boolean) -> Unit,
    onAddDenyPackage: (String) -> Unit,
    onRemoveDenyPackage: (String) -> Unit,
    onAddAllowPackage: (String) -> Unit,
    onRemoveAllowPackage: (String) -> Unit,
    shizukuState: ShizukuState,
    accessibilityEnabled: Boolean,
    onRefreshPhoneControlPermissions: () -> Unit,
    onRequestShizukuPermission: () -> Unit,
    onOpenShizuku: () -> Unit,
    onGrantShizuku: () -> Unit,
    onGrantRoot: () -> Unit
) {
    val context = LocalContext.current
    var showNotificationDeniedDialog by remember { mutableStateOf(false) }
    // 通知权限申请成功后要打开的目标开关回调。
    var pendingNotificationToggle by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    var showNetworkGuide by remember { mutableStateOf(false) }
    var showDenyPackageDialog by remember { mutableStateOf(false) }
    var showAllowPackageDialog by remember { mutableStateOf(false) }
    var overlayAllowed by remember { mutableStateOf(Settings.canDrawOverlays(context)) }

    LifecycleResumeEffect(Unit) {
        overlayAllowed = Settings.canDrawOverlays(context)
        onRefreshPhoneControlPermissions()
        if (phoneControlSettings.overlayEnabled && overlayAllowed) {
            AgentOverlayService.show(context)
        }
        onPauseOrDispose { }
    }

    fun openOverlaySettings() {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}")
                )
            )
        }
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

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg)
            .padding(bottom = Spacing.xl),
        verticalArrangement = Arrangement.spacedBy(Spacing.sm)
    ) {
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
                    stringResource(R.string.settings_phone_control_title)
                } else {
                    "缺少悬浮窗权限：先点击本行开启“显示在其他应用上层”，再打开悬浮窗开关"
                },
                onClick = { if (!overlayAllowed) openOverlaySettings() },
                trailing = {
                    AppSwitch(
                        checked = phoneControlSettings.overlayEnabled,
                        onCheckedChange = { enabled ->
                            if (enabled && !overlayAllowed) {
                                openOverlaySettings()
                            } else {
                                onToggleOverlayEnabled(enabled)
                            }
                        }
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Activity,
                title = stringResource(R.string.settings_phone_control_enabled),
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
                        checked = phoneControlSettings.phoneControlEnabled,
                        onCheckedChange = onTogglePhoneControlEnabled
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
                icon = FeatherIcons.Monitor,
                title = stringResource(R.string.settings_overlay_ball_size),
                trailing = {
                    Slider(
                        modifier = Modifier.weight(0.85f),
                        value = phoneControlSettings.ballSizeDp.toFloat(),
                        onValueChange = { onBallSizeChange(it.toInt()) },
                        valueRange = PhoneControlSettings.MIN_BALL_SIZE_DP.toFloat()..
                            PhoneControlSettings.MAX_BALL_SIZE_DP.toFloat()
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
                        value = phoneControlSettings.opacity,
                        onValueChange = onOpacityChange,
                        valueRange = PhoneControlSettings.MIN_OPACITY..
                            PhoneControlSettings.MAX_OPACITY
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Bell,
                title = stringResource(R.string.settings_overlay_auto_collapse),
                trailing = {
                    AppSwitch(
                        checked = phoneControlSettings.autoCollapse,
                        onCheckedChange = onToggleAutoCollapse
                    )
                }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Bell,
                title = stringResource(R.string.settings_overlay_background_only),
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
                subtitle = "自定义禁止包名：${phoneControlSettings.denyPackages.size} 个；支付/银行/券商默认禁止且不可覆盖",
                onClick = { showDenyPackageDialog = true }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Shield,
                title = "允许应用规则",
                subtitle = "自定义允许包名：${phoneControlSettings.allowPackages.size} 个；仅覆盖自定义禁止规则",
                onClick = { showAllowPackageDialog = true }
            )
            SettingsDivider()
            SettingsRow(
                icon = FeatherIcons.Power,
                title = "厂商省电策略与自启动",
                subtitle = "对齐 AiVerse：按厂商跳转省电策略/后台限制页，失败回退应用详情",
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
    if (showAllowPackageDialog) {
        PackageRuleDialog(
            title = "允许应用规则",
            packages = phoneControlSettings.allowPackages,
            onAdd = onAddAllowPackage,
            onRemove = onRemoveAllowPackage,
            onDismiss = { showAllowPackageDialog = false }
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