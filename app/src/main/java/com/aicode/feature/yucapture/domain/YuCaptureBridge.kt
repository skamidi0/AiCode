package com.aicode.feature.yucapture.domain

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class YuCaptureBridge @Inject constructor(
    private val packageProbe: YuCapturePackageProbe,
    private val transport: YuCaptureTransport,
    private val configStore: YuCaptureConfigStore
) {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    fun currentConfig(): YuCaptureConfig = configStore.current()

    fun updateConfig(baseUrl: String, token: String, lanConfirmed: Boolean): YuCaptureResult<YuCaptureConfig> {
        val normalized = normalizeBaseUrl(baseUrl)
        if (normalized == null) {
            return YuCaptureResult.failure(
                YuCaptureErrorCode.INVALID_ARGUMENT,
                "请输入合法的 http(s) 地址，例如 http://127.0.0.1:18765"
            )
        }
        val loopback = isLoopback(normalized)
        if (!loopback && !lanConfirmed) {
            return YuCaptureResult.failure(
                YuCaptureErrorCode.INVALID_ARGUMENT,
                "非本机地址会把抓包服务暴露到网络；请确认风险后勾选安全提示。"
            )
        }
        if (!loopback && token.isBlank()) {
            return YuCaptureResult.failure(
                YuCaptureErrorCode.PERMISSION_DENIED,
                "局域网模式建议配置 YuCapture MCP token；未配置 token 时写操作会被上游拒绝。"
            )
        }
        val config = YuCaptureConfig(normalized, token.trim(), lanConfirmed)
        return runCatching { configStore.save(config) }
            .map { YuCaptureResult.success(config, "配置已保存") }
            .getOrElse {
                YuCaptureResult.failure(
                    YuCaptureErrorCode.INVALID_ARGUMENT,
                    "配置保存失败：${it.message ?: "本地安全存储不可用"}"
                )
            }
    }

    suspend fun status(): YuCaptureResult<YuCaptureStatus> = callSafely {
        if (!packageProbe.isInstalled()) {
            return@callSafely YuCaptureResult.failure(
                YuCaptureErrorCode.NOT_INSTALLED,
                "未检测到 YuCapture 伴侣应用。可打开发布页安装；AiCode 不会内置或复制其 APK。"
            )
        }
        val raw = transport.callTool("status", JsonObject(emptyMap()))
        val obj = parseObject(raw)
        YuCaptureResult.success(
            YuCaptureStatus(
                installed = true,
                serviceReachable = true,
                capturing = obj.bool("capturing") ?: false,
                paused = obj.bool("paused") ?: false,
                recordCount = obj.int("records") ?: 0,
                mode = obj.string("mode").orEmpty(),
                proxyPort = obj.int("proxyPort") ?: 0,
                boundPort = obj.int("boundPort") ?: 0,
                mcpPort = obj.int("mcpPort") ?: 0,
                rawJson = raw
            ),
            "YuCapture 状态已读取"
        )
    }

    suspend fun startCapture(): YuCaptureResult<String> = writeAction("start_capture")

    suspend fun stopCapture(): YuCaptureResult<String> = writeAction("stop_capture")

    suspend fun records(query: YuCaptureQuery): YuCaptureResult<List<YuCaptureRecordSummary>> = callSafely {
        if (!packageProbe.isInstalled()) {
            return@callSafely YuCaptureResult.failure(
                YuCaptureErrorCode.NOT_INSTALLED,
                "未检测到 YuCapture 伴侣应用。"
            )
        }
        val validation = validateQuery(query)
        if (validation != null) {
            return@callSafely YuCaptureResult.failure(YuCaptureErrorCode.INVALID_ARGUMENT, validation)
        }
        val args = buildJsonObject {
            query.keyword.takeIf { it.isNotBlank() }?.let { put("q", JsonPrimitive(it.trim())) }
            query.method.takeIf { it.isNotBlank() }?.let { put("method", JsonPrimitive(it.trim().uppercase())) }
            query.host.takeIf { it.isNotBlank() }?.let { put("host", JsonPrimitive(it.trim())) }
            query.status?.let { put("status", JsonPrimitive(it)) }
            put("limit", JsonPrimitive(query.limit.coerceIn(1, 50)))
        }
        val raw = transport.callTool("list_records", args)
        val obj = parseObject(raw)
        val array = obj["records"] as? JsonArray ?: JsonArray(emptyList())
        val records = array.mapNotNull { element ->
            val item = element as? JsonObject ?: return@mapNotNull null
            mapRecord(item, "remote")
        }
        YuCaptureResult.success(records, "已读取 ${records.size} 条脱敏摘要")
    }

    suspend fun recordDetail(id: Long): YuCaptureResult<String> = callSafely {
        if (id <= 0) {
            return@callSafely YuCaptureResult.failure(YuCaptureErrorCode.INVALID_ARGUMENT, "记录 id 必须为正整数")
        }
        val raw = transport.callTool(
            "get_record",
            buildJsonObject { put("id", JsonPrimitive(id)) }
        )
        YuCaptureResult.success(raw, "记录详情已读取")
    }

    suspend fun exportHar(limit: Int = 200): YuCaptureResult<String> = callSafely {
        val safeLimit = limit.coerceIn(1, 1000)
        val raw = transport.callTool(
            "export_har",
            buildJsonObject { put("limit", JsonPrimitive(safeLimit)) }
        )
        if (raw.isBlank() || !raw.trimStart().startsWith("{")) {
            return@callSafely YuCaptureResult.failure(YuCaptureErrorCode.EXPORT_FAILED, "YuCapture 未返回 HAR 内容")
        }
        YuCaptureResult.success(raw, "HAR 已生成")
    }

    fun importRecords(text: String, sourceName: String): YuCaptureResult<YuCaptureImportResult> = try {
        YuCaptureResult.success(YuCaptureImportParser.parse(text, sourceName), "已导入本地抓包文件摘要")
    } catch (e: YuCaptureException) {
        YuCaptureResult.failure(e.code, e.message.orEmpty(), e.details)
    } catch (e: Exception) {
        YuCaptureResult.failure(YuCaptureErrorCode.IMPORT_FAILED, e.message ?: "导入失败")
    }

    fun openCompanion(): Boolean = packageProbe.openCompanion()
    fun openInstallGuide(): Boolean = packageProbe.openInstallGuide()
    fun isInstalled(): Boolean = packageProbe.isInstalled()

    private suspend fun writeAction(tool: String): YuCaptureResult<String> = callSafely {
        if (!packageProbe.isInstalled()) {
            return@callSafely YuCaptureResult.failure(
                YuCaptureErrorCode.NOT_INSTALLED,
                "未检测到 YuCapture 伴侣应用。请先安装并打开 YuCapture。"
            )
        }
        val raw = transport.callTool(tool, JsonObject(emptyMap()))
        val obj = runCatching { parseObject(raw) }.getOrNull()
        val upstreamError = obj?.string("error").orEmpty()
        if (upstreamError.contains("VPN", ignoreCase = true) &&
            (upstreamError.contains("authorize", ignoreCase = true) || upstreamError.contains("授权"))
        ) {
            return@callSafely YuCaptureResult.failure(
                YuCaptureErrorCode.VPN_AUTH_REQUIRED,
                "YuCapture 需要先在手机上完成 VPN 授权；请打开 YuCapture 手动启动一次抓包并允许 VPN。",
                mapOf("upstreamError" to upstreamError)
            )
        }
        YuCaptureResult.success(raw.ifBlank { "{\"ok\":true}" }, "操作已提交")
    }

    private fun validateQuery(query: YuCaptureQuery): String? = when {
        query.keyword.length > 500 -> "关键词过长（最多 500 字符）"
        query.method.length > 16 -> "HTTP 方法无效"
        query.host.length > 253 -> "主机名过长"
        query.status != null && query.status !in 100..599 -> "HTTP 状态码无效"
        else -> null
    }

    private fun mapRecord(obj: JsonObject, source: String): YuCaptureRecordSummary {
        val url = YuCaptureImportParser.maskSensitive(obj.string("url").orEmpty())
        return YuCaptureRecordSummary(
            id = obj.long("id") ?: 0L,
            method = obj.string("method").orEmpty().uppercase(),
            url = url,
            host = obj.string("host").orEmpty(),
            status = obj.int("status") ?: obj.int("statusCode") ?: 0,
            state = obj.string("state").orEmpty(),
            app = obj.string("app").orEmpty() ?: obj.string("appName").orEmpty(),
            appId = obj.string("appId").orEmpty(),
            type = obj.string("type").orEmpty(),
            contentType = obj.string("contentType").orEmpty(),
            protocol = obj.string("protocol").orEmpty(),
            durationMs = obj.long("durationMs") ?: 0L,
            reqBodyBytes = obj.long("reqBodyBytes") ?: 0L,
            respBodyBytes = obj.long("respBodyBytes") ?: 0L,
            reqBodyTruncated = obj.bool("reqBodyTruncated") ?: false,
            respBodyTruncated = obj.bool("respBodyTruncated") ?: false,
            note = YuCaptureImportParser.maskSensitive(obj.string("note").orEmpty()),
            source = source
        )
    }

    private fun parseObject(raw: String): JsonObject =
        json.parseToJsonElement(raw).jsonObject

    private suspend fun <T> callSafely(block: suspend () -> YuCaptureResult<T>): YuCaptureResult<T> = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: YuCaptureException) {
        val code = when (e.code) {
            YuCaptureErrorCode.MCP_UNAVAILABLE ->
                if (packageProbe.isInstalled()) YuCaptureErrorCode.NOT_RUNNING else YuCaptureErrorCode.NOT_INSTALLED
            else -> e.code
        }
        YuCaptureResult.failure(code, e.message.orEmpty(), e.details)
    } catch (e: Exception) {
        YuCaptureResult.failure(YuCaptureErrorCode.MCP_ERROR, e.message ?: "YuCapture 调用失败")
    }

    private fun normalizeBaseUrl(value: String): String? {
        var url = value.trim()
        if (url.isBlank()) url = YUCAPTURE_DEFAULT_BASE_URL
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
        return runCatching {
            val uri = java.net.URI(url)
            if (uri.host.isNullOrBlank()) null else url.trimEnd('/')
        }.getOrNull()
    }

    private fun isLoopback(url: String): Boolean {
        val host = runCatching { java.net.URI(url).host }.getOrNull().orEmpty()
        return host == "127.0.0.1" || host == "localhost" || host == "::1" || host == "[::1]"
    }

    private fun JsonObject.string(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.long(key: String): Long? =
        (this[key] as? JsonPrimitive)?.longOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull
}
