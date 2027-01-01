package com.aicode.feature.smali.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.File

/**
 * smali 文本补丁一期的稳定错误码（与 Agent 工具契约一致）。
 *
 * 任何失败都不得返回 ok=true 或伪造 outputApk；错误经 [com.aicode.feature.agent.domain.tool.ToolResult.Error]
 * 的 code 字段透传，结构化细节放在 message / 日志中。
 */
object SmaliErrorCode {
    const val APK_NOT_FOUND = "APK_NOT_FOUND"
    const val UNSUPPORTED_INPUT = "UNSUPPORTED_INPUT"
    const val APK_READ_FAILED = "APK_READ_FAILED"
    const val CLASS_NOT_FOUND = "CLASS_NOT_FOUND"
    const val METHOD_NOT_FOUND = "METHOD_NOT_FOUND"
    const val NO_MATCH = "NO_MATCH"
    const val AMBIGUOUS_MATCH = "AMBIGUOUS_MATCH"
    const val AMBIGUOUS_METHOD = "AMBIGUOUS_METHOD"
    const val BAD_SMALI = "BAD_SMALI"
    const val ASSEMBLE_FAILED = "ASSEMBLE_FAILED"
    const val DEX_VERIFY_FAILED = "DEX_VERIFY_FAILED"
    const val REPACK_FAILED = "REPACK_FAILED"
    const val SIGN_FAILED = "SIGN_FAILED"
    const val SIGN_VERIFY_FAILED = "SIGN_VERIFY_FAILED"
    const val ALIGN_FAILED = "ALIGN_FAILED"
    const val EXPORT_FAILED = "EXPORT_FAILED"
    const val PATH_ESCAPE = "PATH_ESCAPE"
    const val URI_FORBIDDEN = "URI_FORBIDDEN"
    const val CANCELLED = "CANCELLED"
    const val TIMEOUT = "TIMEOUT"
    const val PERMISSION_DENIED = "PERMISSION_DENIED"
    const val INTERNAL_ERROR = "INTERNAL_ERROR"
    const val BAD_ARGS = "BAD_ARGS"

    /** 面向模型/用户的中文建议，按错误码索引。 */
    fun suggestion(code: String): String = when (code) {
        APK_NOT_FOUND -> "APK 不存在或当前应用无权读取。请通过系统文件选择器（SAF）选择文件，或把 APK 复制到应用工作区后重试。"
        UNSUPPORTED_INPUT -> "一期仅支持单包、非 compact-dex 的普通 APK；AAB、split 分包、native/.so 补丁、resources.arsc/AXML 编辑暂不支持。请选择 base APK 且确认无 split 依赖，或改用容器 CLI 后端（规划中）。"
        APK_READ_FAILED -> "文件不是有效 ZIP/APK 或已损坏，请重新导出/下载后再试。"
        CLASS_NOT_FOUND -> "未在目标 dex 中找到该类。请确认类名（com.foo.Bar 或 Lcom/foo/Bar;）与 dex 位置；多 dex 场景工具会自动遍历全部 classesN.dex。"
        METHOD_NOT_FOUND -> "未找到指定方法。请用 inspect 动作列出该类方法及签名后重试。"
        NO_MATCH -> "oldText 在目标 smali 中没有匹配。请先用 inspect 查看方法体原文，注意缩进、换行与寄存器名必须完全一致。"
        AMBIGUOUS_MATCH -> "oldText 匹配到多处，已中止且未产出 APK。请补充更多上下文使匹配唯一。"
        AMBIGUOUS_METHOD -> "方法名对应多个签名，请同时提供 methodSignature（如 (I)V）消歧。"
        BAD_SMALI -> "提交的 smali 存在语法/语义错误，汇编器拒绝了该输入；未产出 APK，请按行号修正后重试。"
        ASSEMBLE_FAILED -> "smali 汇编失败；未产出半截 APK，临时产物已清理。"
        DEX_VERIFY_FAILED -> "汇编产物 DEX 校验和/签名或结构校验失败，已中止。"
        REPACK_FAILED -> "重打包失败（读取原 APK 条目或写入新 ZIP 时出错）；未产出 APK。"
        SIGN_FAILED -> "签名失败（本机密钥或 apksig 异常）；未产出 APK。"
        SIGN_VERIFY_FAILED -> "签名后自检未通过（v1/v2 均无法验证或产物被篡改）；未产出 APK。"
        ALIGN_FAILED -> "ZIP 对齐打包失败；未产出 APK。"
        EXPORT_FAILED -> "导出到 Downloads/分享目录失败；私有工作目录中的产物可能仍存在，可重试导出或通过 FileProvider 分享。"
        PATH_ESCAPE -> "路径越界：拒绝 ..、绝对路径逃逸或工作/导出根目录之外的文件操作。请使用文件选择器授权，或把文件放入应用工作区。"
        URI_FORBIDDEN -> "content:// 授权被拒绝或该 Provider 不允许读取。请重新通过系统文件选择器选择，或复制到工作区后再传路径。"
        CANCELLED -> "任务已被取消，临时文件已清理，原 APK 备份保留。"
        TIMEOUT -> "超过等待时间仍未完成，已取消并清理临时产物。可增大 timeoutMs 或在更小的 APK 上重试。"
        PERMISSION_DENIED -> "当前应用无权读取该文件。请通过 SAF 选择器授权，或复制到应用私有目录/工作区。"
        else -> "内部错误，请重试；如持续失败请保留日志与原 APK 备份反馈。"
    }
}

