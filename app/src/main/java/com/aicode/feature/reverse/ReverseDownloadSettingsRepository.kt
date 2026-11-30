package com.aicode.feature.reverse

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import org.json.JSONArray
import org.json.JSONObject
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 逆向工具下载设置：模式、通道过滤、镜像源列表和测速结果。
 *
 * 用 SharedPreferences 而不是 DataStore：安装器在下载线程里需要同步读取配置，
 * 设置页本身也是即时生效，和项目里代理设置的存储方式一致。
 */
@Singleton
class ReverseDownloadSettingsRepository @Inject constructor(
    @param:ApplicationContext private val context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun load(): ReverseDownloadConfig {
        val raw = prefs.getString(KEY_CONFIG, null)
        val config = raw?.let { runCatching { parse(it) }.getOrNull() } ?: ReverseDownloadConfig()
        val merged = mergeBuiltinMirrors(config)
        if (merged != config) save(merged)
        return merged
    }

    /**
     * 老用户升级后补入新增的内置线路，只补一次：内置版本升到 [ReverseDownloadConfig.BUILTIN_VERSION] 后，
     * 用户自己删掉的线路不会再被强制加回来。
     */
    private fun mergeBuiltinMirrors(config: ReverseDownloadConfig): ReverseDownloadConfig {
        if (config.builtinVersion >= ReverseDownloadConfig.BUILTIN_VERSION) return config
        val kept = config.mirrors.filterNot { it.id in RETIRED_BUILTIN_IDS }
        val existingIds = kept.mapTo(HashSet()) { it.id }
        val additions = ReverseDownloadConfig.DEFAULT_MIRRORS.filterNot { it.id in existingIds }
        val merged = kept + additions
        val selected = config.selectedMirrorId?.takeIf { id -> merged.any { it.id == id } }
            ?: merged.firstOrNull()?.id
        return config.copy(
            mirrors = merged,
            selectedMirrorId = selected,
            builtinVersion = ReverseDownloadConfig.BUILTIN_VERSION
        )
    }

    fun save(config: ReverseDownloadConfig) {
        prefs.edit().putString(KEY_CONFIG, encode(config)).apply()
    }

    fun update(transform: (ReverseDownloadConfig) -> ReverseDownloadConfig): ReverseDownloadConfig {
        val next = transform(load())
        save(next)
        return next
    }

    /** 按当前模式生成下载候选，官方永远排在最后（除非用户关闭回退）。 */
    fun candidatesFor(originalUrl: String, requireApiCapable: Boolean = false): List<DownloadCandidate> {
        val config = load()
        val mirrors = when (config.mode) {
            ReverseDownloadMode.OFFICIAL -> emptyList()
            ReverseDownloadMode.MIRROR -> listOfNotNull(config.activeMirror())
            ReverseDownloadMode.AUTO -> config.autoMirrors()
        }.filter { !requireApiCapable || it.apiCapable }
        val result = mirrors.map { mirror ->
            DownloadCandidate(
                label = mirror.name,
                url = mirror.buildUrl(originalUrl),
                mirrorId = mirror.id
            )
        }.toMutableList()
        if (config.mode == ReverseDownloadMode.OFFICIAL || config.fallbackToOfficial) {
            result += DownloadCandidate(label = "官方 GitHub", url = originalUrl, mirrorId = null)
        }
        return result.ifEmpty { listOf(DownloadCandidate("官方 GitHub", originalUrl, null)) }
    }

    private fun encode(config: ReverseDownloadConfig): String = JSONObject().apply {
        put("mode", config.mode.name)
        put("filter", config.filter.name)
        put("selectedMirrorId", config.selectedMirrorId ?: "")
        put("fallbackToOfficial", config.fallbackToOfficial)
        put("builtinVersion", config.builtinVersion)
        put("mirrors", JSONArray().apply {
            config.mirrors.forEach { mirror ->
                put(JSONObject().apply {
                    put("id", mirror.id)
                    put("name", mirror.name)
                    put("urlTemplate", mirror.urlTemplate)
                    put("channel", mirror.channel.name)
                    put("enabled", mirror.enabled)
                    put("apiCapable", mirror.apiCapable)
                    mirror.speedBps?.let { put("speedBps", it) }
                    mirror.latencyMs?.let { put("latencyMs", it) }
                    mirror.lastTestedAt?.let { put("lastTestedAt", it) }
                    mirror.lastTestError?.let { put("lastTestError", it) }
                })
            }
        })
    }.toString()

    private fun parse(raw: String): ReverseDownloadConfig {
        val json = JSONObject(raw)
        val mirrors = json.optJSONArray("mirrors")?.let { array ->
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val template = item.optString("urlTemplate").trim()
                    if (template.isEmpty()) continue
                    add(
                        MirrorSource(
                            id = item.optString("id").ifBlank { "custom-${System.nanoTime()}" },
                            name = item.optString("name").ifBlank { "未命名镜像" },
                            urlTemplate = template,
                            channel = runCatching {
                                MirrorChannel.valueOf(item.optString("channel"))
                            }.getOrDefault(MirrorChannel.FAST),
                            enabled = item.optBoolean("enabled", true),
                            speedBps = item.optLong("speedBps", -1L).takeIf { it >= 0 },
                            latencyMs = item.optLong("latencyMs", -1L).takeIf { it >= 0 },
                            lastTestedAt = item.optLong("lastTestedAt", -1L).takeIf { it >= 0 },
                            lastTestError = item.optString("lastTestError").takeIf { it.isNotBlank() },
                            apiCapable = item.optBoolean(
                                "apiCapable",
                                item.optString("id") !in API_INCAPABLE_IDS
                            )
                        )
                    )
                }
            }
        }.orEmpty().ifEmpty { ReverseDownloadConfig.DEFAULT_MIRRORS }

        return ReverseDownloadConfig(
            mode = runCatching { ReverseDownloadMode.valueOf(json.optString("mode")) }
                .getOrDefault(ReverseDownloadMode.OFFICIAL),
            filter = runCatching { MirrorFilter.valueOf(json.optString("filter")) }
                .getOrDefault(MirrorFilter.ALL),
            selectedMirrorId = json.optString("selectedMirrorId").takeIf { it.isNotBlank() },
            fallbackToOfficial = json.optBoolean("fallbackToOfficial", true),
            mirrors = mirrors,
            builtinVersion = json.optInt("builtinVersion", 0)
        )
    }

    private companion object {
        const val PREFS_NAME = "reverse_download_settings"
        const val KEY_CONFIG = "config"

        /** 已知不能稳定代理 api.github.com 的内置下载镜像；老配置没写 apiCapable 时据此兜底。 */
        val API_INCAPABLE_IDS = setOf(
            "gitproxy", "ghproxy-vip", "boki", "githubproxy-cc"
        )

        /** 低速、不稳定或被限流的旧内置线路，升级时从用户配置里清理掉。 */
        val RETIRED_BUILTIN_IDS = setOf(
            "ghfast", "monlor", "geekertao", "isteed",
            "idayer", "tvv", "chjina", "ghm", "crashmc"
        )
    }
}

data class DownloadCandidate(
    val label: String,
    val url: String,
    val mirrorId: String?
)
