package com.aicode.feature.dexforge.domain

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * DEXFORGE 上游更新检查。
 *
 * 一期只做提示：对比上游 commit、核心源码文件 SHA-256、Frida 脚本 SHA-256；
 * 不自动下载、不覆盖本地适配代码。代码同步仍需开发侧合并并重新编译 APK。
 */
object DexForgeUpstreamChecker {

    private const val API_BASE = "https://api.github.com/repos/xz2762862767/DEXFORGE"
    private const val RAW_BASE = "https://raw.githubusercontent.com/xz2762862767/DEXFORGE/main"

    private val CORE_BASELINES = linkedMapOf(
        "java/com/antigem/dexforge/DumpEngine.java" to "c1a0b93390a329dac45a5e2bac402c5d94d222d741b29e00e37c7c2acb1c95fb",
        "java/com/antigem/dexforge/DexCarver.java" to "55ee66564784833349cbcb6640fa60a1ebd25d251ebd31146cf56a58dac3d70b",
        "java/com/antigem/dexforge/PackerDetector.java" to "0d8e1317e10dc03dbd013a848a6e7d145fd671f8b90bef53244096a1a9cc1a64",
        "java/com/antigem/dexforge/PackerDB.java" to "d6e8bee833193d9636ad248f5392c1d8b9d013d3c787aaa60819315649d699b3",
        "java/com/antigem/dexforge/ProcessUtil.java" to "979e6ef16b4e423f22e2485a57e01e29936283165185464d5491fed4cb893749",
        "java/com/antigem/dexforge/EngineType.java" to "9ea27a31327f468f75e41ed88345aede79422963fa6e33f894f3512a881187be",
        "java/com/antigem/dexforge/Shell.java" to "9b127407a6427406b8ed39dbbb9e381bd301dc1dececb267bbd0c797ab25f81b",
        "java/com/antigem/dexforge/Runner.java" to "fc306df3d1a83d2245ed7204027b46f604809e8f01d65ad9415d097adb25fae0",
        "java/com/antigem/dexforge/FridaEngine.java" to "0caa5aeff511f2e9dcf7c1018b57388d3df612986f3c945c0fe8a994d835884b"
    )

    private val SCRIPT_BASELINES = linkedMapOf(
        "assets/scripts/01_universal_dexdump.js" to "3071f274a15b6389b93bcd7df278292638d330e7669aed007acd4d0a3269ff84",
        "assets/scripts/02_loader_hook.js" to "c5159148ecd19dd57a6fe84fcec3890c1de0312c1f57125ff6643481e5126d88",
        "assets/scripts/03_packer_360.js" to "d41c679e9ba5dcb0f88cd9d37b15a72a4c1d379fe9ee1bc7c2ad56f85db2ac49",
        "assets/scripts/04_so_dump.js" to "98d9684ec2c64ca9c03432c81a1e8416a5ee2276093435611174d5df28bd2579",
        "assets/scripts/05_antidetect.js" to "527c42b3c7b29d622d9f8cf752f4fadc380caf146cb025afb76ea44d73b29bf8",
        "assets/scripts/06_vendor_stub.js" to "0e78dc019b650f7a21e979b96db80ea80e25c717d0ce40f6bf795ed39844f8d0",
        "assets/tools/dexforge_host.py" to "8ebb18ad625117f5c7ce593ea0e6b5890cf1ed9ceee9fe62f2d87b1785cef118"
    )

    suspend fun check(): DexForgeUpstreamResult = withContext(Dispatchers.IO) {
        runCatching {
            val commit = latestCommit()
            val core = diff(CORE_BASELINES)
            val scripts = diff(SCRIPT_BASELINES)
            val hasUnavailable = core.any { it.upstreamSha256.isBlank() } || scripts.any { it.upstreamSha256.isBlank() }
            DexForgeUpstreamResult(
                checked = true,
                latestCommit = commit.sha,
                localCommit = UpstreamBaseline.COMMIT,
                commitChanged = commit.sha.isNotBlank() && commit.sha != UpstreamBaseline.COMMIT,
                changedCoreFiles = core,
                changedScripts = scripts,
                commitMessage = commit.message,
                commitAuthor = commit.author,
                commitDate = commit.date,
                commitUrl = commit.url,
                message = when {
                    hasUnavailable -> "部分上游文件未能读取；请检查网络或稍后重试"
                    core.isEmpty() && scripts.isEmpty() -> "源码与 Frida 脚本未发现上游变更"
                    else -> "上游有文件变更，请在开发侧合并后重新编译"
                }
            )
        }.getOrElse { throwable ->
            DexForgeUpstreamResult(
                checked = false,
                message = "上游检查失败：${throwable.message ?: throwable.javaClass.simpleName}"
            )
        }
    }

    private data class CommitInfo(
        val sha: String,
        val message: String,
        val author: String,
        val date: String,
        val url: String
    )

    private fun latestCommit(): CommitInfo {
        val body = fetchText("$API_BASE/commits/main?per_page=1")
        val root = if (body.trimStart().startsWith("[")) {
            JSONArray(body).getJSONObject(0)
        } else {
            JSONObject(body)
        }
        val commit = root.optJSONObject("commit") ?: JSONObject()
        val author = commit.optJSONObject("author") ?: JSONObject()
        return CommitInfo(
            sha = root.optString("sha").trim(),
            message = commit.optString("message").lineSequence().firstOrNull().orEmpty(),
            author = author.optString("name"),
            date = author.optString("date"),
            url = root.optString("html_url")
        )
    }

    private fun diff(baselines: Map<String, String>): List<DexForgeUpstreamChange> {
        val changes = mutableListOf<DexForgeUpstreamChange>()
        baselines.forEach { (path, baseline) ->
            runCatching {
                val upstreamHash = sha256Hex(fetchText("$RAW_BASE/$path"))
                if (upstreamHash != baseline) {
                    changes += DexForgeUpstreamChange(path, upstreamHash, baseline)
                }
            }.onFailure { error ->
                changes += DexForgeUpstreamChange(
                    path = path,
                    upstreamSha256 = "",
                    baselineSha256 = baseline,
                    note = "上游文件读取失败：${error.message ?: error.javaClass.simpleName}"
                )
            }
        }
        return changes
    }

    private fun fetchText(url: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            instanceFollowRedirects = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setRequestProperty("User-Agent", "aicode-dexforge-update-check")
            setRequestProperty("Accept", "application/vnd.github+json")
        }
        try {
            if (connection.responseCode !in 200..299) {
                val errorBody = connection.errorStream?.bufferedReader()?.use { it.readText() }.orEmpty()
                error("HTTP ${connection.responseCode}: ${errorBody.take(120)}")
            }
            return connection.inputStream.bufferedReader().use { reader ->
                val builder = StringBuilder()
                var total = 0
                while (true) {
                    val line = reader.readLine() ?: break
                    total += line.length
                    if (total > 512 * 1024) error("响应过大")
                    builder.append(line).append('\n')
                }
                builder.toString()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        return digest.digest(input.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte) }
    }
}

object UpstreamBaseline {
    const val REPO_URL = "https://github.com/xz2762862767/DEXFORGE"
    const val COMMIT = "9ac10e53fd7b562be3dc31f7a74e2d9aa223d71a"
}
