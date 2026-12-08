package com.aicode.feature.vscreen.backend

import android.content.Context
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.delay
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Phase 1 特权后端占位实现。
 *
 * Root 常驻 Bridge 仍未落地：Root 域命令只能经包管理 Shell 通道使用；虚拟显示任务查询、
 * 定向输入与节点读取在 Root 后端返回明确不可用，禁止伪造成功。Shizuku 后端复用进程内
 * ImageReader 帧泵，并通过 adb shell 身份完成应用启动与任务落点查询。
 */
abstract class UnavailableBackend(
    override val type: VScreenBackendType
) : VScreenBackend {

    final override fun probe(): BackendCapabilities = BackendCapabilities(
        type = type,
        available = false,
        supported = emptySet(),
        diagnostics = mapOf(
            DIAG_IMPL to DIAG_NOT_IMPLEMENTED,
            DIAG_NOTE to "常驻特权通道尚未接入；特权方法返回能力不可用错误码。"
        )
    )

    final override fun createSession(config: VScreenSessionConfig): CreateSessionResult {
        val capabilities = probe()
        return CreateSessionResult(
            ok = false,
            session = null,
            capabilities = capabilities,
            code = BackendResult.CODE_UNAVAILABLE,
            message = "当前后端通道尚未实现，无法创建会话。"
        )
    }

    final override fun closeSession(sessionId: String) = Unit

    final override fun launchApp(
        sessionId: String,
        packageName: String,
        uri: String?
    ): LaunchAppResult = LaunchAppResult(
        ok = false,
        taskInfo = null,
        onSecondaryDisplay = false,
        code = BackendResult.CODE_CAPABILITY_UNAVAILABLE,
        message = "当前后端通道不支持应用启动。"
    )

    final override fun queryTasks(sessionId: String): List<VScreenTaskInfo> = emptyList()

    final override fun captureFrame(sessionId: String): VScreenFrameSnapshot? = null

    final override fun inputInjector(sessionId: String): VScreenInputInjector = UnavailableInputInjector()

    final override fun release() = Unit

    companion object {
        const val DIAG_IMPL = "impl"
        const val DIAG_NOT_IMPLEMENTED = "not_implemented"
        const val DIAG_NOTE = "note"
    }
}

/**
 * Shizuku Shell 后端：虚拟显示与帧泵复用 [InProcessVScreenBackend]；应用启动、任务落点查询
 * 走 Shizuku 授权的 shell 命令。定向触摸与无障碍节点读取没有稳定的跨显示通道时，返回
 * [UnavailableInputInjector] / 能力缺失错误，不落到主屏冒充成功。
 */
