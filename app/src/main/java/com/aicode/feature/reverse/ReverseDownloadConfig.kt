package com.aicode.feature.reverse

import java.util.UUID

/** 下载模式：官方直连、固定镜像、或按测速自动择优。 */
enum class ReverseDownloadMode(val label: String) {
    OFFICIAL("官方 GitHub"),
    MIRROR("镜像"),
    AUTO("自动择优")
}

/** 镜像通道。自动择优时可以只从高速或稳定通道里挑。 */
enum class MirrorChannel(val label: String) {
    FAST("高速"),
    STABLE("稳定")
}

enum class MirrorFilter(val label: String) {
    ALL("全部通道"),
    FAST("高速通道"),
    STABLE("稳定通道")
}

/**
 * 一个 GitHub 下载镜像。模板支持两种占位符：
 * - `{url}`：完整原始 URL（含 https://）
 * - `{url_no_scheme}`：去掉 `https://` 的原始 URL，适合 `api.gitproxy.dev` 这类路径式代理
 *
 * 不写占位符时按“前缀 + 原始 URL”处理，方便用户直接粘贴常见镜像域名。
 */
data class MirrorSource(
    val id: String,
    val name: String,
    val urlTemplate: String,
    val channel: MirrorChannel = MirrorChannel.FAST,
    val enabled: Boolean = true,
    val speedBps: Long? = null,
    val latencyMs: Long? = null,
    val lastTestedAt: Long? = null,
    val lastTestError: String? = null,
    /** 是否能稳定代理 api.github.com；纯下载镜像设 false，检查更新时自动跳过，避免白等超时。 */
    val apiCapable: Boolean = true
) {
    fun buildUrl(originalUrl: String): String {
        val template = urlTemplate.trim()
        if (template.isEmpty()) return originalUrl
        val noScheme = originalUrl.removePrefix("https://").removePrefix("http://")
        return when {
            template.contains("{url_no_scheme}") -> template.replace("{url_no_scheme}", noScheme)
            template.contains("{url}") -> template.replace("{url}", originalUrl)
            template.endsWith("/") -> template + originalUrl
            else -> "$template/$originalUrl"
        }
    }

    val speedLabel: String
        get() {
            if (!lastTestError.isNullOrBlank()) return "测速失败"
            val bps = speedBps ?: return "未测速"
            val mbps = bps / 1024.0 / 1024.0
            val latency = latencyMs?.let { " · ${it}ms" }.orEmpty()
            return if (mbps >= 1) "%.1f MB/s%s".format(mbps, latency)
            else "%.0f KB/s%s".format(bps / 1024.0, latency)
        }
}

data class ReverseDownloadConfig(
    val mode: ReverseDownloadMode = ReverseDownloadMode.OFFICIAL,
    val filter: MirrorFilter = MirrorFilter.ALL,
    val selectedMirrorId: String? = DEFAULT_MIRRORS.first().id,
    val fallbackToOfficial: Boolean = true,
    val mirrors: List<MirrorSource> = DEFAULT_MIRRORS,
    /** 内置镜像版本；老用户升级时据此补入新增内置线路，0 表示尚未迁移。 */
    val builtinVersion: Int = 0
) {
    fun activeMirror(): MirrorSource? =
        mirrors.firstOrNull { it.id == selectedMirrorId && it.enabled }
            ?: mirrors.firstOrNull { it.enabled }

    fun autoMirrors(): List<MirrorSource> =
        mirrors.filter { mirror ->
            mirror.enabled && when (filter) {
                MirrorFilter.ALL -> true
                MirrorFilter.FAST -> mirror.channel == MirrorChannel.FAST
                MirrorFilter.STABLE -> mirror.channel == MirrorChannel.STABLE
            }
        }.sortedWith(
            compareByDescending<MirrorSource> { it.speedBps ?: 0L }
                .thenBy { it.latencyMs ?: Long.MAX_VALUE }
        )

    companion object {
    /** 内置镜像版本：新增/剔除内置线路时 +1，老用户下次加载配置会自动同步。 */
    const val BUILTIN_VERSION = 6

    /**
     * 2026-11-30 两轮 radare2 Release 前 1 MiB 实测（KB/s）：
     * GitProxy 574.7、Boki 516.6、GHProxy VIP 441.3、GitHubProxy CC 410.2、
     * GH-Proxy 405.1、GH-Proxy Org 266.5。
     *
     * Idayer 两轮均 429 限流；TVV、GHM、Chjina、CrashMC 掉速或长期处于低速区间，
     * 已从内置列表清理。纯下载镜像代理 api.github.com 会被限流/403，因此 apiCapable=false。
     */
    val DEFAULT_MIRRORS: List<MirrorSource> = listOf(
        MirrorSource(
            id = "gitproxy",
            name = "GitProxy",
            urlTemplate = "https://api.gitproxy.dev/{url_no_scheme}",
            channel = MirrorChannel.STABLE,
            apiCapable = false
        ),
        MirrorSource(
            id = "boki",
            name = "Boki",
            urlTemplate = "https://github.boki.moe/{url}",
            channel = MirrorChannel.FAST,
            apiCapable = false
        ),
        MirrorSource(
            id = "ghproxy-vip",
            name = "GHProxy VIP",
            urlTemplate = "https://ghproxy.vip/{url}",
            channel = MirrorChannel.FAST,
            apiCapable = false
        ),
        MirrorSource(
            id = "githubproxy-cc",
            name = "GitHubProxy CC",
            urlTemplate = "https://githubproxy.cc/{url}",
            channel = MirrorChannel.FAST,
            apiCapable = false
        ),
        MirrorSource(
            id = "gh-proxy",
            name = "GH-Proxy",
            urlTemplate = "https://gh-proxy.com/{url}",
            channel = MirrorChannel.FAST
        ),
        MirrorSource(
            id = "ghproxy-org",
            name = "GH-Proxy Org",
            urlTemplate = "https://gh-proxy.org/{url}",
            channel = MirrorChannel.FAST
        )
    )

    fun newMirror(name: String, template: String, channel: MirrorChannel): MirrorSource =
        MirrorSource(
            id = "custom-${UUID.randomUUID()}",
            name = name.trim(),
            urlTemplate = template.trim(),
            channel = channel
        )
    }
}

/** 一条可下载的上游 Release 资产。 */
data class ReverseReleaseInfo(
    val toolId: String,
    val version: String,
    val assetName: String,
    val downloadUrl: String,
    val releaseUrl: String,
    val sha256: String? = null,
    val publishedAt: String? = null
)
