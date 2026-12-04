package com.aicode.feature.reverse.analysis

data class NetworkStackClue(
    val framework: String,
    val token: String,
    val evidence: String
)

/**
 * 从 DEX 可打印字符串中识别网络栈类/调用线索。
 * 这里只输出静态线索；不能证明对应网络调用在运行时一定执行。
 */
object NetworkStackClueExtractor {

    private data class Marker(val framework: String, val patterns: List<String>)

    private val markers = listOf(
        Marker("Retrofit", listOf("retrofit2/", "retrofit2/retrofit", "retrofit2/call")),
        Marker("OkHttp", listOf("okhttp3/", "okhttp3/request", "okhttp3/interceptor")),
        Marker("Ktor", listOf("io/ktor/", "ktor/client")),
        Marker("Apollo GraphQL", listOf("com/apollographql/", "apolloclient")),
        Marker("Volley", listOf("com/android/volley/", "requestqueue", "jsonobjectrequest")),
        Marker("WebView", listOf("android/webkit/webview", "evaluatejavascript", "addjavascriptinterface")),
        Marker("HttpURLConnection", listOf("java/net/httpurlconnection"))
    )

    fun extract(strings: List<String>): List<NetworkStackClue> {
        val out = LinkedHashSet<NetworkStackClue>()
        strings.forEach { token ->
            val lower = token.lowercase()
            markers.forEach { marker ->
                val hit = marker.patterns.firstOrNull { lower.contains(it) }
                if (hit != null) {
                    out += NetworkStackClue(marker.framework, hit, token.take(160))
                }
            }
        }
        return out.take(30).toList()
    }
}
