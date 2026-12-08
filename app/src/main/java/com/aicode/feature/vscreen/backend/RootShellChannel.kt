package com.aicode.feature.vscreen.backend

import com.aicode.feature.root.domain.RootSettingsRepository
import com.aicode.feature.root.domain.RootShell
import com.aicode.feature.vscreen.domain.VScreenPackageAction
import javax.inject.Inject

/**
 * Root Shell 通道：以 uid 0 执行 `pm install` / `pm uninstall`。
 *
 * 仅当 Root 总开关开启且设备已拿到 uid 0 时可用；否则返回 [VScreenChannelResult.Unavailable]。
 * 命令同样由 [ShellCommandBuilder] 内部生成，模型不接触命令字符串。
 */
class RootShellChannel @Inject constructor(
    private val rootSettingsRepository: RootSettingsRepository
) : VScreenPackageChannel {

    override val backend: VScreenPackageBackend = VScreenPackageBackend.ROOT_SHELL

    override suspend fun isAvailable(request: VScreenChannelRequest): Boolean {
        val settings = rootSettingsRepository.current()
        if (!settings.enabled || !settings.suReady) return false
        return RootShell.lastKnownStatus()?.ready == true || RootShell.detect().ready
    }

    override suspend fun execute(request: VScreenChannelRequest): VScreenChannelResult {
        val settings = rootSettingsRepository.current()
        if (!settings.enabled || !settings.suReady) {
            return VScreenChannelResult.Unavailable(backend, "Root 未开启或设备未获得 uid 0")
        }
        val status = RootShell.lastKnownStatus() ?: RootShell.detect()
        if (!status.ready) {
            return VScreenChannelResult.Unavailable(backend, "Root 状态不可用：${status.detail}")
        }

        val command = runCatching {
            when (request.action) {
                VScreenPackageAction.INSTALL_APK -> {
                    val path = request.cachedApk?.absolutePath
                        ?: return VScreenChannelResult.Failed(backend, "INSTALL_FAILED", "缺少待安装 APK 缓存文件")
                    ShellCommandBuilder.installCommand(path)
                }
                VScreenPackageAction.UNINSTALL_PACKAGE ->
                    ShellCommandBuilder.uninstallCommand(request.packageName)
            }
        }.getOrElse {
            return VScreenChannelResult.Failed(backend, "PACKAGE_INVALID", it.message ?: "命令参数非法")
        }

        val result = runCatching {
            RootShell.run(command, DEFAULT_TIMEOUT_MS)
        }.getOrElse {
            return VScreenChannelResult.Failed(backend, channelFailureCode(request.action), "Root 命令执行异常：${it.message}")
        }

        return if (result.exitCode == 0) {
            VScreenChannelResult.Started(backend, result.output.trim().ifBlank { "Root pm 命令执行成功" })
        } else {
            VScreenChannelResult.Failed(
                backend,
                channelFailureCode(request.action),
                "退出码 ${result.exitCode}：${result.output.trim().take(MAX_DETAIL_CHARS)}"
            )
        }
    }

    private fun channelFailureCode(action: VScreenPackageAction): String =
        when (action) {
            VScreenPackageAction.INSTALL_APK -> "INSTALL_FAILED"
            VScreenPackageAction.UNINSTALL_PACKAGE -> "UNINSTALL_FAILED"
        }

    companion object {
        private const val DEFAULT_TIMEOUT_MS = 120_000L
        private const val MAX_DETAIL_CHARS = 300
    }
}
