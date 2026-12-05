package com.aicode.feature.reverse

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 逆向工具的上游定义。版本号、Release 资产命名和默认 SHA-256 都集中在这里，
 * 安装器只负责下载/解压，更新检查只负责查 GitHub Release。
 */
object ReverseToolCatalog {
    const val R2 = "radare2"
    const val DEXSQL = "dexsql"
    const val DAE = "dae"
    const val DDC = "ddc"
    const val DEXFINDER = "dexfinder"
    const val BLUTTER = "blutter"

    const val R2_VERSION = "6.2.6"
    const val DEXSQL_VERSION = "0.1.1"
    const val DAE_VERSION = "0.1.17"
    const val DDC_VERSION = "0.1.35"
    const val DEXFINDER_VERSION = "0.4.0"
    const val BLUTTER_VERSION = "4a60ac648bf4"
    const val BLUTTER_BRANCH = "main"

    enum class ToolSource { RELEASE, GIT }

    data class ToolSpec(
        val id: String,
        val label: String,
        val repo: String,
        val currentVersion: String,
        val currentTag: String,
        val currentAssetName: String,
        val currentSha256: String,
        val assetMatcher: (String) -> Boolean,
        val source: ToolSource = ToolSource.RELEASE,
        val branch: String = "main"
    ) {
        fun matchesAsset(name: String): Boolean = assetMatcher(name)

        fun normalizeVersion(tag: String): String = tag.trim().removePrefix("v")

        fun defaultRelease(): ReverseReleaseInfo = if (source == ToolSource.GIT) {
            ReverseReleaseInfo(
                toolId = id,
                version = currentVersion,
                assetName = "",
                downloadUrl = "https://github.com/$repo.git",
                releaseUrl = "https://github.com/$repo/tree/$branch",
                sha256 = ""
            )
        } else {
            ReverseReleaseInfo(
                toolId = id,
                version = currentVersion,
                assetName = currentAssetName,
                downloadUrl = "https://github.com/$repo/releases/download/$currentTag/$currentAssetName",
                releaseUrl = "https://github.com/$repo/releases/tag/$currentTag",
                sha256 = currentSha256
            )
        }
    }

    val SPECS: List<ToolSpec> = listOf(
        ToolSpec(
            id = R2,
            label = "radare2",
            repo = "radareorg/radare2",
            currentVersion = R2_VERSION,
            currentTag = R2_VERSION,
            currentAssetName = "radare2_${R2_VERSION}_arm64.deb",
            currentSha256 = "527a8c8a970d5d5013d46ba20d50ef884e33650285c9b3ced64f225b87b7573d",
            assetMatcher = { it.endsWith("arm64.deb") }
        ),
        ToolSpec(
            id = DEXSQL,
            label = "DexSQL",
            repo = "LSPosed/dexsql-release",
            currentVersion = DEXSQL_VERSION,
            currentTag = "v$DEXSQL_VERSION",
            currentAssetName = "dexsql-linux-arm64",
            currentSha256 = "8095a4acafbfda3c4d502423f185c28063132b2fb3b11489aba7ee2fe2dcd13f",
            assetMatcher = { it == "dexsql-linux-arm64" }
        ),
        ToolSpec(
            id = DAE,
            label = "dae",
            repo = "ejfkdev/dae",
            currentVersion = DAE_VERSION,
            currentTag = "v$DAE_VERSION",
            currentAssetName = "dae-Linux-arm64",
            currentSha256 = "2dcb6da98bae489b81ed378000b6840924aac4177aa11568668deaf08ee9eaaa",
            assetMatcher = { it.contains("Linux-arm64") && !it.contains("macOS") }
        ),
        ToolSpec(
            id = DDC,
            label = "ddc",
            repo = "ejfkdev/ddc",
            currentVersion = DDC_VERSION,
            currentTag = "v$DDC_VERSION",
            currentAssetName = "ddc-v$DDC_VERSION-aarch64-unknown-linux-musl",
            currentSha256 = "15cea25b77b4aba1ed128db41892e52de4cc7bea310216b6460c77f0aab32904",
            assetMatcher = { it.contains("aarch64-unknown-linux-musl") }
        ),
        ToolSpec(
            id = DEXFINDER,
            label = "dexfinder",
            repo = "JuneLeGency/dexfinder",
            currentVersion = DEXFINDER_VERSION,
            currentTag = "v$DEXFINDER_VERSION",
            currentAssetName = "dexfinder-linux-arm64.tar.gz",
            currentSha256 = "a94eff0772aa00159106a8bf6e2476929bd408afde8dfb5881642bc7d34fe877",
            assetMatcher = { it.contains("linux-arm64.tar.gz") }
        ),
        ToolSpec(
            id = BLUTTER,
            label = "Blutter",
            repo = "worawit/blutter",
            currentVersion = BLUTTER_VERSION,
            currentTag = BLUTTER_BRANCH,
            currentAssetName = "",
            currentSha256 = "",
            assetMatcher = { false },
            source = ToolSource.GIT,
            branch = BLUTTER_BRANCH
        )
    )

