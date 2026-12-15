package com.aicode.feature.phonecontrol.presentation

import com.aicode.R
import android.app.NotificationManager
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.phonecontrol.data.AppRule
import com.aicode.feature.phonecontrol.data.ConfirmMode
import com.aicode.feature.phonecontrol.data.OverlayPrefs
import com.aicode.feature.phonecontrol.data.PhoneControlSettings
import com.aicode.feature.phonecontrol.data.PhoneControlSettingsRepository
import com.aicode.feature.phonecontrol.data.PhoneUnlocks
import com.aicode.feature.phonecontrol.domain.A11yKeeper
import com.aicode.feature.phonecontrol.domain.PermissionGranter
import com.aicode.feature.phonecontrol.domain.PhoneAccessibilityService
import com.aicode.feature.phonecontrol.domain.PhoneControlStatus
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayBridgeOrchestrator
import com.aicode.feature.virtualdisplay.domain.VirtualDisplayPrivilegeStatus
import com.aicode.feature.virtualdisplay.domain.VirtualDisplaySessionController
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 手机控制页 UI 状态。 */
data class PhoneControlUiState(
    val settings: PhoneControlSettings = PhoneControlSettings(),
    val recentActions: List<String> = emptyList(),
    val shizukuState: ShizukuState = ShizukuState.NOT_INSTALLED,
    val accessibilityEnabled: Boolean = false,
    val notificationsEnabled: Boolean = false,
    val batteryExempt: Boolean = false,
    val readingScreen: Boolean = false,
    val screenText: String = "",
    val virtualDisplayActive: Boolean = false,
    val virtualDisplayPackage: String = "",
    val virtualDisplayAppName: String = "",
    val virtualDisplayUserControlling: Boolean = false,
    val virtualDisplayUnavailableReason: String? = null,
    val virtualDisplayTrustedFlagsPresent: Boolean = false,
    val virtualDisplayMissingFlags: String = "",
    val virtualDisplayRootReady: Boolean = false,
    val virtualDisplayShizukuReady: Boolean = false,
    val virtualDisplayLsposedLoaded: Boolean = false,
)

