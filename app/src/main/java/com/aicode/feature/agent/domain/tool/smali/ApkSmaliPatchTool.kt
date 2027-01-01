package com.aicode.feature.agent.domain.tool.smali

import com.aicode.feature.agent.domain.tool.AgentTool
import com.aicode.feature.agent.domain.tool.ParameterType
import com.aicode.feature.agent.domain.tool.ToolCapability
import com.aicode.feature.agent.domain.tool.ToolCatalogMetadata
import com.aicode.feature.agent.domain.tool.ToolParameter
import com.aicode.feature.agent.domain.tool.ToolPermissionPolicy
import com.aicode.feature.agent.domain.tool.ToolResult
import com.aicode.feature.smali.domain.SmaliErrorCode
import com.aicode.feature.smali.domain.SmaliPatchException
import com.aicode.feature.smali.domain.SmaliPatchRequest
import com.aicode.feature.smali.domain.SmaliPatcher
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import javax.inject.Inject

/**
 * 结构化 Agent 工具 `apk_smali_patch`：对单个 APK 做 smali 文本/方法替换，
 * 自动完成多 dex 定位、汇编校验、4 字节对齐重打包、v1+v2 签名与导出。
 *
 * 写操作（patch）走单次确认且不可记忆；inspect 只读。业务失败统一返回
 * [ToolResult.Error] 并带稳定错误码，成功结构化结果放在 [ToolResult.Success.data]。
 */
class ApkSmaliPatchTool @Inject constructor(
    private val patcher: SmaliPatcher
) : AgentTool() {

    override val name = "apk_smali_patch"

    override val description =
        "对单个已安装/已导出的 Android APK 做实验性 smali 文本补丁并导出修改版：" +
            "action=inspect 可按 className（com.foo.Bar 或 Lcom/foo/Bar;）或 smaliPath 列出方法、" +
            "分页并返回目标方法 smali 片段；action=patch 支持①oldText 唯一精确替换" +
            "（0 处 NO_MATCH、多处 AMBIGUOUS_MATCH）或②按 methodName(+methodSignature) 整体替换方法，" +
            "随后自动汇编、dex 校验、4 字节对齐重打包、v1+v2 签名并导出 patched-debug APK。" +
            "多 dex 时只改目标类所在 dex，其余条目原样保留。" +
            "不支持 AAB、split 合并、compact dex、native/.so 与 resources.arsc/AXML 编辑、" +
            "Flutter/IL2CPP、IR/CFG 可视化；遇到这些输入返回 UNSUPPORTED_INPUT 且不产出 APK。" +
            "输入可为 content:// URI 或应用工作区内路径；产物默认命名 <原名>-patched-debug.apk，" +
            "原 APK 备份在 filesDir/smali-patch/<sha256>/<时间戳>/original.apk。"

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

    override val metadata = ToolCatalogMetadata.metadataFor("apk_smali_patch")

    override val parameters: Map<String, ToolParameter> = mapOf(
        "action" to ToolParameter(
            name = "action",
            type = ParameterType.STRING,
            description = "inspect=列出类方法/取方法片段；patch=文本或方法替换并导出签名 APK",
            required = true,
            enum = listOf("inspect", "patch")
        ),
        "apk" to ToolParameter(
            name = "apk",
            type = ParameterType.STRING,
            description = "目标 APK：content:// URI（SAF/文件选择器）或应用工作区/私有目录内路径",
            required = true
        ),
        "className" to ToolParameter(
            name = "className",
            type = ParameterType.STRING,
            description = "类名，支持 com.foo.Bar 或 Lcom/foo/Bar; 形式；与 smaliPath 二选一",
            required = false
        ),
        "smaliPath" to ToolParameter(
            name = "smaliPath",
            type = ParameterType.STRING,
            description = "smali 相对路径，如 com/foo/Bar.smali；与 className 二选一",
            required = false
        ),
        "methodName" to ToolParameter(
            name = "methodName",
            type = ParameterType.STRING,
            description = "方法替换模式：方法名；重载时必须配合 methodSignature 消歧",
            required = false
        ),
        "methodSignature" to ToolParameter(
            name = "methodSignature",
            type = ParameterType.STRING,
            description = "完整方法描述符，如 (Landroid/view/View;)V；提供后必须精确匹配",
            required = false
        ),
        "oldText" to ToolParameter(
            name = "oldText",
            type = ParameterType.STRING,
            description = "文本替换模式：必须在目标 smali 中唯一精确匹配的原文",
            required = false
        ),
        "newText" to ToolParameter(
            name = "newText",
            type = ParameterType.STRING,
            description = "文本替换的新内容，或方法替换模式下的完整方法体/完整 .method 块",
            required = false
        ),
        "outputName" to ToolParameter(
            name = "outputName",
            type = ParameterType.STRING,
            description = "可选输出文件名（不含路径）；默认 <原名去扩展名>-patched-debug.apk，重名自动追加 (2)",
            required = false
        ),
        "limit" to ToolParameter(
            name = "limit",
            type = ParameterType.INTEGER,
            description = "inspect 分页大小，默认 50，最大 200",
            required = false
        ),
        "offset" to ToolParameter(
            name = "offset",
            type = ParameterType.INTEGER,
            description = "inspect 分页偏移，默认 0",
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
            SmaliPatchRequest(
                action = args.string("action").orEmpty(),
                apk = args.string("apk").orEmpty(),
                className = args.string("className"),
                smaliPath = args.string("smaliPath"),
                methodName = args.string("methodName"),
                methodSignature = args.string("methodSignature"),
                oldText = args.string("oldText"),
                newText = args.string("newText"),
                outputName = args.string("outputName"),
                limit = args.int("limit") ?: SmaliPatchRequest.DEFAULT_LIMIT,
                offset = args.int("offset") ?: 0,
                timeoutMs = args.int("timeoutMs")?.toLong() ?: SmaliPatchRequest.DEFAULT_TIMEOUT_MS
            )
        } catch (e: Throwable) {
            return ToolResult.Error("参数解析失败：${e.message}", code = SmaliErrorCode.BAD_ARGS)
        }

        return try {
            val outcome = patcher.execute(request)
            when {
                !outcome.ok -> ToolResult.Error(
                    outcome.message.ifBlank { SmaliErrorCode.suggestion(outcome.errorCode ?: "") },
                    code = outcome.errorCode ?: SmaliErrorCode.INTERNAL_ERROR
                )
                outcome.status == "partial" -> ToolResult.Partial(
                    outcome.toJson(),
                    message = outcome.message
                )
                else -> ToolResult.Success(outcome.toJson())
            }
        } catch (ce: CancellationException) {
            // 工具边界把协作式取消映射为稳定错误码；不产出任何 APK。
            ToolResult.Error(
                SmaliErrorCode.suggestion(SmaliErrorCode.CANCELLED),
                code = SmaliErrorCode.CANCELLED
            )
        } catch (e: SmaliPatchException) {
            ToolResult.Error(
                e.message ?: SmaliErrorCode.suggestion(e.code),
                code = e.code
            )
        } catch (e: Throwable) {
            ToolResult.Error(
                "内部错误：${e.message ?: e.javaClass.simpleName}",
                code = SmaliErrorCode.INTERNAL_ERROR
            )
        }
    }

    // 注意：oldText/newText 不能 trim——smali 文本替换是逐字符精确匹配，
    // 首尾缩进/换行都可能是匹配条件的一部分；仅空串/JSON null 视为缺失。
    private fun Map<String, JsonElement>.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotEmpty() }

    private fun Map<String, JsonElement>.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull
}
