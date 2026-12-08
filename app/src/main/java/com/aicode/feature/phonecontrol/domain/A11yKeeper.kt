package com.aicode.feature.phonecontrol.domain

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.core.content.ContextCompat

/**
 * 读写系统 enabled_accessibility_services，维护本应用的无障碍服务开关。
 * 写入需要 WRITE_SECURE_SETTINGS；该权限由 Shizuku/Sui/Root 或 adb 授予。
 */
object A11yKeeper {
    const val SERVICE_CLASS = "com.aicode.feature.phonecontrol.domain.PhoneAccessibilityService"

    fun serviceId(context: Context): String = serviceIdForPackage(context.packageName)

    fun serviceIdForPackage(packageName: String): String = "$packageName/$SERVICE_CLASS"

    private fun shortServiceId(context: Context): String =
        "${context.packageName}/.${SERVICE_CLASS.substringAfterLast('.')}"

    fun hasSecureSettingsPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.WRITE_SECURE_SETTINGS
        ) == PackageManager.PERMISSION_GRANTED

    fun isServiceEnabled(context: Context): Boolean {
        val enabled = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val id = serviceId(context)
        val short = shortServiceId(context)
        return enabled.split(':').any { token ->
            token.equals(id, ignoreCase = true) || token.equals(short, ignoreCase = true)
        }
    }

    fun enable(context: Context): Boolean {
        if (!hasSecureSettingsPermission(context)) return false
        val id = serviceId(context)
        val vscreenId = com.aicode.feature.vscreen.backend.VScreenAccessibilityService.serviceId(context.packageName)
        val current = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: ""
        val tokens = current.split(':').filter { it.isNotBlank() }.toMutableList()
        if (tokens.none {
                it.equals(id, ignoreCase = true) || it.equals(shortServiceId(context), ignoreCase = true)
            }
        ) {
            tokens.add(id)
        }
        if (tokens.none { it.equals(vscreenId, ignoreCase = true) }) {
            tokens.add(vscreenId)
        }
        return write(context, tokens.joinToString(":"), enable = true)
    }

    fun disable(context: Context): Boolean {
        if (!hasSecureSettingsPermission(context)) return false
        val id = serviceId(context)
        val short = shortServiceId(context)
        val vscreenId = com.aicode.feature.vscreen.backend.VScreenAccessibilityService.serviceId(context.packageName)
        val current = Settings.Secure.getString(
            context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return true
        val tokens = current.split(':')
            .filter { it.isNotBlank() }
            .filterNot {
                it.equals(id, ignoreCase = true) ||
                    it.equals(short, ignoreCase = true) ||
                    it.equals(vscreenId, ignoreCase = true)
            }
        return write(context, tokens.joinToString(":"), enable = false)
    }

    private fun write(context: Context, value: String, enable: Boolean): Boolean = runCatching {
        val resolver = context.contentResolver
        Settings.Secure.putString(resolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, value)
        if (enable) {
            Settings.Secure.putInt(resolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        }
        true
    }.getOrDefault(false)
}
