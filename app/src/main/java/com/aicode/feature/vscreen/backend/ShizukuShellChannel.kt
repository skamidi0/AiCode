package com.aicode.feature.vscreen.backend

import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.vscreen.domain.VScreenPackageAction
import javax.inject.Inject

/**
 * Shizuku Shell 通道：以 Shizuku 授权身份执行 `pm install` / `pm uninstall`。
 *
 * 后端未就绪（未安装 / 未运行 / 未授权）时返回 [VScreenChannelResult.Unavailable]，
 * 不伪造成功；命令由 [ShellCommandBuilder] 从结构化字段内部生成。
 */
class ShizukuShellChannel @Inject constructor(
    private val shizukuManager: ShizukuManager
) : VScreenPackageChannel {

    override val backend: VScreenPackageBackend = VScreenPackageBackend.SHIZUKU_SHELL

    override suspend fun isAvailable(request: VScreenChannelRequest): Boolean =
        shizukuManager.state.value == ShizukuState.READY

    override suspend fun execute(request: VScreenChannelRequest): VScreenChannelResult {
        if (shizukuManager.state.value != ShizukuState.READY) {
            return VScreenChannelResult.Unavailable(
                backend,
                "Shizuku 未就绪：${shizukuManager.state.value}"
            )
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
            shizukuManager.runCommand(command, DEFAULT_TIMEOUT_MS)
        }.getOrElse {
            return VScreenChannelResult.Failed(backend, channelFailureCode(request.action), "Shizuku 命令执行异常：${it.message}")
        }

        return if (result.exitCode == 0) {
            VScreenChannelResult.Started(backend, result.output.trim().ifBlank { "Shizuku pm 命令执行成功" })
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