/** 带稳定错误码的领域异常；[details] 可携带匹配次数、类名、smali 行号等机器可读信息。 */
class SmaliPatchException(
    val code: String,
    message: String,
    val details: Map<String, String> = emptyMap()
) : Exception(message)

/** 一次补丁/检查请求（结构化参数，不做 shell 拼接）。 */
data class SmaliPatchRequest(
    val action: String,
    val apk: String,
    val className: String? = null,
    val smaliPath: String? = null,
    val methodName: String? = null,
    val methodSignature: String? = null,
    val oldText: String? = null,
    val newText: String? = null,
    val outputName: String? = null,
    val limit: Int = DEFAULT_LIMIT,
    val offset: Int = 0,
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS
) {
    companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val MAX_TIMEOUT_MS = 300_000L
    }
}

/** inspect 分页中的单个方法。 */
data class SmaliMethodInfo(
    val name: String,
    val signature: String,
    val returnType: String,
    val parameters: List<String>,
    /** 仅当请求指定 methodName 时返回该方法的完整 smali 文本块。 */
    val snippet: String? = null
)

/** inspect 动作的结构化结果（放入 JSON 的 data 字段）。 */
data class SmaliInspectResult(
    val dexName: String,
    val className: String,
    val smaliPath: String,
    val total: Int,
    val limit: Int,
    val offset: Int,
    val methods: List<SmaliMethodInfo>,
    /** 当请求带 methodName 时，目标方法的完整 smali 文本块（可能不在当前分页内）。 */
    val snippet: String? = null,
    val snippetMethod: String? = null,
    val snippetSignature: String? = null
)

