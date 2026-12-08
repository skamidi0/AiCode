package com.aicode.feature.vscreen.backend

import com.aicode.feature.vscreen.domain.VScreenBackendPreference
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 通道策略偏好（与工具入参 `install_strategy` 对齐）。
 */
enum class VScreenChannelStrategy {
    /** 自动：按 Root → Shizuku → 系统安装器的顺序探测可用通道。 */
    AUTO,

    /** 仅系统安装/卸载器 Intent 路由副屏。 */
    SYSTEM,

    /** 仅 Shizuku Shell。 */
    SHIZUKU,

    /** 仅 Root Shell。 */
    ROOT;

    companion object {
        fun fromName(name: String?): VScreenChannelStrategy =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
    }
}

/**
 * 通道选择器：根据策略偏好与各通道实时可用性，解析本次任务应走的通道。
 *
 * 选择规则（AUTO）：
 * 1. Root Shell 可用 → ROOT_SHELL（uid 0，能力最强，但误卸载风险最高，仍需逐次审批与保护名单）；
 * 2. 否则 Shizuku Shell 可用 → SHIZUKU_SHELL；
 * 3. 否则系统安装器通道（非静默，界面路由副屏）。
 *
 * 指定明确策略时，对应通道不可用即返回 [VScreenChannelResult.Unavailable]，不降级到其它通道，
 * 避免模型误以为静默能力被满足。
 */
@Singleton
class VScreenPackageChannelRouter @Inject constructor(
    private val systemInstallerChannel: SystemInstallerChannel,
    private val shizukuShellChannel: ShizukuShellChannel,
    private val rootShellChannel: RootShellChannel
) {

    /** 返回本次请求候选通道（按优先级排序）；纯探测，不执行。 */
    suspend fun resolve(request: VScreenChannelRequest, strategy: VScreenChannelStrategy): List<VScreenPackageChannel> {
        val explicit = when (strategy) {
            VScreenChannelStrategy.SYSTEM -> listOf(systemInstallerChannel)
            VScreenChannelStrategy.SHIZUKU -> listOf(shizukuShellChannel)
            VScreenChannelStrategy.ROOT -> listOf(rootShellChannel)
            VScreenChannelStrategy.AUTO -> emptyList()
        }
        if (explicit.isNotEmpty()) return explicit

        return listOf(rootShellChannel, shizukuShellChannel, systemInstallerChannel).filter {
            runCatching { it.isAvailable(request) }.getOrDefault(false)
        }
    }

    /**
     * 执行通道分发：按候选顺序找到第一个可用通道并执行；
     * 全部不可用时返回首个 Unavailable；某通道失败则继续尝试下一候选（仅 AUTO 下）。
     */
    suspend fun dispatch(
        request: VScreenChannelRequest,
        strategy: VScreenChannelStrategy
    ): VScreenChannelResult {
        val candidates = resolve(request, strategy)
        if (candidates.isEmpty()) {
            return VScreenChannelResult.Unavailable(
                VScreenPackageBackend.SYSTEM_INSTALLER,
                "无可用包管理通道：Root / Shizuku / 系统安装器均不可用"
            )
        }

        var lastUnavailable: VScreenChannelResult.Unavailable? = null
        for (channel in candidates) {
            val available = runCatching { channel.isAvailable(request) }.getOrDefault(false)
            if (!available) {
                lastUnavailable = VScreenChannelResult.Unavailable(channel.backend, "通道不可用：${channel.backend}")
                continue
            }
            val result = channel.execute(request)
            // AUTO 下通道执行失败可继续下一候选；显式策略下首结果直接返回。
            if (result !is VScreenChannelResult.Failed || strategy != VScreenChannelStrategy.AUTO) {
                return result
            }
        }
        return lastUnavailable ?: VScreenChannelResult.Unavailable(
            VScreenPackageBackend.SYSTEM_INSTALLER,
            "候选通道均未受理本次任务"
        )
    }

    /** 设置页后端偏好 → 通道策略偏好映射（AUTO/SHIZUKU/ROOT 与现有 VScreenBackendPreference 对齐）。 */
    fun mapPreference(preference: VScreenBackendPreference): VScreenChannelStrategy = when (preference) {
        VScreenBackendPreference.AUTO -> VScreenChannelStrategy.AUTO
        VScreenBackendPreference.SHIZUKU -> VScreenChannelStrategy.SHIZUKU
        VScreenBackendPreference.ROOT -> VScreenChannelStrategy.ROOT
    }
}