/** 「手机控制」设置页状态与操作。 */
@HiltViewModel
class PhoneControlViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val repository: PhoneControlSettingsRepository,
    private val shizukuManager: ShizukuManager,
    private val status: PhoneControlStatus,
    private val virtualDisplay: VirtualDisplaySessionController,
    private val privilegeStatus: VirtualDisplayPrivilegeStatus,
    private val virtualRouter: com.aicode.feature.virtualdisplay.domain.VirtualDisplayLaunchRouter,
    private val virtualOrchestrator: VirtualDisplayBridgeOrchestrator,
) : ViewModel() {

    private val permissionFlags = MutableStateFlow(
        PermissionSnapshot(accessibilityEnabled = A11yKeeper.isServiceEnabled(context))
    )

    private val reading = MutableStateFlow<Pair<Boolean, String>>(false to "")

    private val permissionSettings = combine(
        repository.settingsFlow,
        permissionFlags
    ) { settings, perms -> settings to perms }

    val uiState: StateFlow<PhoneControlUiState> = combine(
        repository.recentActionsFlow,
        reading,
        virtualDisplay.snapshot,
        privilegeStatus.summary,
        permissionSettings
    ) { actions, read, virtual, privilege, settingsAndPerms ->
        val settings = settingsAndPerms.first
        val perms = settingsAndPerms.second
        PhoneControlUiState(
            settings = settings,
            recentActions = actions,
            shizukuState = shizukuManager.state.value,
            accessibilityEnabled = perms.accessibilityEnabled,
            notificationsEnabled = perms.notificationsEnabled,
            batteryExempt = perms.batteryExempt,
            readingScreen = read.first,
            screenText = read.second,
            virtualDisplayActive = virtual.active,
            virtualDisplayPackage = virtual.packageName,
            virtualDisplayAppName = virtual.appName,
            virtualDisplayUserControlling = virtual.userControlling,
            virtualDisplayUnavailableReason = virtual.unavailableReason,
            virtualDisplayTrustedFlagsPresent = virtual.trustedFlagsPresent,
            virtualDisplayMissingFlags = virtual.missingDisplayFlags,
            virtualDisplayRootReady = privilege.rootReady,
            virtualDisplayShizukuReady = privilege.shizukuReady,
            virtualDisplayLsposedLoaded = privilege.lsposedModuleLoaded,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PhoneControlUiState())

    init {
        shizukuManager.refreshState()
        refreshPermissions()
        restoreAuthorization()
    }

    /** 启动后按记忆的授权方式恢复系统写入权限与无障碍服务；无记忆或服务已开启时不操作。 */
    private fun restoreAuthorization() = viewModelScope.launch {
        val method = repository.snapshot.grantMethod
        if (method.isBlank() || A11yKeeper.isServiceEnabled(context)) return@launch
        val granted = when (method) {
            PermissionGranter.METHOD_SHIZUKU -> PermissionGranter.grantViaShizuku(
                shizukuManager,
                context.packageName
            )
            PermissionGranter.METHOD_ROOT -> PermissionGranter.grantViaRoot(
                context,
                context.packageName
            )
            else -> Result.success(false)
        }.getOrDefault(false)
        if (granted) A11yKeeper.enable(context)
        refreshPermissions()
    }

    /** 刷新系统级权限状态（从系统设置返回后调用）。 */
    fun refreshPermissions() {
        permissionFlags.value = PermissionSnapshot(
            accessibilityEnabled = A11yKeeper.isServiceEnabled(context),
            notificationsEnabled = notificationsAllowed(),
            batteryExempt = isBatteryExempt()
        )
    }

    fun setEnabled(enabled: Boolean) = viewModelScope.launch {
        repository.setEnabled(enabled)
        log(if (enabled) context.getString(R.string.phone_control_enabled) else context.getString(R.string.phone_control_disabled))
    }

    fun setRule(packageName: String, rule: AppRule) = viewModelScope.launch {
        repository.setRule(packageName, rule)
        log(context.getString(R.string.phone_rule_applied, packageName, rule.name))
    }

    fun setConfirmMode(mode: ConfirmMode) = viewModelScope.launch {
        repository.setConfirmMode(mode)
        log(context.getString(R.string.phone_confirm_mode, mode.name))
    }

    fun setUnlocks(unlocks: PhoneUnlocks) = viewModelScope.launch {
        repository.setUnlocks(unlocks)
        log(context.getString(R.string.phone_unlock_detail, unlocks.systemPages, unlocks.secretFields, unlocks.ownApp))
    }

    fun setOverlayPrefs(overlay: OverlayPrefs) = viewModelScope.launch {
        repository.setOverlayPrefs(overlay)
    }

    fun openAccessibilitySettings() {
        // 跳转系统无障碍设置页。
        val intent = android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun requestNotificationPermission() {
        val intent = android.content.Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, context.packageName)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    /** 经 Shizuku/Sui 授予 WRITE_SECURE_SETTINGS 并开启无障碍服务。 */
    fun grantViaShizuku() = viewModelScope.launch {
        val granted = PermissionGranter.grantViaShizuku(shizukuManager, context.packageName).getOrDefault(false)
        if (granted) {
            repository.setGrantMethod(PermissionGranter.METHOD_SHIZUKU)
            A11yKeeper.enable(context)
            log(context.getString(R.string.phone_shizuku_enabled))
        } else {
            log(context.getString(R.string.phone_shizuku_failed))
        }
        refreshPermissions()
    }

    /** 经 Root 授予并开启无障碍服务。 */
    fun grantViaRoot() = viewModelScope.launch {
        val granted = PermissionGranter.grantViaRoot(context, context.packageName).getOrDefault(false)
        if (granted) {
            repository.setGrantMethod(PermissionGranter.METHOD_ROOT)
            A11yKeeper.enable(context)
            log(context.getString(R.string.phone_root_enabled))
        } else {
            log(context.getString(R.string.phone_root_failed))
        }
        refreshPermissions()
    }

    /** adb 授权命令（供复制/展示）。 */
    fun adbCommand(): String = PermissionGranter.adbCommand(context.packageName)

    /** 直接用 A11yKeeper 开启（需已授予 WRITE_SECURE_SETTINGS）。 */
    fun enableAccessibilityNow() = viewModelScope.launch {
        val ok = A11yKeeper.enable(context)
        log(if (ok) context.getString(R.string.phone_a11y_enabled) else context.getString(R.string.phone_a11y_failed))
        refreshPermissions()
    }

    /** 关闭无障碍服务，并撤销系统写入权限、清除授权方式记忆。 */
    fun disableAccessibility() = viewModelScope.launch {
        A11yKeeper.disable(context)
        val method = repository.snapshot.grantMethod
        when (method) {
            PermissionGranter.METHOD_SHIZUKU -> PermissionGranter.revokeViaShizuku(
                shizukuManager,
                context.packageName
            )
            PermissionGranter.METHOD_ROOT -> PermissionGranter.revokeViaRoot(
                context,
                context.packageName
            )
        }
        repository.setGrantMethod("")
        refreshPermissions()
    }

    /** 读一下当前屏幕（无障碍读屏）。 */
    fun readScreen() {
        val service = PhoneAccessibilityService.current()
        if (service == null) {
            reading.value = false to context.getString(R.string.phone_a11y_not_enabled)
            return
        }
        reading.value = true to ""
        status.begin(context.getString(R.string.phone_reading_screen))
        viewModelScope.launch {
            val text = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                service.readScreenText()
            }
            reading.value = false to text
            status.end()
            log(context.getString(R.string.phone_screen_read, text.length))
        }
    }


    /** 释放会话；真实 Display 资源由编排器回收。 */
    fun releaseVirtualDisplay() {
        virtualOrchestrator.release()
        virtualDisplay.release()
    }

    fun setVirtualDisplayControlling(controlling: Boolean) = virtualDisplay.setUserControlling(controlling)

    /**
     * 进入虚拟屏：先按 Root / Shizuku / LSPosed 判定授权通道，再把通道写入会话快照。
     * 受信任 Display 创建和应用启动仍需特权后端桥接；这里不把未授权会话标记为 active。
     */
    fun ensureVirtualDisplay() = viewModelScope.launch {
        val decision = virtualRouter.decideChannel()
        virtualDisplay.reportPrivilegeChannel(decision.channel)
        if (!decision.ready) {
            virtualDisplay.reportUnavailable(decision.detail)
            return@launch
        }
        if (decision.channel == "lsposed") {
            // LSPosed 仅在 system_server Hook 层放行任务查询与迁移；受信任 Display 仍需 Root/Shizuku 进程。
            virtualDisplay.reportUnavailable(null)
            return@launch
        }
        val outcome = withContext(Dispatchers.IO) {
            virtualOrchestrator.prepare(decision.channel)
        }
        if (outcome.ok) {
            virtualDisplay.reportUnavailable(null)
        } else {
            virtualDisplay.reportUnavailable(outcome.message)
        }
    }

    fun dismissScreenText() {
        reading.value = false to ""
    }

    /** 申请忽略电池优化（跳系统弹窗）。 */
    fun requestBatteryExempt() {
        com.aicode.feature.phonecontrol.domain.VendorSettings.requestBatteryExempt(context)
    }

    /** 跳厂商省电策略页。 */
    fun openVendorBatterySettings() {
        com.aicode.feature.phonecontrol.domain.VendorSettings.openVendorBatterySettings(context)
    }

    private fun notificationsAllowed(): Boolean {
        if (android.os.Build.VERSION.SDK_INT < 33) return true
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.areNotificationsEnabled()
    }

    private fun isBatteryExempt(): Boolean =
        com.aicode.feature.phonecontrol.domain.VendorSettings.isIgnoringBatteryOptimizations(context)

    private fun log(action: String) = viewModelScope.launch {
        repository.addRecentAction(action)
    }

    private data class PermissionSnapshot(
        val accessibilityEnabled: Boolean = false,
        val notificationsEnabled: Boolean = true,
        val batteryExempt: Boolean = false
    )
}
