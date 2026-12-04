package com.aicode.feature.reverse.report

import com.aicode.feature.reverse.triage.ApkManifestReader
import com.aicode.feature.reverse.triage.FingerprintResult
import com.aicode.feature.reverse.triage.ResolvedApk
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ReportPaths(
    val markdown: File,
    val json: File
)

/**
 * 统一逆向报告：把样本归档清单、框架指纹、Manifest 概要、脱壳/诊断备注和建议工具链汇总成
 * Markdown + JSON，供 Agent 后续轮次直接引用。
 */
object ReverseReportBuilder {

    fun build(
        outputDir: File,
        sampleName: String,
        archive: List<ResolvedApk>,
        fingerprint: FingerprintResult,
        manifest: ApkManifestReader.ManifestSummary,
        notes: List<String> = emptyList()
    ): ReportPaths {
        outputDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val safeName = sampleName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "sample" }
        val reportDir = File(outputDir, "${safeName}-${stamp}")
        reportDir.mkdirs()
        val markdown = File(reportDir, "report.md")
        val json = File(reportDir, "report.json")

        markdown.writeText(markdown(sampleName, archive, fingerprint, manifest, notes), Charsets.UTF_8)
        json.writeText(json(archive, fingerprint, manifest, notes).toString(2), Charsets.UTF_8)
        return ReportPaths(markdown, json)
    }

    private fun markdown(
        sampleName: String,
        archive: List<ResolvedApk>,
        fingerprint: FingerprintResult,
        manifest: ApkManifestReader.ManifestSummary,
        notes: List<String>
    ): String = buildString {
        append("# Android Reverse Report\n\n")
        append("样本：").append(sampleName).append('\n')
        append("生成时间：").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())).append("\n\n")

        append("## 1. 样本归档\n\n")
        append("APK 数量：").append(archive.size).append("；DEX 数量：").append(fingerprint.dexCount).append("\n\n")
        archive.forEach { apk ->
            append("- ").append(apk.label).append("（").append(apk.source).append("）：").append(apk.file.absolutePath).append('\n')
        }

        append("\n## 2. 框架指纹\n\n")
        append("- 框架：").append(fingerprint.framework).append('\n')
        append("- 框架证据：").append(fingerprint.frameworkEvidence.joinToString(", ").ifBlank { "无明确线索" }).append('\n')
        append("- 网络栈：").append(fingerprint.httpStack.joinToString(", ").ifBlank { "未识别" }).append('\n')
        append("- DI：").append(fingerprint.diFrameworks.joinToString(", ").ifBlank { "未识别" }).append('\n')
        append("- 序列化：").append(fingerprint.serialization.joinToString(", ").ifBlank { "未识别" }).append('\n')
        append("- 第三方 SDK：").append(fingerprint.thirdPartySdks.joinToString(", ").ifBlank { "未识别" }).append('\n')
        append("- 混淆程度：").append(fingerprint.obfuscationLevel)
        append("（分数 ").append(fingerprint.obfuscationScore).append("）\n")
        if (fingerprint.nativeLibs.isNotEmpty()) {
            append("\n### 原生库\n\n")
            fingerprint.nativeLibs.take(40).forEach { lib ->
                append("- ").append(lib.abi).append(" / ").append(lib.name)
                append("（").append(lib.size / 1024).append(" KB）\n")
            }
        }

        append("\n## 3. Manifest 概要\n\n")
        append("- 包名：").append(manifest.packageName ?: "未知").append('\n')
        append("- 版本：").append(manifest.versionName ?: "未知").append('\n')
        append("- 入口 Activity：").append(manifest.launcherActivity ?: "未解析").append('\n')
        append("- Debuggable：").append(manifest.debuggable?.toString() ?: "未知").append('\n')
        append("- AllowBackup：").append(manifest.allowBackup?.toString() ?: "未知").append('\n')
        append("- CleartextTraffic：").append(manifest.cleartextTraffic?.toString() ?: "未知").append('\n')
        append("- 权限数量：").append(manifest.permissions.size).append('\n')
        if (manifest.permissions.isNotEmpty()) {
            append("\n权限：\n")
            manifest.permissions.forEach { append("- ").append(it).append('\n') }
        }
        append("\n### 组件\n\n")
        append("Activity：").append(manifest.activities.size).append('\n')
        manifest.activities.take(30).forEach { appendComponent(it) }
        append("\nService：").append(manifest.services.size).append('\n')
        manifest.services.take(30).forEach { appendComponent(it) }
        append("\nReceiver：").append(manifest.receivers.size).append('\n')
        manifest.receivers.take(30).forEach { appendComponent(it) }
        append("\nProvider：").append(manifest.providers.size).append('\n')
        manifest.providers.take(30).forEach { appendComponent(it) }
        if (manifest.error != null) append("\n> ").append(manifest.error).append('\n')

        append("\n## 4. 建议下一步\n\n")
        fingerprint.recommendations.forEach { append("- ").append(it).append('\n') }
        if (notes.isNotEmpty()) {
            append("\n## 5. 诊断与备注\n\n")
            notes.forEach { append("- ").append(it).append('\n') }
        }
    }

    private fun StringBuilder.appendComponent(component: ApkManifestReader.ComponentSummary) {
        append("- ").append(component.name)
        component.permission?.takeIf { it.isNotBlank() }?.let { append("；permission=").append(it) }
        component.authority?.takeIf { it.isNotBlank() }?.let { append("；authority=").append(it) }
        component.exported?.let { append("；exported=").append(it) }
        append('\n')
    }

    private fun json(
        archive: List<ResolvedApk>,
        fingerprint: FingerprintResult,
        manifest: ApkManifestReader.ManifestSummary,
        notes: List<String>
    ): JSONObject {
        val root = JSONObject()
        root.put("archive", JSONArray().apply {
            archive.forEach {
                put(JSONObject().put("name", it.label).put("source", it.source).put("path", it.file.absolutePath))
            }
        })
        root.put("fingerprint", JSONObject().apply {
            put("framework", fingerprint.framework)
            put("frameworkEvidence", JSONArray(fingerprint.frameworkEvidence))
            put("httpStack", JSONArray(fingerprint.httpStack))
            put("diFrameworks", JSONArray(fingerprint.diFrameworks))
            put("serialization", JSONArray(fingerprint.serialization))
            put("thirdPartySdks", JSONArray(fingerprint.thirdPartySdks))
            put("obfuscationLevel", fingerprint.obfuscationLevel)
            put("obfuscationScore", fingerprint.obfuscationScore)
            put("apkCount", fingerprint.apkCount)
            put("dexCount", fingerprint.dexCount)
            put("recommendations", JSONArray(fingerprint.recommendations))
            put("nativeLibs", JSONArray().apply {
                fingerprint.nativeLibs.forEach {
                    put(JSONObject().put("abi", it.abi).put("name", it.name).put("size", it.size))
                }
            })
        })
        root.put("manifest", JSONObject().apply {
            put("packageName", manifest.packageName)
            put("versionName", manifest.versionName)
            put("permissions", JSONArray(manifest.permissions))
            put("activities", JSONArray(manifest.activities.map { componentJson(it) }))
            put("services", JSONArray(manifest.services.map { componentJson(it) }))
            put("receivers", JSONArray(manifest.receivers.map { componentJson(it) }))
            put("providers", JSONArray(manifest.providers.map { componentJson(it) }))
            put("debuggable", manifest.debuggable)
            put("allowBackup", manifest.allowBackup)
            put("cleartextTraffic", manifest.cleartextTraffic)
            put("launcherActivity", manifest.launcherActivity)
            put("error", manifest.error)
        })
        root.put("notes", JSONArray(notes))
        return root
    }

    private fun componentJson(component: ApkManifestReader.ComponentSummary) = JSONObject().apply {
        put("name", component.name)
        put("exported", component.exported)
        put("permission", component.permission)
        put("authority", component.authority)
    }
}
