package com.aicode.feature.yucapture.domain

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

interface YuCaptureTransport {
    suspend fun initialize()
    suspend fun callTool(name: String, arguments: JsonObject): String
}

class YuCaptureMcpClient(
    private val http: OkHttpClient,
    private val configProvider: () -> YuCaptureConfig
) : YuCaptureTransport {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val initMutex = Mutex()
    private var initialized = false
    private var sessionId: String? = null
    private var requestId = 0L

    private val shortHttp: OkHttpClient by lazy {
        http.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .callTimeout(15, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    override suspend fun initialize() {
        initMutex.withLock {
            if (initialized) return
            val response = rpc(
                method = "initialize",
                params = buildJsonObject {
                    put("protocolVersion", JsonPrimitive("2025-06-18"))
                    put("capabilities", buildJsonObject { })
                    put("clientInfo", buildJsonObject {
                        put("name", JsonPrimitive("aicode"))
                        put("version", JsonPrimitive("1"))
                    })
                }
            )
            initialized = true
        }
    }

    override suspend fun callTool(name: String, arguments: JsonObject): String {
        initialize()
        val result = rpc(
            method = "tools/call",
            params = buildJsonObject {
                put("name", JsonPrimitive(name))
                put("arguments", arguments)
            }
        )

        val content = result["content"] as? JsonArray
        val text = content?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull
        if (result["isError"]?.jsonPrimitive?.booleanOrNull == true) {
            throw YuCaptureException(
                YuCaptureErrorCode.MCP_ERROR,
                text?.takeIf { it.isNotBlank() } ?: "YuCapture 工具返回错误"
            )
        }
        return text ?: ""
    }

    private suspend fun rpc(method: String, params: JsonObject): JsonObject {
        val config = configProvider()
        val id = synchronized(this) { ++requestId }
        val envelope = buildJsonObject {
            put("jsonrpc", JsonPrimitive("2.0"))
            put("id", JsonPrimitive(id))
            put("method", JsonPrimitive(method))
            put("params", params)
        }
        val requestBuilder = Request.Builder()
            .url("${config.baseUrl}/mcp")
            .header("Content-Type", "application/json")
            .header("Accept", "application/json, text/event-stream")
        if (config.token.isNotBlank()) {
            requestBuilder.header("Authorization", "Bearer ${config.token}")
        }
        sessionId?.takeIf { it.isNotBlank() }?.let {
            requestBuilder.header("Mcp-Session-Id", it)
        }

        val response = execute(requestBuilder.post(
            json.encodeToString(JsonObject.serializer(), envelope)
                .toRequestBody("application/json".toMediaType())
        ).build())

        response.use {
            val body = it.body?.string().orEmpty()
            if (it.code == 401 || it.code == 403) {
                throw YuCaptureException(
                    YuCaptureErrorCode.PERMISSION_DENIED,
                    "YuCapture MCP 鉴权失败：请检查 token，或在 YuCapture 中允许当前访问。",
                    details = mapOf("httpCode" to it.code.toString())
                )
            }
            if (!it.isSuccessful) {
                throw YuCaptureException(
                    YuCaptureErrorCode.MCP_UNAVAILABLE,
                    "YuCapture MCP HTTP ${it.code}${body.take(200).takeIf(String::isNotBlank)?.let { b -> ": $b" }.orEmpty()}",
                    details = mapOf("httpCode" to it.code.toString())
                )
            }

            val parsed = runCatching { json.parseToJsonElement(body).jsonObject }
                .getOrElse { error ->
                    throw YuCaptureException(
                        YuCaptureErrorCode.MCP_ERROR,
                        "YuCapture MCP 返回了无法解析的响应",
                        error
                    )
                }
            parsed["error"]?.jsonObject?.let { rpcError ->
                val code = rpcError["code"]?.jsonPrimitive?.intOrNull ?: -32603
                val message = rpcError["message"]?.jsonPrimitive?.contentOrNull
                    ?: "YuCapture JSON-RPC 错误"
                throw YuCaptureException(
                    YuCaptureErrorCode.MCP_ERROR,
                    "$message (code=$code)",
                    details = mapOf("rpcCode" to code.toString())
                )
            }
            return parsed["result"]?.jsonObject
                ?: throw YuCaptureException(YuCaptureErrorCode.MCP_ERROR, "YuCapture MCP 响应缺少 result")
        }
    }

    private suspend fun execute(request: Request): Response =
        suspendCancellableCoroutine { continuation ->
            val call = shortHttp.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(
                        YuCaptureException(
                            YuCaptureErrorCode.MCP_UNAVAILABLE,
                            "无法连接 YuCapture MCP：${e.message ?: "网络或服务未启动"}",
                            e
                        )
                    )
                }

                override fun onResponse(call: Call, response: Response) {
                    response.header("Mcp-Session-Id")
                        ?.takeIf { it.isNotBlank() }
                        ?.let { sessionId = it }
                    continuation.resume(response)
                }
            })
        }
}
