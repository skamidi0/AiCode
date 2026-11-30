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
        val raw = prefs.getString(KEY_CONFIG, null) ?: return ReverseDownloadConfig()
        return runCatching { parse(raw) }.getOrElse { ReverseDownloadConfig() }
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
    fun candidatesFor(originalUrl: String): List<DownloadCandidate> {
        val config = load()
        val mirrors = when (config.mode) {
            ReverseDownloadMode.OFFICIAL -> emptyList()
            ReverseDownloadMode.MIRROR -> listOfNotNull(config.activeMirror())
            ReverseDownloadMode.AUTO -> config.autoMirrors()
        }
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
        put("mirrors", JSONArray().apply {
            config.mirrors.forEach { mirror ->
                put(JSONObject().apply {
                    put("id", mirror.id)
                    put("name", mirror.name)
                    put("urlTemplate", mirror.urlTemplate)
                    put("channel", mirror.channel.name)
                    put("enabled", mirror.enabled)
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
                            lastTestError = item.optString("lastTestError").takeIf { it.isNotBlank() }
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
            mirrors = mirrors
        )
    }

    private companion object {
        const val PREFS_NAME = "reverse_download_settings"
        const val KEY_CONFIG = "config"
    }
}

data class DownloadCandidate(
    val label: String,
    val url: String,
    val mirrorId: String?
)
