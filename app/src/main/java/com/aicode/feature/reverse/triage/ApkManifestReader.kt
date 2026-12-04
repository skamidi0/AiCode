package com.aicode.feature.reverse.triage

import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.content.pm.ServiceInfo
import java.io.File

data class ComponentSummary(
    val name: String,
    val exported: Boolean?,
    val permission: String?,
    val authority: String? = null,
    val scheme: String? = null,
    val host: String? = null,
    val pathPrefix: String? = null
)

data class ManifestSummary(
    val packageName: String?,
    val versionName: String?,
    val versionCode: Int?,
    val minSdk: Int?,
    val targetSdk: Int?,
    val applicationClass: String?,
    val permissions: List<String>,
    val activities: List<ComponentSummary>,
    val services: List<ComponentSummary>,
    val receivers: List<ComponentSummary>,
    val providers: List<ComponentSummary>,
    val debuggable: Boolean?,
    val allowBackup: Boolean?,
    val cleartextTraffic: Boolean?,
    val launcherActivity: String?,
    val source: String,
    val error: String?
)

/**
 * 借助系统 PackageManager 读取 Manifest 概要：本地 APK 走 archive 解析，已安装应用走 PackageInfo。
 * 不重写二进制 AXML 解码器；系统框架已经处理了 SDK 版本与厂商 ROM 差异。
 */
object ApkManifestReader {

    fun read(context: Context, apk: File?, packageName: String?): ManifestSummary {
        val pm = context.packageManager
        var info = apk?.let { file ->
            runCatching {
                pm.getPackageArchiveInfo(file.absolutePath, PackageManager.GET_PERMISSIONS)
            }.getOrNull()
        }
        var source = "archive"

        if (info == null && !packageName.isNullOrBlank()) {
            source = "installed"
            info = runCatching {
                pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS)
            }.getOrNull()
        }

        if (info == null) {
            return ManifestSummary(
                packageName = packageName,
                versionName = null,
                versionCode = null,
                minSdk = null,
                targetSdk = null,
                applicationClass = null,
                permissions = emptyList(),
                activities = emptyList(),
                services = emptyList(),
                receivers = emptyList(),
                providers = emptyList(),
                debuggable = null,
                allowBackup = null,
                cleartextTraffic = null,
                launcherActivity = null,
                source = source,
                error = "无法读取 Manifest：APK 路径无效、不可读，或目标包未安装。"
            )
        }

        val app = info.applicationInfo
        val launcher = info.packageName?.let {
            runCatching { pm.getLaunchIntentForPackage(it)?.component?.className }.getOrNull()
        }
        return ManifestSummary(
            packageName = info.packageName,
            versionName = info.versionName,
            versionCode = info.versionCode,
            minSdk = app?.minSdkVersion,
            targetSdk = app?.targetSdkVersion,
            applicationClass = app?.className,
            permissions = info.requestedPermissions?.toList().orEmpty().sorted(),
            activities = info.activities.orEmpty().map { it.toSummary() },
            services = info.services.orEmpty().map { it.toSummary() },
            receivers = info.receivers.orEmpty().map { it.toSummary() },
            providers = info.providers.orEmpty().map { it.toProviderSummary() },
            debuggable = app?.let { it.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0 },
            allowBackup = app?.let { it.flags and ApplicationInfo.FLAG_ALLOW_BACKUP != 0 },
            cleartextTraffic = app?.let { it.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC != 0 },
            launcherActivity = launcher,
            source = source,
            error = null
        )
    }

    private fun ActivityInfo.toSummary() = ComponentSummary(
        name = this.name,
        exported = this.exported,
        permission = this.permission,
        scheme = this.scheme,
        host = this.host,
        pathPrefix = this.pathPrefix
    )

    private fun ServiceInfo.toSummary() = ComponentSummary(
        name = this.name,
        exported = this.exported,
        permission = this.permission
    )

    private fun ProviderInfo.toProviderSummary() = ComponentSummary(
        name = this.name,
        exported = this.exported,
        permission = this.readPermission,
        authority = this.authority
    )
}
