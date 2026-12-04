package com.aicode.feature.unpack

import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

data class NetworkConnectionRecord(
    val peer: String,
    val remoteHost: String?,
    val remotePort: Int?,
    val bytesObserved: Long,
    val timestampMs: Long
)

data class NetworkRecorderResult(
    val ok: Boolean,
    val statusCode: String,
    val recordsFile: String?,
    val listenPort: Int,
    val recordCount: Int,
    val summary: String,
    val blocker: String?
)

/**
 * 本地连接元数据记录器：监听 loopback，记录经过代理转发的对端、目标地址和字节量。
 *
 * 首版边界：它不是全局 VPN 抓包；目标应用必须把网络出口指向本代理。HTTPS 明文仍受 CA 信任和
 * 证书绑定限制，当前模块不解密 TLS，也不绕过 certificate pinning。
 */
object NetworkConnectionRecorder {

    fun record(
        outputDir: File,
        remoteHost: String?,
        remotePort: Int?,
        durationMs: Long
    ): NetworkRecorderResult {
        runCatching { outputDir.mkdirs() }
        val recordsFile = File(outputDir, "network-connections.jsonl")
        val remote = remoteHost?.trim().orEmpty()
        val port = remotePort ?: 0
        if (remote.isBlank() != (port == 0)) {
            return NetworkRecorderResult(
                false,
                "BAD_ARGUMENTS",
                null,
                0,
                0,
                "代理目标 host 与 port 必须同时提供",
                "仅记录本地代理元数据；全局应用流量拦截需要后续 VpnService 方案"
            )
        }

        var server: ServerSocket? = null
        var recordCount = 0
        val records = mutableListOf<NetworkConnectionRecord>()

        return try {
            server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).apply {
                soTimeout = durationMs.coerceIn(1_000L, 30_000L).toInt()
            }
            val accepted = runCatching { server.accept() }.getOrNull()
            var remoteSocket: Socket? = null
            var bytes = 0L
            accepted?.use { client ->
                if (remote.isNotBlank()) {
                    remoteSocket = Socket(remote, port)
                }
                val input = client.getInputStream()
                val buffer = ByteArray(4096)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    bytes += read
                    remoteSocket?.getOutputStream()?.write(buffer, 0, read)
                }
                remoteSocket?.close()
                val record = NetworkConnectionRecord(
                    peer = client.inetAddress.hostAddress ?: "local",
                    remoteHost = remote.ifBlank { null },
                    remotePort = remotePort?.takeIf { it > 0 },
                    bytesObserved = bytes,
                    timestampMs = System.currentTimeMillis()
                )
                records += record
                recordCount = 1
            }

            if (records.isNotEmpty()) {
                recordsFile.bufferedWriter().use { writer ->
                    records.forEach { writer.write(toJson(it)); writer.newLine() }
                }
            }

            NetworkRecorderResult(
                ok = accepted != null,
                statusCode = if (accepted != null) "OK" else "NO_CONNECTION",
                recordsFile = if (recordsFile.isFile) recordsFile.absolutePath else null,
                listenPort = server.localPort,
                recordCount = recordCount,
                summary = "本地代理记录 $recordCount 条连接；只保存地址/端口/字节量，不承诺 HTTPS 明文",
                blocker = "目标应用需主动使用该代理；TLS 解密依赖受信任 CA，证书绑定不会被本记录器解除。"
            )
        } catch (_: SocketTimeoutException) {
            NetworkRecorderResult(
                ok = true,
                statusCode = "NO_CONNECTION",
                recordsFile = if (recordsFile.isFile) recordsFile.absolutePath else null,
                listenPort = server?.localPort ?: 0,
                recordCount = recordCount,
                summary = "等待客户端连接超时",
                blocker = "没有应用连接到 loopback 代理；全局流量拦截属于后续 VpnService 边界。"
            )
        } catch (e: Exception) {
            NetworkRecorderResult(
                false,
                "RECORDER_FAILED",
                null,
                server?.localPort ?: 0,
                recordCount,
                "连接记录器启动或转发失败",
                e.message?.take(300)
            )
        } finally {
            runCatching { server?.close() }
        }
    }

    private fun toJson(record: NetworkConnectionRecord): String {
        fun escape(value: String?): String = value.orEmpty().replace("\\", "\\\\").replace("\"", "\\\"")
        return buildString {
            append("{\"peer\":\"").append(escape(record.peer)).append('"')
            append(",\"remoteHost\":")
            append(record.remoteHost?.let { "\"" + escape(it) + "\"" } ?: "null")
            append(",\"remotePort\":")
            append(record.remotePort?.toString() ?: "null")
            append(",\"bytesObserved\":").append(record.bytesObserved)
            append(",\"timestampMs\":").append(record.timestampMs)
            append('}')
        }
    }
}
