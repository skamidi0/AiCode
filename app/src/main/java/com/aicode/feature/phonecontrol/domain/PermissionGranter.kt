package com.aicode.feature.phonecontrol.domain

import android.content.Context
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.root.domain.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 通过 Shizuku/Sui 或 Root 授予手机控制所需的系统级权限。
 *
 * - WRITE_SECURE_SETTINGS：允许把无障碍服务写回系统 enabled_accessibility_services。
 * - SYSTEM_ALERT_WINDOW appops：允许悬浮窗直接显示，不必逐台手点系统悬浮窗页。
 */
object PermissionGranter {
    private const val TAG = "PermissionGranter"
    private const val COMMAND_TIMEOUT_MS = 30_000L

    fun secureSettingsCommand(packageName: String): String =
        "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"

    fun overlayAppOpsCommand(packageName: String): String =
        "appops set $packageName SYSTEM_ALERT_WINDOW allow"

    fun grantCommand(packageName: String): String =
        "${secureSettingsCommand(packageName)}; ${overlayAppOpsCommand(packageName)}"

    /**
     * 把主屏手机控制服务与副屏虚拟屏服务同时写入系统无障碍服务列表。
     *
     * 命令型特权通道（Shizuku / Root）只能执行 shell 命令，不能直接调用 `Settings.Secure.putString`；
     * 这里用 `settings put secure` 合并两个服务 token，避免只授权主屏服务后副屏 `read_nodes` 仍报未连接。
     */
    fun accessibilityServicesCommand(packageName: String): String {
        val phoneService = A11yKeeper.serviceIdForPackage(packageName)
        val vscreenService = com.aicode.feature.vscreen.backend.VScreenAccessibilityService.serviceId(packageName)
        val serviceList = "$phoneService:$vscreenService"
        return "settings put secure accessibility_enabled 1; settings put secure enabled_accessibility_services $serviceList"
    }

    /** Shizuku/Sui 以 adb shell 身份执行授权命令；成功后同时启用主屏与副屏无障碍服务。 */
    suspend fun grantViaShizuku(
        shizukuManager: ShizukuManager,
        packageName: String
    ): Result<Boolean> = runCatching {
        val grant = shizukuManager.runCommand(grantCommand(packageName), COMMAND_TIMEOUT_MS)
        if (grant.exitCode != 0) {
            FileLogger.w(TAG, "Shizuku 授权命令退出码 ${grant.exitCode}: ${grant.output.take(300)}")
            return@runCatching false
        }
        val a11y = shizukuManager.runCommand(accessibilityServicesCommand(packageName), COMMAND_TIMEOUT_MS)
        if (a11y.exitCode != 0) {
            FileLogger.w(TAG, "Shizuku 无障碍写入退出码 ${a11y.exitCode}: ${a11y.output.take(300)}")
        }
        a11y.exitCode == 0
    }

    /** Root 以 uid 0 执行授权命令；成功后同时启用主屏与副屏无障碍服务。 */
    suspend fun grantViaRoot(context: Context, packageName: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatching {
                val status = RootShell.detect(force = true)
                if (!status.ready) return@runCatching false
                val grant = RootShell.run(grantCommand(packageName), COMMAND_TIMEOUT_MS)
                if (grant.exitCode != 0) {
                    FileLogger.w(TAG, "Root 授权命令退出码 ${grant.exitCode}: ${grant.output.take(300)}")
                    return@runCatching false
                }
                val a11y = RootShell.run(accessibilityServicesCommand(packageName), COMMAND_TIMEOUT_MS)
                if (a11y.exitCode != 0) {
                    FileLogger.w(TAG, "Root 无障碍写入退出码 ${a11y.exitCode}: ${a11y.output.take(300)}")
                }
                a11y.exitCode == 0
            }
        }
}
