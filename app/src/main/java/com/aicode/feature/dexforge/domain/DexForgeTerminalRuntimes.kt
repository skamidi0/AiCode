package com.aicode.feature.dexforge.domain

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

/**
 * Termux / Termux-X / ZeroTermux 安装状态与启动入口。
 *
 * Termux-X 与 ZeroTermux 源码均基于 Termux，构建 applicationId 常为 `com.termux`；
 * 因此包名不能区分官方与二开版本，需要结合应用名称和源码目录判断。
 */
data class TerminalRuntime(
    val id: String,
    val name: String,
    val packageName: String,
    val installed: Boolean,
    val versionName: String,
    val dataDir: String,
    val launchable: Boolean,
    val downloadUrl: String,
    val sourceUrl: String,
    val recommendedVersion: String,
    val description: String,
    val hostPythonPath: String = "",
    val hostVersion: String = "",
    val serverPath: String = "",
    val cliPath: String = "",
    val injectPath: String = ""
) {
    val hasHostPython: Boolean get() = hostPythonPath.isNotBlank()
    val hasHost: Boolean get() = hostPythonPath.isNotBlank() && hostVersion.isNotBlank()
    val hasServer: Boolean get() = serverPath.isNotBlank()
    val hasCli: Boolean get() = cliPath.isNotBlank()
    val hasInject: Boolean get() = injectPath.isNotBlank()
    val hasTerminalClient: Boolean get() = hasServer || hasCli || hasInject
}

object DexForgeTerminalRuntimes {

    private data class Catalog(
        val id: String,
        val name: String,
        val packageIds: List<String>,
        val downloadUrl: String,
        val sourceUrl: String,
        val recommendedVersion: String,
        val description: String
    )

    private val catalogs = listOf(
        Catalog(
            id = "termux-x",
            name = "Termux-X",
            packageIds = listOf("com.termux-x", "com.termux"),
            downloadUrl = "https://termux-x.com/online/downloads",
            sourceUrl = "https://github.com/skilfulwriter/Termux-X",
            recommendedVersion = "以官网下载页展示版本为准",
            description = "增强终端；仅在需要 Python 宿主接收 Frida 回传的 DEX/SO 时使用，App 会扫描它的原生 usr 前缀。"
        ),
        Catalog(
            id = "termux",
            name = "Termux（官方）",
            packageIds = listOf("com.termux"),
            downloadUrl = "https://f-droid.org/packages/com.termux/",
            sourceUrl = "https://github.com/termux/termux-app",
            recommendedVersion = "F-Droid 官方最新版",
            description = "官方 Termux 终端与 Linux 环境；与 Termux-X/ZeroTermux 若共用包名，通常不能同时安装。"
        ),
        Catalog(
            id = "zerotermux",
            name = "ZeroTermux",
            packageIds = listOf("com.zerotermux", "com.termux"),
            downloadUrl = "https://od.ixcmstudio.cn/repository/main/ZeroTermux/",
            sourceUrl = "https://github.com/hanxinhao000/ZeroTermux",
            recommendedVersion = "以 GitHub Release / 镜像页为准",
            description = "Termux-X 的基础 Termux 分支；安装目录会被 DEXFORGE 的通配前缀扫描识别。"
        )
    )

    fun detect(context: Context): List<TerminalRuntime> {
        val pm = context.packageManager
        val installed = runCatching { pm.getInstalledApplications(0) }.getOrDefault(emptyList())
        val byPackage = installed.associateBy { it.packageName }

        return catalogs.map { catalog ->
            val ai = catalog.packageIds.firstNotNullOfOrNull { byPackage[it] }
            var matched = false
            var label = catalog.name
            var versionName = ""
            var dataDir = ""
            var resolvedPackage = catalog.packageIds.first()

            if (ai != null) {
                label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(ai.packageName)
                matched = matches(catalog.id, ai, label)
                if (matched) {
                    resolvedPackage = ai.packageName
                    versionName = runCatching { pm.getPackageInfo(ai.packageName, 0).versionName }.getOrNull().orEmpty()
                    dataDir = "/data/data/${ai.packageName}"
                }
            }

            val launchIntent = runCatching { pm.getLaunchIntentForPackage(resolvedPackage) }.getOrNull()
            TerminalRuntime(
                id = catalog.id,
                name = catalog.name,
                packageName = resolvedPackage,
                installed = matched,
                versionName = versionName,
                dataDir = dataDir,
                launchable = launchIntent != null,
                downloadUrl = catalog.downloadUrl,
                sourceUrl = catalog.sourceUrl,
                recommendedVersion = catalog.recommendedVersion,
                description = catalog.description
            )
        }
    }

    fun launch(context: Context, runtime: TerminalRuntime): Boolean {
        val pm = context.packageManager
        val intent = runCatching { pm.getLaunchIntentForPackage(runtime.packageName) }.getOrNull()
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    private fun matches(id: String, ai: ApplicationInfo, label: String): Boolean {
        val haystack = "${label} ${ai.packageName} ${ai.sourceDir}".lowercase()
        return when (id) {
            "termux-x" -> haystack.contains("termux-x")
            "zerotermux" -> haystack.contains("zerotermux")
            "termux" -> !haystack.contains("termux-x") && !haystack.contains("zerotermux")
            else -> false
        }
    }
}