/** 引擎执行结果。失败时 [outputApk]/[outputUri]/[sha256] 必须为 null（导出失败的内部路径除外，见 [partial]）。 */
data class SmaliPatchOutcome(
    val ok: Boolean,
    val status: String,
    val action: String,
    val outputApk: File? = null,
    val outputUri: String? = null,
    val sha256: String? = null,
    val packageName: String? = null,
    val versionName: String? = null,
    val changedFiles: List<String> = emptyList(),
    val warnings: List<String> = emptyList(),
    val errorCode: String? = null,
    val message: String = "",
    val inspect: SmaliInspectResult? = null,
    /** 补丁阶段的附加机器信息（匹配次数、汇编 dex 大小等）。 */
    val patchMeta: Map<String, String> = emptyMap()
) {
    fun toJson(): JsonObject {
        val data = LinkedHashMap<String, JsonElement>()
        if (inspect != null) {
            data["dex"] = JsonPrimitive(inspect.dexName)
            data["className"] = JsonPrimitive(inspect.className)
            data["smaliPath"] = JsonPrimitive(inspect.smaliPath)
            data["total"] = JsonPrimitive(inspect.total)
            data["limit"] = JsonPrimitive(inspect.limit)
            data["offset"] = JsonPrimitive(inspect.offset)
            data["methods"] = JsonArray(inspect.methods.map { m ->
                JsonObject(
                    linkedMapOf(
                        "name" to JsonPrimitive(m.name),
                        "signature" to JsonPrimitive(m.signature),
                        "returnType" to JsonPrimitive(m.returnType),
                        "parameters" to JsonArray(m.parameters.map { JsonPrimitive(it) }),
                        "smali" to (m.snippet?.let { JsonPrimitive(it) } ?: JsonNull)
                    )
                )
            })
            data["snippet"] = inspect.snippet?.let { JsonPrimitive(it) } ?: JsonNull
            data["snippetMethod"] = inspect.snippetMethod?.let { JsonPrimitive(it) } ?: JsonNull
            data["snippetSignature"] = inspect.snippetSignature?.let { JsonPrimitive(it) } ?: JsonNull
        }
        patchMeta.forEach { (k, v) -> data[k] = JsonPrimitive(v) }

        return JsonObject(
            linkedMapOf(
                "ok" to JsonPrimitive(ok),
                "status" to JsonPrimitive(status),
                "action" to JsonPrimitive(action),
                "outputApk" to (outputApk?.absolutePath?.let { JsonPrimitive(it) } ?: JsonNull),
                "outputUri" to (outputUri?.let { JsonPrimitive(it) } ?: JsonNull),
                "sha256" to (sha256?.let { JsonPrimitive(it) } ?: JsonNull),
                "packageName" to (packageName?.let { JsonPrimitive(it) } ?: JsonNull),
                "versionName" to (versionName?.let { JsonPrimitive(it) } ?: JsonNull),
                "changedFiles" to JsonArray(changedFiles.map { JsonPrimitive(it) }),
                "warnings" to JsonArray(warnings.map { JsonPrimitive(it) }),
                "errorCode" to (errorCode?.let { JsonPrimitive(it) } ?: JsonNull),
                "message" to JsonPrimitive(message),
                "data" to JsonObject(data)
            )
        )
    }

    companion object {
        fun success(
            action: String,
            outputApk: File?,
            outputUri: String?,
            sha256: String?,
            packageName: String?,
            versionName: String?,
            changedFiles: List<String>,
            warnings: List<String>,
            message: String,
            patchMeta: Map<String, String> = emptyMap()
        ) = SmaliPatchOutcome(
            ok = true, status = "success", action = action,
            outputApk = outputApk, outputUri = outputUri, sha256 = sha256,
            packageName = packageName, versionName = versionName,
            changedFiles = changedFiles, warnings = warnings,
            message = message, patchMeta = patchMeta
        )

        fun inspect(action: String, inspect: SmaliInspectResult, warnings: List<String> = emptyList()) =
            SmaliPatchOutcome(
                ok = true, status = "success", action = action,
                warnings = warnings, message = "inspect 完成", inspect = inspect
            )

        fun failed(
            action: String,
            code: String,
            message: String,
            warnings: List<String> = emptyList(),
            changedFiles: List<String> = emptyList()
        ) = SmaliPatchOutcome(
            ok = false, status = "failed", action = action,
            changedFiles = changedFiles, warnings = warnings,
            errorCode = code, message = message
        )

        fun cancelled(action: String, timeout: Boolean = false) = SmaliPatchOutcome(
            ok = false,
            status = if (timeout) "cancelled" else "cancelled",
            action = action,
            errorCode = if (timeout) SmaliErrorCode.TIMEOUT else SmaliErrorCode.CANCELLED,
            message = if (timeout) SmaliErrorCode.suggestion(SmaliErrorCode.TIMEOUT)
            else SmaliErrorCode.suggestion(SmaliErrorCode.CANCELLED)
        )
    }
}
