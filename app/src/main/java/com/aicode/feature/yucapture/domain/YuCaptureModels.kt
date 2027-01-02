package com.aicode.feature.yucapture.domain

import kotlinx.serialization.Serializable

const val YUCAPTURE_PACKAGE_NAME = "com.yuez.yucapture"
const val YUCAPTURE_DEFAULT_BASE_URL = "http://127.0.0.1:18765"
const val YUCAPTURE_RELEASE_URL = "https://github.com/yuezwp-design/YuCapture/releases/latest"

object YuCaptureErrorCode {
    const val NOT_INSTALLED = "YUCAPTURE_NOT_INSTALLED"
    const val NOT_RUNNING = "YUCAPTURE_NOT_RUNNING"
    const val MCP_UNAVAILABLE = "YUCAPTURE_MCP_UNAVAILABLE"
    const val MCP_ERROR = "YUCAPTURE_MCP_ERROR"
    const val PERMISSION_DENIED = "YUCAPTURE_PERMISSION_DENIED"
    const val VPN_AUTH_REQUIRED = "YUCAPTURE_VPN_AUTH_REQUIRED"
    const val TIMEOUT = "YUCAPTURE_TIMEOUT"
    const val INVALID_ARGUMENT = "YUCAPTURE_INVALID_ARGUMENT"
    const val EXPORT_FAILED = "YUCAPTURE_EXPORT_FAILED"
    const val IMPORT_FAILED = "YUCAPTURE_IMPORT_FAILED"
}

@Serializable
data class YuCaptureConfig(
    val baseUrl: String = YUCAPTURE_DEFAULT_BASE_URL,
    val token: String = "",
    val lanConfirmed: Boolean = false
)

data class YuCaptureStatus(
    val installed: Boolean,
    val serviceReachable: Boolean = false,
    val capturing: Boolean = false,
    val paused: Boolean = false,
    val recordCount: Int = 0,
    val mode: String = "",
    val proxyPort: Int = 0,
    val boundPort: Int = 0,
    val mcpPort: Int = 0,
    val rawJson: String = ""
)

data class YuCaptureRecordSummary(
    val id: Long,
    val method: String,
    val url: String,
    val host: String,
    val status: Int,
    val state: String,
    val app: String,
    val appId: String,
    val type: String,
    val contentType: String,
    val protocol: String,
    val durationMs: Long,
    val reqBodyBytes: Long,
    val respBodyBytes: Long,
    val reqBodyTruncated: Boolean,
    val respBodyTruncated: Boolean,
    val note: String,
    val source: String = "remote"
)

data class YuCaptureQuery(
    val keyword: String = "",
    val method: String = "",
    val host: String = "",
    val status: Int? = null,
    val limit: Int = 20
)

data class YuCaptureImportResult(
    val records: List<YuCaptureRecordSummary>,
    val sourceName: String,
    val sourceFormat: String
)

data class YuCaptureResult<T>(
    val ok: Boolean,
    val code: String,
    val message: String,
    val data: T? = null,
    val details: Map<String, String> = emptyMap()
) {
    companion object {
        fun <T> success(data: T, message: String = "ok") =
            YuCaptureResult(true, "OK", message, data)

        fun <T> failure(code: String, message: String, details: Map<String, String> = emptyMap()): YuCaptureResult<T> =
            YuCaptureResult(false, code, message, null, details)
    }
}

class YuCaptureException(
    val code: String,
    message: String,
    cause: Throwable? = null,
    val details: Map<String, String> = emptyMap()
) : Exception(message, cause)
