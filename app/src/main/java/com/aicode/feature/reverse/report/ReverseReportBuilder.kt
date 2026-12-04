package com.aicode.feature.reverse.report

import com.aicode.feature.reverse.analysis.DexClassEntry
import com.aicode.feature.reverse.analysis.KotlinNameMapping
import com.aicode.feature.reverse.analysis.NetworkStackClue
import com.aicode.feature.reverse.analysis.EndpointCandidate
import com.aicode.feature.reverse.analysis.ReferenceCandidate
import com.aicode.feature.reverse.analysis.RelationEdge
import com.aicode.feature.reverse.analysis.RiskRule
import com.aicode.feature.reverse.analysis.SecretCandidate
import com.aicode.feature.reverse.triage.ComponentSummary
import com.aicode.feature.reverse.triage.ManifestSummary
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
        manifest: ManifestSummary,
        endpoints: List<EndpointCandidate> = emptyList(),
        secrets: List<SecretCandidate> = emptyList(),
        references: List<ReferenceCandidate> = emptyList(),
        relations: List<RelationEdge> = emptyList(),
        classModel: List<DexClassEntry> = emptyList(),
        nameMappings: List<KotlinNameMapping> = emptyList(),
        networkClues: List<NetworkStackClue> = emptyList(),
        risks: List<RiskRule> = emptyList(),
        notes: List<String> = emptyList()
    ): ReportPaths {
        outputDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val safeName = sampleName.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "sample" }
        val reportDir = File(outputDir, "${safeName}-${stamp}")
        reportDir.mkdirs()
        val markdown = File(reportDir, "report.md")
        val json = File(reportDir, "report.json")

        markdown.writeText(markdown(sampleName, archive, fingerprint, manifest, endpoints, secrets, references, relations, classModel, nameMappings, networkClues, risks, notes), Charsets.UTF_8)
        json.writeText(json(archive, fingerprint, manifest, endpoints, secrets, references, relations, classModel, nameMappings, networkClues, risks, notes).toString(2), Charsets.UTF_8)
        return ReportPaths(markdown, json)
    }

    private fun markdown(
        sampleName: String,
        archive: List<ResolvedApk>,
        fingerprint: FingerprintResult,
        manifest: ManifestSummary,
        endpoints: List<EndpointCandidate>,
        secrets: List<SecretCandidate>,
        references: List<ReferenceCandidate>,
        relations: List<RelationEdge>,
        classModel: List<DexClassEntry>,
        nameMappings: List<KotlinNameMapping>,
        networkClues: List<NetworkStackClue>,
        risks: List<RiskRule>,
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
            val abis = fingerprint.nativeLibs.map { it.abi }.distinct().joinToString(", ")
            append("- ABI：").append(abis).append('\n')
            fingerprint.nativeLibs.take(40).forEach { lib ->
                append("- ").append(lib.abi).append(" / ").append(lib.name)
                append("（").append(lib.size / 1024).append(" KB）")
                if (lib.flags.isNotEmpty()) append("；标记：").append(lib.flags.joinToString(", "))
                if (lib.jniSymbols.isNotEmpty()) {
                    append("；JNI：").append(lib.jniSymbols.joinToString(", "))
                }
                append('\n')
            }
        }

        append("\n## 3. Manifest 概要\n\n")
        append("- 包名：").append(manifest.packageName ?: "未知").append('\n')
        append("- 版本：").append(manifest.versionName ?: "未知")
        manifest.versionCode?.let { append("（versionCode=").append(it).append("）") }
        append('\n')
        append("- SDK：minSdk=").append(manifest.minSdk ?: "未知")
        append("；targetSdk=").append(manifest.targetSdk ?: "未知").append('\n')
        manifest.applicationClass?.takeIf { it.isNotBlank() }?.let {
            append("- Application：").append(it).append('\n')
        }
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

        append("\n## 4. 网络端点与认证线索\n\n")
        if (endpoints.isEmpty()) {
            append("- 未从 DEX 字符串中提取到 URL 或 API 路径字面量\n")
        } else {
            endpoints.take(30).forEach { endpoint ->
                append("- [").append(endpoint.kind).append("] ").append(endpoint.value)
                append("（证据：").append(endpoint.evidence).append("）\n")
            }
        }
        if (secrets.isNotEmpty()) {
            append("\n### 认证/密钥候选\n\n")
            secrets.take(20).forEach { secret ->
                append("- ").append(secret.label).append("：").append(secret.value)
                append("（证据：").append(secret.evidence).append("）\n")
            }
        }
        if (references.isNotEmpty()) {
            append("\n### 类型/成员引用候选\n\n")
            append("仅来自 DEX 字符串线索；真实方法、字段和交叉引用仍以 DexSQL/DexFinder 查询为准。\n")
            references.take(30).forEach { reference ->
                append("- [").append(reference.kind).append("] ").append(reference.owner)
                if (reference.member.isNotBlank()) append(" -> ").append(reference.member)
                append("（证据：").append(reference.evidence).append("）\n")
            }
        }
        if (relations.isNotEmpty()) {
            append("\n### 结构化引用关系候选\n\n")
            append("基于 DEX 字符串中的类描述符和成员线索；完整继承/接口关系以下方 DEX 类模型为准。\n")
            relations.take(30).forEach { edge ->
                append("- [").append(edge.kind).append("] ").append(edge.owner)
                append(" -> ").append(edge.target)
                if (edge.member.isNotBlank()) append("；member=").append(edge.member)
                append("（证据：").append(edge.evidence).append("）\n")
            }
        }
        if (networkClues.isNotEmpty()) {
            append("\n### 网络栈线索\n\n")
            networkClues.take(20).forEach { clue ->
                append("- [").append(clue.framework).append("] ").append(clue.token)
                append("（证据：").append(clue.evidence).append("）\n")
            }
        }
        if (classModel.isNotEmpty()) {
            append("\n### DEX 类继承/接口/字段类型/方法原型模型\n\n")
            append("静态解析 class_def、type_list、field_id、proto_id 和 method_id；注解编码值与真正原始符号名恢复不在首版承诺内。\n")
            classModel.take(30).forEach { entry ->
                append("- ").append(entry.className)
                entry.superclass?.let { append(" extends ").append(it) }
                if (entry.interfaces.isNotEmpty()) append(" implements ").append(entry.interfaces.joinToString(", "))
                if (entry.fields.isNotEmpty()) {
                    append("\n  - 字段：")
                    append(entry.fields.joinToString(", ") { "${it.name}: ${it.type}" })
                }
                if (entry.methods.isNotEmpty()) {
                    append("\n  - 方法：")
                    append(entry.methods.joinToString(", ") { method ->
                        val native = if (method.native) " native" else ""
                        "${method.returnType} ${method.name}(${method.paramTypes.joinToString(", ")})$native"
                    })
                }
                append('\n')
            }
        }
        if (nameMappings.isNotEmpty()) {
            append("\n### 保守名称归类线索\n\n")
            append("基于类名后缀推断 Repository/ViewModel/UseCase/Impl 等角色；低置信度线索，不替代 mapping.txt 或真实 metadata 解析。\n")
            nameMappings.take(30).forEach { mapping ->
                append("- ").append(mapping.obfuscatedClassName)
                append(" -> ").append(mapping.recoveredClassName)
                append("（").append(mapping.likelyKind).append("，").append(mapping.source).append("）\n")
            }
        }

        append("\n## 5. 静态风险规则\n\n")
        if (risks.isEmpty()) {
            append("- 未命中 Manifest/字符串静态风险规则\n")
        } else {
            risks.take(30).forEach { risk ->
                append("- [").append(risk.severity).append("] ").append(risk.title)
                append("（").append(risk.id).append("）：").append(risk.evidence)
                append("；建议：").append(risk.advice).append('\n')
            }
        }

        append("\n## 6. 建议下一步\n\n")
        fingerprint.recommendations.forEach { append("- ").append(it).append('\n') }
        if (notes.isNotEmpty()) {
            append("\n## 7. 诊断与备注\n\n")
            notes.forEach { append("- ").append(it).append('\n') }
        }
    }

    private fun StringBuilder.appendComponent(component: ComponentSummary) {
        append("- ").append(component.name)
        component.permission?.takeIf { it.isNotBlank() }?.let { append("；permission=").append(it) }
        component.authority?.takeIf { it.isNotBlank() }?.let { append("；authority=").append(it) }
        component.scheme?.takeIf { it.isNotBlank() }?.let { append("；scheme=").append(it) }
        component.host?.takeIf { it.isNotBlank() }?.let { append("；host=").append(it) }
        component.pathPrefix?.takeIf { it.isNotBlank() }?.let { append("；pathPrefix=").append(it) }
        component.exported?.let { append("；exported=").append(it) }
        append('\n')
    }

    private fun json(
        archive: List<ResolvedApk>,
        fingerprint: FingerprintResult,
        manifest: ManifestSummary,
        endpoints: List<EndpointCandidate>,
        secrets: List<SecretCandidate>,
        references: List<ReferenceCandidate>,
        relations: List<RelationEdge>,
        classModel: List<DexClassEntry>,
        nameMappings: List<KotlinNameMapping>,
        networkClues: List<NetworkStackClue>,
        risks: List<RiskRule>,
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
                    put(JSONObject().put("abi", it.abi).put("name", it.name).put("size", it.size)
                        .put("jniSymbols", JSONArray(it.jniSymbols)).put("flags", JSONArray(it.flags)))
                }
            })
        })
        root.put("manifest", JSONObject().apply {
            put("packageName", manifest.packageName)
            put("versionName", manifest.versionName)
            put("versionCode", manifest.versionCode)
            put("minSdk", manifest.minSdk)
            put("targetSdk", manifest.targetSdk)
            put("applicationClass", manifest.applicationClass)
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
        root.put("endpoints", JSONArray(endpoints.map { endpoint ->
            JSONObject().put("kind", endpoint.kind).put("value", endpoint.value).put("evidence", endpoint.evidence)
        }))
        root.put("secrets", JSONArray(secrets.map { secret ->
            JSONObject().put("label", secret.label).put("value", secret.value).put("evidence", secret.evidence)
        }))
        root.put("references", JSONArray(references.map { reference ->
            JSONObject().put("kind", reference.kind).put("owner", reference.owner)
                .put("member", reference.member).put("evidence", reference.evidence)
        }))
        root.put("relations", JSONArray(relations.map { edge ->
            JSONObject().put("kind", edge.kind).put("owner", edge.owner)
                .put("target", edge.target).put("member", edge.member).put("evidence", edge.evidence)
        }))
        root.put("classModel", JSONArray(classModel.map { entry ->
            JSONObject()
                .put("className", entry.className)
                .put("superclass", entry.superclass)
                .put("interfaces", JSONArray(entry.interfaces))
                .put("fields", JSONArray(entry.fields.map { field ->
                    JSONObject().put("name", field.name).put("type", field.type)
                }))
                .put("methods", JSONArray(entry.methods.map { method ->
                    JSONObject()
                        .put("name", method.name)
                        .put("returnType", method.returnType)
                        .put("paramTypes", JSONArray(method.paramTypes))
                        .put("native", method.native)
                }))
        }))
        root.put("nameMappings", JSONArray(nameMappings.map { mapping ->
            JSONObject()
                .put("obfuscatedClassName", mapping.obfuscatedClassName)
                .put("recoveredClassName", mapping.recoveredClassName)
                .put("likelyKind", mapping.likelyKind)
                .put("source", mapping.source)
        }))
        root.put("networkClues", JSONArray(networkClues.map { clue ->
            JSONObject()
                .put("framework", clue.framework)
                .put("token", clue.token)
                .put("evidence", clue.evidence)
        }))
        root.put("risks", JSONArray(risks.map { risk ->
            JSONObject().put("id", risk.id).put("severity", risk.severity).put("title", risk.title)
                .put("evidence", risk.evidence).put("advice", risk.advice)
        }))
        root.put("notes", JSONArray(notes))
        return root
    }

    private fun componentJson(component: ComponentSummary) = JSONObject().apply {
        put("name", component.name)
        put("exported", component.exported)
        put("permission", component.permission)
        put("authority", component.authority)
        put("scheme", component.scheme)
        put("host", component.host)
        put("pathPrefix", component.pathPrefix)
    }
}
