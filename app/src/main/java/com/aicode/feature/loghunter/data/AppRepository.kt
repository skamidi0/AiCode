package com.aicode.feature.loghunter.data

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager

data class AppEntry(
    val name: String,
    val pkg: String,
    val system: Boolean,
    var version: String = ""
)

object AppRepository {

    /**
     * 清洗应用名：部分 ROM / 加固应用的 loadLabel() 会返回异常 CharSequence
     * （包含控制字符、占位符或超长文本），直接 toString() 会让列表显示错乱。
     * 这里统一做：去控制字符 → 压缩空白 → 截断 → 空值回退 nonLocalizedLabel → 再回退包名。
     */
    private fun cleanLabel(raw: CharSequence?, pkg: String, app: ApplicationInfo?): String {
        val text = raw?.toString()?.filter { it >= ' ' && it != '\uFFFF' }?.replace(Regex("\\s+"), " ")?.trim()
        if (!text.isNullOrBlank() && text.length <= 60) return text
        val fallback = app?.nonLocalizedLabel?.toString()?.trim()
        if (!fallback.isNullOrBlank()) return fallback
        return pkg
    }

    fun load(ctx: Context, userOnly: Boolean): List<AppEntry> {
        val pm = ctx.packageManager
        val list = try {
            pm.getInstalledPackages(0)
        } catch (_: Throwable) {
            emptyList()
        }
        val out = ArrayList<AppEntry>(list.size)
        for (info in list) {
            val app = info.applicationInfo ?: continue
            val isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0 ||
                    (app.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            if (userOnly && isSystem) continue
            val name = try {
                cleanLabel(app.loadLabel(pm), info.packageName, app)
            } catch (_: Throwable) {
                cleanLabel(null, info.packageName, app)
            }
            if (name.isBlank()) continue
            out.add(AppEntry(name, info.packageName, isSystem, info.versionName ?: ""))
        }
        out.sortWith { a, b ->
            val sa = if (a.system) 1 else 0
            val sb = if (b.system) 1 else 0
            if (sa != sb) sa - sb else a.name.compareTo(b.name, ignoreCase = true)
        }
        return out
    }

    /** 应用名缓存：nameOf 会在配置页顶栏、首页运行列表等处被反复调用，避免重复 PackageManager 查询 */
    private val nameCache = HashMap<String, String>()

    fun nameOf(ctx: Context, pkg: String): String {
        synchronized(nameCache) { nameCache[pkg] }?.let { return it }
        val name = try {
            val app = ctx.packageManager.getApplicationInfo(pkg, 0)
            cleanLabel(ctx.packageManager.getApplicationLabel(app), pkg, app)
        } catch (_: Throwable) {
            pkg
        }
        synchronized(nameCache) { nameCache[pkg] = name }
        return name
    }
}
