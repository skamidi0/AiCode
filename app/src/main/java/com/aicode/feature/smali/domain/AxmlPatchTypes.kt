package com.aicode.feature.smali.domain

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 实验性二进制 AXML 字符串/属性值编辑（二期）的请求、检视结果与编排结果。
 *
 * 与一期 [SmaliPatchTypes] 保持同一套错误码/详情/导出语义；JSON 契约见
 * `verify-out/axml-patch-phase2.md` 与 `verify-out/axml-tool-contract.json`。
 */
data class AxmlPatchRequest(
    val action: String, // inspect | patch
    val apkPath: String,
    val entry: String? = null,
    val nodePath: String? = null,
    val attrName: String? = null,
    val attrIndex: Int? = null,
    val textIndex: Int? = null,
    val stringIndex: Int? = null,
    val oldValue: String? = null,
    val newValue: String? = null,
    val outputName: String? = null,
    val limit: Int? = null,
    val offset: Int? = null,
    val timeoutMs: Long? = null
) {
    val isPatch: Boolean get() = action == "patch"
    val isInspect: Boolean get() = action == "inspect"

    companion object {
        const val DEFAULT_LIMIT = 50
        const val MAX_LIMIT = 200
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val MAX_TIMEOUT_MS = 300_000L
    }
}

data class AxmlAttributeView(
    val attrIndex: Int,
    val name: String?,
    val prefix: String?,
    val namespace: String?,
    val value: String?,
    val stringIndex: Int?,
    val valueType: Int,
    val valueTypeName: String,
    val editable: Boolean,
    val blockedReason: String?
)

data class AxmlTextView(
    val textIndex: Int,
    val value: String,
    val stringIndex: Int,
    val editable: Boolean
)

data class AxmlNodeView(
    val nodeIndex: Int,
    val path: String,
    val tag: String,
    val depth: Int,
    val namespace: String?,
    val attributes: List<AxmlAttributeView>,
    val texts: List<AxmlTextView>
)

data class AxmlEntryView(
    val name: String,
    val size: Long,
    val stringCount: Int?,
    val utf8: Boolean?,
    val binary: Boolean
)

data class AxmlInspectResult(
    val entry: String,
    val entries: List<AxmlEntryView>,
    val stringCount: Int,
    val utf8: Boolean,
    val totalNodes: Int,
    val limit: Int,
    val offset: Int,
    val nodes: List<AxmlNodeView>,
    val truncated: Boolean
)

data class AxmlPatchOutcome(
    val action: String,
    val success: Boolean,
    val code: String? = null,
    val message: String? = null,
    val details: Map<String, String> = emptyMap(),
    val apkPath: String? = null,
    val outputApk: String? = null,
    val outputUri: String? = null,
    val sha256: String? = null,
    val entry: String? = null,
    val nodePath: String? = null,
    val stringIndex: Int? = null,
    val replacedSlots: Int = 0,
    val sharedStringIndex: Boolean = false,
    val originalSize: Long = 0,
    val patchedSize: Long = 0,
    val outputSize: Long = 0,
    val outputBackup: String? = null,
    val inspect: AxmlInspectResult? = null,
    val cancelled: Boolean = false,
    val timeout: Boolean = false,
    val elapsedMs: Long = 0,
    val warnings: List<String> = emptyList()
) {
    fun toJson(): JsonObject = buildJsonObject {
        put("success", success)
        put("action", action)
        code?.let { put("code", it) }
        message?.let { put("message", it) }
        if (details.isNotEmpty()) {
            put("details", buildJsonObject {
                details.forEach { (k, v) -> put(k, v) }
            })
        }
        apkPath?.let { put("apkPath", it) }
        outputApk?.let { put("outputApk", it) }
        outputUri?.let { put("outputUri", it) }
        sha256?.let { put("sha256", it) }
        entry?.let { put("entry", it) }
        nodePath?.let { put("nodePath", it) }
        stringIndex?.let { put("stringIndex", it) }
        put("replacedSlots", replacedSlots)
        put("sharedStringIndex", sharedStringIndex)
        put("originalSize", originalSize)
        put("patchedSize", patchedSize)
        put("outputSize", outputSize)
        outputBackup?.let { put("outputBackup", it) }
        put("cancelled", cancelled)
        put("timeout", timeout)
        put("elapsedMs", elapsedMs)
        if (warnings.isNotEmpty()) {
            put("warnings", buildJsonArray { warnings.forEach { add(JsonPrimitive(it)) } })
        }
        inspect?.let { put("inspect", it.toJson()) }
    }
}

fun AxmlInspectResult.toJson(): JsonObject = buildJsonObject {
    put("entry", entry)
    put("stringCount", stringCount)
    put("utf8", utf8)
    put("totalNodes", totalNodes)
    put("limit", limit)
    put("offset", offset)
    put("truncated", truncated)
    put("entries", buildJsonArray {
        entries.forEach { e ->
            add(buildJsonObject {
                put("name", e.name)
                put("size", e.size)
                e.stringCount?.let { put("stringCount", it) }
                e.utf8?.let { put("utf8", it) }
                put("binary", e.binary)
            })
        }
    })
    put("nodes", buildJsonArray {
        nodes.forEach { n ->
            add(buildJsonObject {
                put("nodeIndex", n.nodeIndex)
                put("path", n.path)
                put("tag", n.tag)
                put("depth", n.depth)
                n.namespace?.let { put("namespace", it) }
                put("attributes", buildJsonArray {
                    n.attributes.forEach { a ->
                        add(buildJsonObject {
                            put("attrIndex", a.attrIndex)
                            a.name?.let { put("name", it) }
                            a.prefix?.let { put("prefix", it) }
                            a.namespace?.let { put("namespace", it) }
                            a.value?.let { put("value", it) }
                            a.stringIndex?.let { put("stringIndex", it) }
                            put("valueType", a.valueType)
                            put("valueTypeName", a.valueTypeName)
                            put("editable", a.editable)
                            a.blockedReason?.let { put("blockedReason", it) }
                        })
                    }
                })
                put("texts", buildJsonArray {
                    n.texts.forEach { t ->
                        add(buildJsonObject {
                            put("textIndex", t.textIndex)
                            put("value", t.value)
                            put("stringIndex", t.stringIndex)
                            put("editable", t.editable)
                        })
                    }
                })
            })
        }
    })
}

/** 把引擎异常映射为稳定结果（不包含半截 APK 路径）。 */
fun axmlFailure(
    action: String,
    code: String,
    message: String,
    details: Map<String, String> = emptyMap(),
    elapsedMs: Long = 0,
    timeout: Boolean = false,
    cancelled: Boolean = false
): AxmlPatchOutcome = AxmlPatchOutcome(
    action = action,
    success = false,
    code = code,
    message = message,
    details = details,
    elapsedMs = elapsedMs,
    timeout = timeout,
    cancelled = cancelled
)