@Singleton
class ShizukuVScreenBackend @Inject constructor(
    owner: InProcessDisplayOwner,
    private val shizukuManager: ShizukuManager,
    @ApplicationContext private val context: Context
) : InProcessVScreenBackend(owner) {

    override val type: VScreenBackendType = VScreenBackendType.SHIZUKU

    override fun probe(): BackendCapabilities {
        val shellReady = shizukuManager.state.value == ShizukuState.READY
        val base = super.probe()
        return base.copy(
            type = VScreenBackendType.SHIZUKU,
            available = shellReady && base.available,
            supported = if (shellReady) base.supported else emptySet(),
            diagnostics = base.diagnostics + (DIAG_SHELL_READY to shellReady.toString())
        )
    }

    override fun launchApp(
        sessionId: String,
        packageName: String,
        uri: String?
    ): LaunchAppResult {
        if (shizukuManager.state.value != ShizukuState.READY) {
            return unavailable("Shizuku 未就绪，无法向副屏启动应用。")
        }
        val displayId = activeDisplayId()
        if (displayId < 0) {
            return LaunchAppResult(
                ok = false, taskInfo = null, onSecondaryDisplay = false,
                code = BackendResult.CODE_SESSION_INACTIVE, message = "副屏 Display 尚未建立。"
            )
        }
        val intent = runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName)
        }.getOrNull() ?: return unavailable("系统未找到该应用的启动入口：$packageName")
        val component = intent.component ?: return unavailable("启动入口缺少 ComponentName：$packageName")
        val command = ShellCommandBuilder.amStartOnDisplay(component.flattenToShortString(), displayId)

        val result = runBlocking(Dispatchers.IO) {
            runCatching { shizukuManager.runCommand(command, DEFAULT_TIMEOUT_MS) }
        }.getOrElse {
            return unavailable("Shizuku 命令执行异常：${it.message}")
        }
        if (result.exitCode != 0) {
            return LaunchAppResult(
                ok = false, taskInfo = null, onSecondaryDisplay = false,
                code = BackendResult.CODE_DISPLAY_REJECTED,
                message = "启动命令退出码 ${result.exitCode}：${result.output.trim().take(MAX_DETAIL_CHARS)}"
            )
        }

        runBlocking(Dispatchers.IO) { delay(LAUNCH_SETTLE_MS) }
        val tasks = queryTasks(sessionId)
        val task = tasks.firstOrNull { it.topPackage == packageName || it.topActivity?.startsWith("$packageName/") == true }
        if (task != null) {
            return LaunchAppResult(
                ok = true, taskInfo = task, onSecondaryDisplay = true,
                code = BackendResult.CODE_OK, message = "应用已启动到副屏。"
            )
        }
        // 启动瞬间任务可能尚未在 dumpsys 中完成归类；短暂重试后再判定落点，避免冷启动误报主屏。
        runBlocking(Dispatchers.IO) { delay(LAUNCH_RETRY_DELAY_MS) }
        val retryTasks = queryTasks(sessionId)
        val retryTask = retryTasks.firstOrNull { it.topPackage == packageName || it.topActivity?.startsWith("$packageName/") == true }
        return if (retryTask != null) {
            LaunchAppResult(
                ok = true, taskInfo = retryTask, onSecondaryDisplay = true,
                code = BackendResult.CODE_OK, message = "应用已启动到副屏。"
            )
        } else {
            LaunchAppResult(
                ok = false, taskInfo = null, onSecondaryDisplay = false,
                code = BackendResult.CODE_LAUNCHED_ON_MAIN_DISPLAY,
                message = "未在副屏任务列表中校验到目标应用，已按落点校验失败处理。"
            )
        }
    }

    override fun queryTasks(sessionId: String): List<VScreenTaskInfo> {
        val displayId = activeDisplayId()
        if (displayId < 0 || shizukuNotReady()) return emptyList()
        val output = runBlocking(Dispatchers.IO) {
            runCatching { shizukuManager.runCommand("dumpsys activity activities", DEFAULT_TIMEOUT_MS) }
        }.getOrNull()?.output ?: return emptyList()
        return parseTasks(output, displayId)
    }

    private fun activeDisplayId(): Int = owner.displayId

    private fun shizukuNotReady(): Boolean = shizukuManager.state.value != ShizukuState.READY

    private fun unavailable(message: String): LaunchAppResult = LaunchAppResult(
        ok = false, taskInfo = null, onSecondaryDisplay = false,
        code = BackendResult.CODE_CAPABILITY_UNAVAILABLE, message = message
    )

    private fun parseTasks(output: String, displayId: Int): List<VScreenTaskInfo> {
        val taskRegex = Regex("#(\\d+)")
        val displayRegex = Regex("mDisplayId=(\\d+)")
        val componentRegex = Regex("([A-Za-z0-9_.]+)/([A-Za-z0-9_.$]+)")
        var currentTaskId: Int? = null
        var currentDisplayId: Int? = null
        return output.lineSequence().mapNotNull { line ->
            taskRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { taskId ->
                currentTaskId = taskId
                currentDisplayId = null
            }
            displayRegex.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { currentDisplayId = it }
            val component = componentRegex.find(line) ?: return@mapNotNull null
            val taskId = currentTaskId ?: return@mapNotNull null
            val taskDisplay = currentDisplayId ?: return@mapNotNull null
            if (taskDisplay != displayId) return@mapNotNull null
            VScreenTaskInfo(
                taskId = taskId,
                displayId = taskDisplay,
                topPackage = component.groupValues.getOrNull(1),
                topActivity = component.groupValues.getOrNull(0)
            )
        }.toList()
    }

    private companion object {
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val LAUNCH_SETTLE_MS = 700L
        const val LAUNCH_RETRY_DELAY_MS = 350L
        const val MAX_DETAIL_CHARS = 300
        const val DIAG_SHELL_READY = "shellReady"
    }
}

/** Root 后端占位：Root 包管理命令由独立 Shell 通道执行；虚拟屏特权能力仍返回不可用。 */
class RootVScreenBackend @Inject constructor() : UnavailableBackend(VScreenBackendType.ROOT)

/** 未绑定后端时的空实现；会话状态机在未挂载后端时使用。 */
class NoneVScreenBackend @Inject constructor() : UnavailableBackend(VScreenBackendType.NONE)