    fun spec(id: String): ToolSpec? = SPECS.firstOrNull { it.id == id }

    fun defaultRelease(id: String): ReverseReleaseInfo? = spec(id)?.defaultRelease()
}

data class ReverseUpdateResult(
    val releases: List<ReverseReleaseInfo>,
    val errors: List<String>
)

/**
 * GitHub Release 更新检查。优先走官方 API；官方限流/超时时走 GH-Proxy 的 API 代理。
 * 每次只发 4 个很小的请求，返回的资产 digest 用于镜像下载后的 SHA-256 校验。
 */
@Singleton
class ReverseReleaseChecker @Inject constructor(
    private val downloadSettings: ReverseDownloadSettingsRepository
) {
    /** 单工具检查，供脱壳等其它上游复用。 */
    suspend fun check(spec: ReverseToolCatalog.ToolSpec): ReverseReleaseInfo =
        withContext(Dispatchers.IO) { checkOne(spec) }

    suspend fun checkAll(): ReverseUpdateResult = withContext(Dispatchers.IO) {
        coroutineScope {
            val results = ReverseToolCatalog.SPECS.map { spec ->
                async { runCatching { checkOne(spec) } }
            }.awaitAll()
            ReverseUpdateResult(
                releases = results.mapNotNull { it.getOrNull() },
                errors = results.mapNotNull { it.exceptionOrNull()?.message }.distinct()
            )
        }
    }

    private fun checkOne(spec: ReverseToolCatalog.ToolSpec): ReverseReleaseInfo {
        if (spec.source == ReverseToolCatalog.ToolSource.GIT) return checkGit(spec)
        val json = fetchLatest(spec.repo)
        val tag = json.optString("tag_name").trim()
        if (tag.isBlank()) error("${spec.label}：Release 没有 tag")
        val assets = json.optJSONArray("assets") ?: error("${spec.label}：Release 没有资产")
        var chosen: JSONObject? = null
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name")
            if (spec.matchesAsset(name)) {
                chosen = asset
                break
            }
        }
        val asset = chosen ?: error("${spec.label}：找不到 arm64 资产")
        val downloadUrl = asset.optString("browser_download_url")
        if (downloadUrl.isBlank()) error("${spec.label}：资产没有下载地址")
        val digest = asset.optString("digest").takeIf { it.startsWith("sha256:") }
            ?.removePrefix("sha256:")
            ?.takeIf { it.length == 64 }
        return ReverseReleaseInfo(
            toolId = spec.id,
            version = spec.normalizeVersion(tag),
            assetName = asset.optString("name"),
            downloadUrl = downloadUrl,
            releaseUrl = json.optString("html_url"),
            sha256 = digest,
            publishedAt = json.optString("published_at").takeIf { it.isNotBlank() }
        )
    }

    private fun checkGit(spec: ReverseToolCatalog.ToolSpec): ReverseReleaseInfo {
        val api = "https://api.github.com/repos/${spec.repo}/commits/${spec.branch}"
        val json = fetchJson(api)
        val sha = json.optString("sha").trim()
        if (sha.length < 12) error("${spec.label}：提交 SHA 为空")
        val commit = json.optJSONObject("commit")
        val date = commit?.optJSONObject("author")?.optString("date").orEmpty()
        return ReverseReleaseInfo(
            toolId = spec.id,
            version = sha.take(12),
            assetName = "",
            downloadUrl = "https://github.com/${spec.repo}.git",
            releaseUrl = json.optString("html_url").ifBlank { "https://github.com/${spec.repo}/tree/${spec.branch}" },
            sha256 = "",
            publishedAt = date.takeIf { it.isNotBlank() }
        )
    }

    private fun fetchLatest(repo: String): JSONObject =
        fetchJson("https://api.github.com/repos/$repo/releases/latest")

    private fun fetchJson(api: String): JSONObject {
        // 检查更新只走能代理 GitHub API 的镜像；纯下载镜像会在这一步被过滤掉，避免白等超时。
        // 即使镜像不可用，仍保留官方直连和 gh-proxy 兜底。
        val configured = downloadSettings.candidatesFor(api, requireApiCapable = true).map { it.url }
        val candidates = (configured + listOf(api, "https://gh-proxy.com/$api")).distinct()
        var lastError: Throwable? = null
        for (url in candidates) {
            try {
                val body = readText(url)
                return JSONObject(body)
            } catch (t: Throwable) {
                lastError = t
            }
        }
        throw lastError ?: IllegalStateException("无法检查 GitHub API：$api")
    }

    private fun readText(url: String): String {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "skimd-reverse-update-check")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            if (conn.responseCode !in 200..299) error("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().use { reader ->
                val builder = StringBuilder()
                var total = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    total += line.length
                    if (total > 512 * 1024) error("Release JSON 过大")
                    builder.append(line)
                }
                builder.toString()
            }
        } finally {
            conn.disconnect()
        }
    }
}
