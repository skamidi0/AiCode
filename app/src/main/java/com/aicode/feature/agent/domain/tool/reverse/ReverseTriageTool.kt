package com.aicode.feature.agent.domain.tool.reverse

import android.content.Context
import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.reverse.ReverseToolsInstaller
import com.aicode.feature.reverse.analysis.DexClassModelExtractor
import com.aicode.feature.reverse.analysis.EndpointCandidate
import com.aicode.feature.reverse.analysis.EndpointExtractor
import com.aicode.feature.reverse.analysis.NetworkStackClue
import com.aicode.feature.reverse.analysis.NetworkStackClueExtractor
import com.aicode.feature.reverse.analysis.ReferenceCandidate
import com.aicode.feature.reverse.analysis.ReferenceExtractor
import com.aicode.feature.reverse.analysis.RelationGraph
import com.aicode.feature.reverse.analysis.RelationExtractor
import com.aicode.feature.reverse.analysis.RiskRule
import com.aicode.feature.reverse.analysis.SecretCandidate
import com.aicode.feature.reverse.report.ReverseReportBuilder
import com.aicode.feature.reverse.triage.ApkArchiveResolver
import com.aicode.feature.reverse.triage.ApkFingerprint
import com.aicode.feature.reverse.triage.ApkManifestReader
import com.aicode.feature.reverse.triage.FingerprintOutput
import com.aicode.feature.reverse.triage.ManifestSummary
import com.aicode.feature.reverse.triage.ResolvedApk
import com.aicode.feature.unpack.RuntimeTraceSettingsRepository
import com.aicode.feature.unpack.UnpackEngine
import com.aicode.feature.workspace.domain.WorkspacePathMapper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import javax.inject.Inject

/**
 * 轻量 APK 预检：框架/网络栈/Manifest、端点与密钥线索、引用候选和可选 DEX 类模型。
 * 深度反编译与调用链分析仍由 R2、DexSQL、ddc、dae、DexFinder 等容器二进制完成。
 */
