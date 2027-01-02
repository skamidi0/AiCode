package com.aicode.feature.yucapture.domain

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 仅解析用户主动导入的 HAR 1.2 / 记录 JSON，用于 YuCapture 未运行或 MCP 不可达时的离线兜底。
 * 不读取上游源码，不复制其解析器；这里只产出 AI 可消费的脱敏摘要。
 */
object YuCaptureImportParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun parse(text: String, sourceName: String): YuCaptureImportResult {
        val root = runCatching { json.parseToJsonElement(text) }.getOrElse {
            throw YuCaptureException(YuCaptureErrorCode.IMPORT_FAILED, "文件不是有效的 JSON：${it.message}")
        }
        val entries = when (root) {
            is JsonObject -> (root["log"] as? JsonObject)?.get("entries") as? JsonArray
            is JsonArray -> root
            else -> null
        } ?: throw YuCaptureException(YuCaptureErrorCode.IMPORT_FAILED, "未找到 HAR log.entries 或 JSON 记录数组")

        val records = entries.mapIndexedNotNull { index, element ->
            val obj = element as? JsonObject ?: return@mapIndexedNotNull null
            val request = obj["request"] as? JsonObject
            val response = obj["response"] as? JsonObject
            val url = string(request, "url") ?: string(obj, "url").orEmpty()
            if (url.isBlank()) return@mapIndexedNotNull null
            YuCaptureRecordSummary(
                id = long(obj, "id") ?: index.toLong(),
                method = (string(request, "method") ?: string(obj, "method") ?: "GET").uppercase(),
                url = maskSensitive(url),
                host = hostOf(url) ?: string(obj, "host").orEmpty(),
                status = int(response, "status") ?: int(obj, "statusCode") ?: 0,
                state = string(response, "statusText") ?: string(obj, "state").orEmpty(),
                app = string(obj, "appName").orEmpty(),
                appId = string(obj, "appId").orEmpty(),
                type = string(obj, "type").orEmpty(),
                contentType = contentType(response),
                protocol = string(obj, "protocol").orEmpty(),
                durationMs = long(obj, "durationMs") ?: 0L,
                reqBodyBytes = long(obj, "reqBodyBytes") ?: 0L,
                respBodyBytes = long(obj, "respBodyBytes") ?: 0L,
                reqBodyTruncated = bool(obj, "reqBodyTruncated") ?: false,
                respBodyTruncated = bool(obj, "respBodyTruncated") ?: false,
                note = maskSensitive(string(obj, "note").orEmpty()),
                source = "import"
            )
        }
        if (records.isEmpty()) {
            throw YuCaptureException(YuCaptureErrorCode.IMPORT_FAILED, "文件中没有可展示的请求记录")
        }
        return YuCaptureImportResult(records, sourceName, if (text.trimStart().startsWith("{")) "HAR/JSON" else "JSON")
    }

    private fun contentType(response: JsonObject?): String {
        val headers = response?.get("headers") as? JsonArray ?: return ""
        return headers.firstNotNullOfOrNull { header ->
            val obj = header as? JsonObject ?: return@firstNotNullOfOrNull null
            if (string(obj, "name").equals("content-type", ignoreCase = true)) {
                string(obj, "value")
            } else null
        }.orEmpty()
    }

    private fun hostOf(url: String): String = runCatching {
        val withoutScheme = url.substringAfter("://", "")
        withoutScheme.substringBefore('/').substringBefore(':')
    }.getOrDefault("")

    private fun string(obj: JsonObject?, key: String): String? =
        (obj?.get(key) as? JsonPrimitive)?.contentOrNull

    private fun int(obj: JsonObject?, key: String): Int? =
        (obj?.get(key) as? JsonPrimitive)?.intOrNull

    private fun long(obj: JsonObject?, key: String): Long? =
        (obj?.get(key) as? JsonPrimitive)?.longOrNull

    private fun bool(obj: JsonObject?, key: String): Boolean? =
        (obj?.get(key) as? JsonPrimitive)?.booleanOrNull

    internal fun maskSensitive(value: String): String = SENSITIVE_QUERY.replace(value) { match ->
        "${match.groupValues[1]}***"
    }

    private val SENSITIVE_QUERY =
        Regex("(?i)([?&](?:token|access_token|api_key|apikey|secret|password|passwd|pwd|authorization)=)[^&\\s\"']*")
}
