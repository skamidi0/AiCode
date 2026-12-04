package com.aicode.feature.agent.domain.tool.reverse

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.reverse.analysis.DexClassModelExtractor
import com.aicode.feature.reverse.analysis.EndpointExtractor
import com.aicode.feature.reverse.analysis.ReferenceExtractor
import com.aicode.feature.reverse.analysis.NetworkStackClueExtractor
import com.aicode.feature.reverse.analysis.RelationExtractor
import com.aicode.feature.reverse.analysis.SecurityRules
import com.aicode.feature.reverse.report.ReverseReportBuilder
import com.aicode.feature.reverse.triage.ApkArchiveResolver
import com.aicode.feature.reverse.triage.ApkFingerprint
import com.aicode.feature.reverse.triage.ApkManifestReader
import com.aicode.feature.reverse.triage.ResolvedApk
import com.aicode.feature.unpack.RuntimeTraceSettingsRepository
import com.aicode.feature.unpack.UnpackEngine
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import javax.inject.Inject

/**
 * 样本预检：解析 XAPK/APKS/APKM/split APK，识别框架/网络栈/DI/序列化/SDK/混淆程度，
 * 读取 Manifest 概要，并生成 Markdown + JSON 统一报告。
 */
class ReverseTriageTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val installer: ReverseToolsInstaller,
    private val pathMapper: WorkspacePathMapper,
    private val runtimeSettings: RuntimeTraceSettingsRepository
) : AgentTool() {

    override val name = "ReverseTriage"
    override val description =
        "分析 APK/XAPK/APKS/APKM 样本：识别 Flutter/RN/Cordova/Xamarin/MAUI/原生 Compose、网络栈、DI、序列化、SDK、" +
            "原生库和混淆程度，汇总 Manifest 组件/权限，并输出 report.md 与 report.json。filePath 与 package 二选一。"
    override val capabilities = setOf(ToolCapability.READ_WORKSPACE)
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE

    override val parameters: Map<String, ToolParameter> = mapOf(
        "filePath" to ToolParameter("filePath", ParameterType.STRING, "本地 APK/XAPK/APKS/APKM 绝对路径", required = false),
        "package" to ToolParameter("package", ParameterType.STRING, "已安装应用包名；与 filePath 二选一", required = false)
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val filePath = args["filePath"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val packageName = args["package"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (filePath.isBlank() && packageName.isBlank()) {
            return ToolResult.Error("缺少参数：filePath 或 package", code = "BAD_ARGS")
        }

        val archive = when {
            filePath.isNotBlank() -> {
                val mapped = runCatching { pathMapper.resolveFile(filePath) }.getOrNull()
                val file = mapped?.takeIf { it.exists() } ?: File(filePath)
                if (!file.exists()) return ToolResult.Error("文件不存在：$filePath", code = "FILE_NOT_FOUND")
                if (!file.canRead()) return ToolResult.Error("文件不可读：$filePath", code = "PERMISSION_DENIED")
                ApkArchiveResolver.resolve(file, installer.workDir)
            }
            else -> UnpackEngine.acquireApks(context, packageName).map {
                ResolvedApk(it, "installed", it.name)
            }
        }
        if (archive.isEmpty()) {
            return ToolResult.Error("取不到 APK：包不存在，或系统限制读取他人 APK", code = "APK_NOT_FOUND")
        }

        val fingerprint = ApkFingerprint.analyze(archive)
        val localApk = archive.firstOrNull { it.source == "single-apk" || it.source == "nested-apk" }?.file
        val manifest = ApkManifestReader.read(context, localApk, packageName.ifBlank { null })
        val packers = UnpackEngine.detectPackers(archive.map { it.file })
        val endpoints = EndpointExtractor.extractBaseUrls(fingerprint.rawStrings) +
            EndpointExtractor.extractUrls(fingerprint.rawStrings)
        val secrets = EndpointExtractor.extractSecrets(fingerprint.rawStrings)
        val references = ReferenceExtractor.extract(fingerprint.rawStrings)
        val relationGraph = RelationExtractor.extract(fingerprint.rawStrings)
        val networkClues = NetworkStackClueExtractor.extract(fingerprint.rawStrings)
        val dexModel = if (runtimeSettings.current().dexModelEnabled) {
            DexClassModelExtractor.extract(archive)
        } else {
            com.aicode.feature.reverse.analysis.DexClassModel(emptyList(), 0, emptyList())
        }
        val risks = SecurityRules.scanManifest(manifest) + SecurityRules.scanStrings(fingerprint.rawStrings)
        val notes = packers.map { "壳特征命中：${it.name}" } + fingerprint.recommendations +
            dexModel.parseErrors.map { "DEX 类模型解析提示：$it" }

        val sampleName = packageName.ifBlank { archive.first().file.nameWithoutExtension }
        val paths = ReverseReportBuilder.build(
            outputDir = installer.workDir,
            sampleName = sampleName,
            archive = archive,
            fingerprint = fingerprint,
            manifest = manifest,
            endpoints = endpoints,
            secrets = secrets,
            references = references,
            relations = relationGraph.edges,
            classModel = dexModel.entries,
            nameMappings = dexModel.nameMappings,
            networkClues = networkClues,
            risks = risks,
            notes = notes
        )

        val summary = buildString {
            append("样本预检完成：").append(sampleName).append('\n')
            append("框架：").append(fingerprint.framework).append("；混淆：").append(fingerprint.obfuscationLevel)
            append("；APK ").append(archive.size).append(" 个；DEX ").append(fingerprint.dexCount).append(" 个\n")
            append("包名：").append(manifest.packageName ?: "未知").append('\n')
            append("权限：").append(manifest.permissions.size).append("；Activity：").append(manifest.activities.size)
            append("；Service：").append(manifest.services.size).append("；Receiver：").append(manifest.receivers.size)
            append("；Provider：").append(manifest.providers.size).append('\n')
            append("端点候选：").append(endpoints.size).append("；密钥候选：").append(secrets.size)
            append("；引用候选：").append(references.size)
            append("；关系边：").append(relationGraph.edges.size)
            append("；网络栈线索：").append(networkClues.size)
            append("；DEX 类模型：").append(dexModel.entries.size)
            append("；名称归类线索：").append(dexModel.nameMappings.size)
            append("；Native 方法：").append(dexModel.entries.sumOf { entry -> entry.methods.count { it.native } })
            append("；风险规则：").append(risks.size).append('\n')
            append("报告：").append(paths.markdown.absolutePath).append('\n')
            append("JSON：").append(paths.json.absolutePath).append('\n')
            fingerprint.recommendations.forEach { append("· ").append(it).append('\n') }
        }

        return ToolResult.Success(
            JsonObject(
                mapOf(
                    "summary" to JsonPrimitive(summary),
                    "reportMarkdown" to JsonPrimitive(paths.markdown.absolutePath),
                    "reportJson" to JsonPrimitive(paths.json.absolutePath),
                    "framework" to JsonPrimitive(fingerprint.framework),
                    "obfuscationLevel" to JsonPrimitive(fingerprint.obfuscationLevel),
                    "packageName" to JsonPrimitive(manifest.packageName.orEmpty()),
                    "permissions" to JsonPrimitive(manifest.permissions.joinToString(", ")),
                    "endpointCount" to JsonPrimitive(endpoints.size),
                    "secretCount" to JsonPrimitive(secrets.size),
                    "referenceCount" to JsonPrimitive(references.size),
                    "relationCount" to JsonPrimitive(relationGraph.edges.size),
                    "networkClueCount" to JsonPrimitive(networkClues.size),
                    "classModelCount" to JsonPrimitive(dexModel.entries.size),
                    "nameMappingCount" to JsonPrimitive(dexModel.nameMappings.size),
                    "nativeMethodCount" to JsonPrimitive(dexModel.entries.sumOf { entry -> entry.methods.count { it.native } }),
                    "dexModelParseErrorCount" to JsonPrimitive(dexModel.parseErrors.size),
                    "riskCount" to JsonPrimitive(risks.size)
                )
            )
        )
    }
}