class ReverseTriageTool @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val installer: ReverseToolsInstaller,
    private val pathMapper: WorkspacePathMapper,
    private val runtimeSettings: RuntimeTraceSettingsRepository
) : AgentTool() {

    override val name = "ReverseTriage"
    override val description =
        "分析当前 App 可读的 APK/XAPK/APKS/APKM 样本：识别框架、网络栈、Manifest 组件/权限、端点/密钥线索和可选 DEX 类模型，并输出 Markdown/JSON 预检报告。可读样本由工具暂存到私有工作区；受保护安装包可能需要 Shizuku/Root 或先导出 APK 副本，Root 才可读取进程内存。"
    override val capabilities = setOf(ToolCapability.READ_WORKSPACE)
    override val permissionPolicy = ToolPermissionPolicy.AUTO_APPROVE
    override val metadata = ToolCatalogMetadata.metadataFor("ReverseTriage")

    override val parameters: Map<String, ToolParameter> = mapOf(
        "filePath" to ToolParameter("filePath", ParameterType.STRING, "当前 App 可读的 APK/XAPK/APKS/APKM 宿主绝对路径或已授权工作区路径", required = false),
        "package" to ToolParameter("package", ParameterType.STRING, "已安装应用包名；与 filePath 二选一", required = false)
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult = runCatching {
        withContext(Dispatchers.IO) { executeInternal(args) }
    }.getOrElse { error ->
        ToolResult.Error(
            "逆向预检失败：${error.message ?: error.javaClass.simpleName}",
            code = "REVERSE_TRIAGE_FAILED"
        )
    }

    private suspend fun executeInternal(args: Map<String, JsonElement>): ToolResult {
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

        var fingerprintOutput: FingerprintOutput? = ApkFingerprint.analyze(archive)
        val fingerprint = requireNotNull(fingerprintOutput).fingerprint
        val localApk = archive.firstOrNull { it.source == "single-apk" || it.source == "nested-apk" }?.file
        val manifest = ApkManifestReader.read(context, localApk, packageName.ifBlank { null })
        val packers = UnpackEngine.detectPackers(archive.map { it.file })
        val staticCandidates = extractStatic(manifest, requireNotNull(fingerprintOutput).strings)
        fingerprintOutput = null

        var dexModel = com.aicode.feature.reverse.analysis.DexClassModel(emptyList(), 0, emptyList())
        if (runtimeSettings.current().dexModelEnabled) {
            dexModel = try {
                DexClassModelExtractor.extract(archive)
            } catch (oom: OutOfMemoryError) {
                runtimeSettings.update { it.copy(dexModelEnabled = false) }
                com.aicode.feature.reverse.analysis.DexClassModel(
                    emptyList(),
                    0,
                    listOf("DEX 类模型因内存不足已自动关闭，避免再次崩溃")
                )
            } catch (e: Exception) {
                com.aicode.feature.reverse.analysis.DexClassModel(
                    emptyList(),
                    0,
                    listOf("DEX 类模型解析失败：${e.message ?: e.javaClass.simpleName}")
                )
            }
        }

        val reportNotes = packers.map { "壳特征命中：${it.name}" } + fingerprint.recommendations +
            dexModel.parseErrors.map { "DEX 类模型解析提示：$it" }

        val sampleName = packageName.ifBlank { archive.first().file.nameWithoutExtension }
        val paths = ReverseReportBuilder.build(
            outputDir = installer.workDir,
            sampleName = sampleName,
            archive = archive,
            fingerprint = fingerprint,
            manifest = manifest,
            endpoints = staticCandidates.endpoints,
            secrets = staticCandidates.secrets,
            references = staticCandidates.references,
            relations = staticCandidates.relationGraph.edges,
            classModel = dexModel.entries,
            nameMappings = dexModel.nameMappings,
            networkClues = staticCandidates.networkClues,
            risks = staticCandidates.risks,
            notes = reportNotes
        )

        val summary = buildString {
            append("样本预检完成：").append(sampleName).append('\n')
            append("框架：").append(fingerprint.framework).append("；混淆：").append(fingerprint.obfuscationLevel)
            append("；APK ").append(archive.size).append(" 个；DEX ").append(fingerprint.dexCount).append(" 个\n")
            append("包名：").append(manifest.packageName ?: "未知").append('\n')
            append("权限：").append(manifest.permissions.size).append("；Activity：").append(manifest.activities.size)
            append("；Service：").append(manifest.services.size).append("；Receiver：").append(manifest.receivers.size)
            append("；Provider：").append(manifest.providers.size).append('\n')
            append("端点候选：").append(staticCandidates.endpoints.size).append("；密钥候选：").append(staticCandidates.secrets.size)
            append("；引用候选：").append(staticCandidates.references.size)
            append("；关系边：").append(staticCandidates.relationGraph.edges.size)
            append("；网络栈线索：").append(staticCandidates.networkClues.size)
            append("；DEX 类模型：").append(dexModel.entries.size)
            append("；名称归类线索：").append(dexModel.nameMappings.size)
            append("；Native 方法：").append(dexModel.entries.sumOf { entry -> entry.methods.count { it.native } })
            append("；风险规则：").append(staticCandidates.risks.size).append('\n')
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
                    "endpointCount" to JsonPrimitive(staticCandidates.endpoints.size),
                    "secretCount" to JsonPrimitive(staticCandidates.secrets.size),
                    "referenceCount" to JsonPrimitive(staticCandidates.references.size),
                    "relationCount" to JsonPrimitive(staticCandidates.relationGraph.edges.size),
                    "networkClueCount" to JsonPrimitive(staticCandidates.networkClues.size),
                    "classModelCount" to JsonPrimitive(dexModel.entries.size),
                    "nameMappingCount" to JsonPrimitive(dexModel.nameMappings.size),
                    "nativeMethodCount" to JsonPrimitive(dexModel.entries.sumOf { entry -> entry.methods.count { it.native } }),
                    "dexModelParseErrorCount" to JsonPrimitive(dexModel.parseErrors.size),
                    "riskCount" to JsonPrimitive(staticCandidates.risks.size)
                )
            )
        )
    }

    private data class StaticCandidates(
        val endpoints: List<EndpointCandidate>,
        val secrets: List<SecretCandidate>,
        val references: List<ReferenceCandidate>,
        val relationGraph: RelationGraph,
        val networkClues: List<NetworkStackClue>,
        val risks: List<RiskRule>
    )

    private fun extractStatic(manifest: ManifestSummary, strings: List<String>): StaticCandidates {
        val endpoints = EndpointExtractor.extractBaseUrls(strings) + EndpointExtractor.extractUrls(strings)
        val secrets = EndpointExtractor.extractSecrets(strings)
        val references = ReferenceExtractor.extract(strings)
        val relationGraph = RelationExtractor.extract(strings)
        val networkClues = NetworkStackClueExtractor.extract(strings)
        val risks = com.aicode.feature.reverse.analysis.SecurityRules.scanManifest(manifest) +
            com.aicode.feature.reverse.analysis.SecurityRules.scanStrings(strings)
        return StaticCandidates(endpoints, secrets, references, relationGraph, networkClues, risks)
    }
}
