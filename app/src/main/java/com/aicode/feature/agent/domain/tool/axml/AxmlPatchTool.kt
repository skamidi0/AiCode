package com.aicode.feature.agent.domain.tool.axml

import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.smali.domain.AxmlPatchRequest
import com.aicode.feature.smali.domain.AxmlPatcher
import com.aicode.feature.smali.domain.SmaliPatchException
import com.aicode.feature.smali.domain.axml.AxmlErrorCode
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import javax.inject.Inject

/**
 * 实验性 Agent 工具 `apk_axml_patch`：inspect 二进制 AndroidManifest.xml
 * （可扩展 `res/**/*.xml`）的节点/属性/文本/字符串值，并在严格边界内替换已有字符串池值，
 * 重编码为合法 AXML，复用一期保序重打包 + 删签名 + 4 字节对齐 + v1/v2 签名 + 导出链路。
 *
 * 写操作单次确认、不可记忆；inspect 只读。失败返回稳定错误码与机器可读 details，
 * 且不产出半截 APK。
 */
class AxmlPatchTool @Inject constructor(
    private val patcher: AxmlPatcher
) : AgentTool() {

    override val name = "apk_axml_patch"

    override val description =
        "实验性二进制 AXML 字符串/属性值编辑（二期）：action=inspect 可列出 APK 内 " +
            "AndroidManifest.xml 与 res/**/*.xml 的节点路径、属性名/值/字符串索引、文本段；" +
            "action=patch 仅能在不改变字符串池结构、资源 ID 与节点结构的前提下，" +
            "把已有字符串池值替换为新值（优先等长就地写，必要时按原顺序/索引重建字符串池），" +
            "随后重编码为合法 AXML，并复用一期链路：仅替换目标 ZIP 条目、保序重打包、" +
            "删除旧签名、STORED 4 字节对齐、v1/v2 签名并导出 -axml-debug.apk。" +
            "定位支持唯一 oldValue，或 nodePath + attrName/attrIndex/textIndex/stringIndex；" +
            "0 处匹配返回 NO_MATCH，多处且定位不足返回 AMBIGUOUS_MATCH。" +
            "明确不支持：新增 resource ID/节点/属性/字符串索引/资源文件、resources.arsc 编辑、" +
            "主题/资源引用重映射、整数/布尔/引用类型属性、元素名/属性名/命名空间等结构串；" +
            "遇到这些需求返回 NOT_SUPPORTED/UNSUPPORTED_INPUT 且不产出 APK。" +
            "输入可为 content:// URI 或应用工作区路径；默认仅 debug、不触发 R8；" +
            "原 APK 备份在 filesDir/axml-patch/<sha256>/<时间戳>/original.apk。"

    override val permissionPolicy = ToolPermissionPolicy.ASK

    override val capabilities: Set<ToolCapability> =
        setOf(ToolCapability.WRITE_WORKSPACE, ToolCapability.MODIFY_APK)

    override fun effectiveCapabilities(args: Map<String, JsonElement>): Set<ToolCapability> {
        val action = args.string("action")?.lowercase()
        return if (action == "inspect") {
            setOf(ToolCapability.READ_WORKSPACE)
        } else {
            setOf(ToolCapability.WRITE_WORKSPACE, ToolCapability.MODIFY_APK)
        }
    }

    override val metadata = ToolCatalogMetadata.metadataFor("apk_axml_patch")

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "inspect=列出 AXML 条目/节点/属性/文本；patch=替换已有字符串值并重编码签名导出",
            required = true,
            enum = listOf("inspect", "patch")
        ),
        "apk" to ToolParameter(
            name = "apk",
            type = ParameterType.STRING,
            description = "目标 APK：content:// URI（SAF/文件选择器）或应用工作区/私有目录内路径",
            required = true
        ),
        "entry" to ToolParameter(
            name = "entry",
            type = ParameterType.STRING,
            description = "ZIP 内 AXML 条目名；默认 AndroidManifest.xml，也允许 res/**/*.xml；" +
                "resources.arsc 与其它非 XML 条目会被拒绝",
            required = false
        ),
        "nodePath" to ToolParameter(
            name = "nodePath",
            type = ParameterType.STRING,
            description = "规范节点路径，如 manifest/application/activity[1]（同名兄弟带 [序号]）；" +
                "可由 inspect 结果直接复制",
            required = false
        ),
        "attrName" to ToolParameter(
            name = "attrName",
            type = ParameterType.STRING,
            description = "属性名（可带命名空间前缀，如 android:label）；与 nodePath/attrIndex 配合定位",
            required = false
        ),
        "attrIndex" to ToolParameter(
            name = "attrIndex",
            type = ParameterType.INTEGER,
            description = "节点内属性序号（inspect 的 attrIndex）；与 attrName 二选一，同名多属性时优先用它",
            required = false
        ),
        "textIndex" to ToolParameter(
            name = "textIndex",
            type = ParameterType.INTEGER,
            description = "文本段（CDATA）在节点内的序号；用于修改元素文本",
            required = false
        ),
        "stringIndex" to ToolParameter(
            name = "stringIndex",
            type = ParameterType.INTEGER,
            description = "直接指定字符串池索引（仅可编辑的属性值/文本）；结构串/非字符串类型会被拒绝",
            required = false
        ),
        "oldValue" to ToolParameter(
            name = "oldValue",
            type = ParameterType.STRING,
            description = "唯一匹配的当前字符串值；匹配 0 处 NO_MATCH，多处且无足够定位 AMBIGUOUS_MATCH。" +
                "与 nodePath 等定位器同时提供时会做一致性校验",
            required = false
        ),
        "newValue" to ToolParameter(
            name = "newValue",
            type = ParameterType.STRING,
            description = "替换后的新字符串值（允许空字符串）；不得改变字符串数量/顺序/资源 ID/节点结构",
            required = false
        ),
        "outputName" to ToolParameter(
            name = "outputName",
            type = ParameterType.STRING,
            description = "可选输出文件名（不含路径）；默认 <原名去扩展名>-axml-debug.apk，重名自动追加 (2)",
            required = false
        ),
        "limit" to ToolParameter(
            name = "limit",
            type = ParameterType.INTEGER,
            description = "inspect 节点分页大小，默认 50，最大 200",
            required = false
        ),
        "offset" to ToolParameter(
            name = "offset",
            type = ParameterType.INTEGER,
            description = "inspect 节点分页偏移，默认 0",
            required = false
        ),
        "timeoutMs" to ToolParameter(
            name = "timeoutMs",
            type = ParameterType.INTEGER,
            description = "超时毫秒，默认 120000，范围 1000~300000；超时返回 TIMEOUT",
            required = false
        )
    )

    override suspend fun execute(args: Map<String, JsonElement>): ToolResult {
        val request = try {
            AxmlPatchRequest(
                action = args.string("action").orEmpty(),
                apkPath = args.string("apk").orEmpty(),
                entry = args.string("entry"),
                nodePath = args.string("nodePath"),
                attrName = args.string("attrName"),
                attrIndex = args.int("attrIndex"),
                textIndex = args.int("textIndex"),
                stringIndex = args.int("stringIndex"),
                oldValue = args.string("oldValue"),
                newValue = args.rawString("newValue"),
                outputName = args.string("outputName"),
                limit = args.int("limit"),
                offset = args.int("offset"),
                timeoutMs = args.int("timeoutMs")?.toLong()
            )
        } catch (e: Throwable) {
            return ToolResult.Error("参数解析失败：${e.message}", code = AxmlErrorCode.BAD_ARGS)
        }

        // 工具层必填校验：避免无效请求进入 patcher（单测用“调用即失败”的 fake 也能稳定返回 BAD_ARGS）。
        if (request.action !in setOf("inspect", "patch") || request.apkPath.isBlank()) {
            return ToolResult.Error(
                AxmlErrorCode.suggestion(AxmlErrorCode.BAD_ARGS),
                code = AxmlErrorCode.BAD_ARGS
            )
        }

        return try {
            val outcome = patcher.execute(request)
            when {
                outcome.success -> ToolResult.Success(outcome.toJson())
                else -> {
                    val errorMessage = outcome.message?.takeIf { it.isNotBlank() }
                        ?: AxmlErrorCode.suggestion(outcome.code ?: AxmlErrorCode.INTERNAL_ERROR)
                    ToolResult.Error(
                        errorMessage,
                        code = outcome.code ?: AxmlErrorCode.INTERNAL_ERROR,
                        details = outcome.details.toJsonElement()
                    )
                }
            }
        } catch (ce: CancellationException) {
            ToolResult.Error(
                AxmlErrorCode.suggestion(AxmlErrorCode.CANCELLED),
                code = AxmlErrorCode.CANCELLED
            )
        } catch (e: SmaliPatchException) {
            ToolResult.Error(
                e.message ?: AxmlErrorCode.suggestion(e.code),
                code = e.code,
                details = e.details.toJsonElement()
            )
        } catch (e: Throwable) {
            ToolResult.Error(
                "内部错误：${e.message ?: e.javaClass.simpleName}",
                code = AxmlErrorCode.INTERNAL_ERROR
            )
        }
    }

    private fun Map<String, JsonElement>.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    /** 与 [string] 不同：允许显式空字符串（newValue="" 是合法替换），仅 JSON null/缺失视为 null。 */
    private fun Map<String, JsonElement>.rawString(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun Map<String, JsonElement>.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun Map<String, String>.toJsonElement(): JsonObject? =
        if (isEmpty()) null else buildJsonObject {
            forEach { (k, v) -> put(k, JsonPrimitive(v)) }
        }
}
