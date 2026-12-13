package com.aicode.feature.reverse.analysis

import java.net.URI

data class EndpointCandidate(
    val kind: String,
    val value: String,
    val evidence: String
)

data class SecretCandidate(
    val label: String,
    val value: String,
    val evidence: String
)

/**
 * 纯规则提取 URL、API 路径字面量和认证常量。证据来自 DEX 可打印字符串；
 * 这里只记录静态线索，不证明运行时一定发起了对应请求。
 */
object EndpointExtractor {

    private val urlRegex = Regex("""https?://[^\s"'<>\\]{1,180}""")
    private val pathRegex = Regex("""/(?:api|v\d+|auth|users|user|account|accounts|order|orders|payment|pay|upload|file|files|search|login|register|token|profile|message|messages|device|devices|app|service|services|feed|comment|comments)/[A-Za-z0-9_./{}:-]*""")
    private val secretRegex = Regex(
        """(?i)(api[_-]?key|client[_-]?secret|access[_-]?token|auth[_-]?token|secret|bearer)\s*[=:]\s*([^\s,;]{4,120})"""
    )
    private val authorizationRegex = Regex("""(?i)authorization\s*[:=]\s*([^\s,;]+(?:\s+[^\s,;]+){0,3})""")
    private val bearerRegex = Regex("""Bearer\s+[A-Za-z0-9._-]{8,120}""")

    fun extractUrls(strings: List<String>): List<EndpointCandidate> {
        val out = LinkedHashSet<EndpointCandidate>()
        strings.forEach { token ->
            urlRegex.findAll(token).forEach { match ->
                val value = match.value.trimEnd('\\', '"', '\'')
                if (value.length > 8) out.add(EndpointCandidate("URL", value, token.take(160)))
            }
            pathRegex.findAll(token).forEach { match ->
                out.add(EndpointCandidate("API_PATH", match.value, token.take(160)))
            }
        }
        return out.take(60).toList()
    }

    fun extractBaseUrls(strings: List<String>): List<EndpointCandidate> {
        val out = LinkedHashSet<EndpointCandidate>()
        strings.forEach { token ->
            urlRegex.findAll(token).forEach { match ->
                val value = match.value.trimEnd('\\', '"', '\'')
                val uri = runCatching { URI.create(value) }.getOrNull() ?: return@forEach
                val host = uri.host ?: return@forEach
                val portSuffix = if (uri.port >= 0) ":${uri.port}" else ""
                out.add(EndpointCandidate("BASE_URL", "${uri.scheme}://$host$portSuffix", token.take(160)))
            }
        }
        return out.take(20).toList()
    }

    fun extractSecrets(strings: List<String>): List<SecretCandidate> {
        val out = LinkedHashSet<SecretCandidate>()
        strings.forEach { token ->
            secretRegex.findAll(token).forEach { match ->
                val label = match.groupValues[1]
                val value = match.groupValues[2]
                if (value.isNotBlank()) out.add(SecretCandidate(label, value, token.take(160)))
            }
            authorizationRegex.findAll(token).forEach { match ->
                val value = match.groupValues[1]
                if (value.isNotBlank()) out.add(SecretCandidate("Authorization", value, token.take(160)))
            }
            bearerRegex.findAll(token).forEach { match ->
                out.add(SecretCandidate("Bearer", match.value, token.take(160)))
            }
        }
        return out.take(40).toList()
    }
}
