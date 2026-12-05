package com.aicode.feature.phonecontrol.domain

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import com.aicode.core.util.FileLogger

/**
 * 厂商省电策略与电池优化跳转，对齐 AiVerse 的 VendorSettings。
 * 不可解析的厂商组件统一回退应用详情页。
 */
object VendorSettings {
    private const val TAG = "VendorSettings"

    private data class VendorEntry(val component: String, val keywords: List<String>)

    private val vendorEntries = listOf(
        VendorEntry(
            "com.vivo.abe/com.vivo.applicationbehaviorengine.ui.ExcessivePowerManagerActivity",
            listOf("vivo", "iqoo")
        ),
        VendorEntry(
            "com.miui.powerkeeper/com.miui.powerkeeper.ui.HiddenAppsConfigActivity",
            listOf("xiaomi", "redmi", "poco")
        ),
        VendorEntry(
            "com.huawei.systemmanager/com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            listOf("huawei")
        ),
        VendorEntry(
            "com.hihonor.systemmanager/com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            listOf("honor", "hihonor")
        ),
        VendorEntry(
            "com.huawei.systemmanager/com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            listOf("honor", "hihonor")
        ),
        VendorEntry(
            "com.oppo.safe/com.oppo.safe.permission.startup.StartupAppListActivity",
            listOf("oppo", "oneplus", "realme")
        )
    )

    fun currentVendor(): String {
        val manufacturer = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        return when {
            "vivo" in manufacturer || "iqoo" in manufacturer -> "vivo"
            "xiaomi" in manufacturer || "redmi" in manufacturer || "poco" in manufacturer -> "xiaomi"
            "huawei" in manufacturer -> "huawei"
            "honor" in manufacturer || "hihonor" in manufacturer -> "honor"
            "oppo" in manufacturer || "oneplus" in manufacturer || "realme" in manufacturer -> "oppo"
            "samsung" in manufacturer -> "samsung"
            else -> "other"
        }
    }

    /** 跳转厂商省电策略页；失败回退应用详情页。 */
    fun openVendorBatterySettings(context: Context): String {
        val manufacturer = (Build.MANUFACTURER + " " + Build.BRAND).lowercase()
        val entry = vendorEntries.firstOrNull { vendor ->
            vendor.keywords.any { manufacturer.contains(it) }
        }
        if (entry != null) {
            val (pkg, cls) = entry.component.split("/", limit = 2)
            val intent = Intent().setComponent(ComponentName(pkg, cls))
            if (pkg == "com.miui.powerkeeper") {
                intent.putExtra("package_name", context.packageName)
                intent.putExtra(
                    "package_label",
                    context.applicationInfo.loadLabel(context.packageManager).toString()
                )
            }
            if (startResolved(context, intent)) return "vendor"
        }
        openAppDetails(context)
        return "details"
    }

    private fun startResolved(context: Context, intent: Intent): Boolean {
        if (intent.resolveActivity(context.packageManager) == null) {
            FileLogger.w(TAG, "省电策略页不可用: ${intent.component}")
            return false
        }
        return runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure { FileLogger.e(TAG, "跳转省电策略页失败: ${intent.component}", it) }
            .isSuccess
    }

    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun requestBatteryExempt(context: Context) {
        val packageUri = Uri.parse("package:${context.packageName}")
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri)
        if (startResolved(context, direct)) return
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (startResolved(context, list)) return
        openAppDetails(context)
    }

    fun openAppDetails(context: Context) {
        val intent = Intent(
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
            Uri.parse("package:${context.packageName}")
        )
        runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure { FileLogger.e(TAG, "跳转应用详情页失败", it) }
    }
}
