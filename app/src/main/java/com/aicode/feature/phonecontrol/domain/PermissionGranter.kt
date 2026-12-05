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

    /** Shizuku/Sui 以 adb shell 身份执行授权命令。 */
    suspend fun grantViaShizuku(
        shizukuManager: ShizukuManager,
        packageName: String
    ): Result<Boolean> = runCatching {
        val result = shizukuManager.runCommand(grantCommand(packageName), COMMAND_TIMEOUT_MS)
        if (result.exitCode != 0) {
            FileLogger.w(TAG, "Shizuku 授权命令退出码 ${result.exitCode}: ${result.output.take(300)}")
        }
        result.exitCode == 0
    }

    /** Root 以 uid 0 执行授权命令。 */
    suspend fun grantViaRoot(context: Context, packageName: String): Result<Boolean> =
        withContext(Dispatchers.IO) {
            runCatching {
                val status = RootShell.detect(force = true)
                if (!status.ready) return@runCatching false
                val result = RootShell.run(grantCommand(packageName), COMMAND_TIMEOUT_MS)
                if (result.exitCode != 0) {
                    FileLogger.w(TAG, "Root 授权命令退出码 ${result.exitCode}: ${result.output.take(300)}")
                }
                result.exitCode == 0
            }
        }
}
