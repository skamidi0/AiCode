package com.aicode.feature.vscreen.backend

import android.content.Context
import com.aicode.core.util.FileLogger
import com.aicode.feature.agent.domain.shizuku.ShizukuManager
import com.aicode.feature.agent.domain.shizuku.ShizukuState
import com.aicode.feature.root.domain.RootSettingsRepository
import com.aicode.feature.root.domain.RootShell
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
        val supported = if (shellReady) {
            base.supported + VScreenCapability.INPUT_INJECT + VScreenCapability.NODE_READ
        } else {
            emptySet()
        }
        return base.copy(
            type = VScreenBackendType.SHIZUKU,
            available = shellReady && base.available,
            supported = supported,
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

        // 冷启动瞬间任务可能尚未在 dumpsys 中完成归类；在短窗口内多次查询，避免首次快照未命中即误报主屏。
        val matchedTask = runBlocking(Dispatchers.IO) {
            repeat(LAUNCH_POLL_ATTEMPTS) { attempt ->
                if (attempt > 0) delay(LAUNCH_POLL_INTERVAL_MS) else delay(LAUNCH_FIRST_SETTLE_MS)
                val task = queryTasks(sessionId).firstOrNull { matchesTargetTask(it, packageName) }
                if (task != null) return@runBlocking task
            }
            null
        }
        return if (matchedTask != null) {
            LaunchAppResult(
                ok = true, taskInfo = matchedTask, onSecondaryDisplay = true,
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

    override fun inputInjector(sessionId: String): VScreenInputInjector {
        if (shizukuNotReady() || owner.displayId <= 0) return UnavailableInputInjector()
        return ReflectionInputInjector(
            displayId = { owner.displayId },
            logicalWidth = { owner.logicalWidthPx },
            logicalHeight = { owner.logicalHeightPx }
        )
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

    private fun matchesTargetTask(task: VScreenTaskInfo, packageName: String): Boolean {
        if (task.topPackage == packageName) return true
        val activity = task.topActivity ?: return false
        if (activity.startsWith("$packageName/")) return true
        if ("/" in activity) {
            val activityPkg = activity.substringBefore('/')
            return activityPkg == packageName
        }
        // 兼容 dumpsys 组件打印全限定类名（package.Class）的记录。
        return packageName.isNotBlank() && activity.startsWith("$packageName.")
    }

    private fun parseTasks(output: String, displayId: Int): List<VScreenTaskInfo> {
        val taskRegex = Regex("#(\\d+)")
        val displayIdRegex = Regex("(?:mDisplayId|displayId|Display)\\s*[=:]\\s*(\\d+)")
        val componentRegex = Regex("([A-Za-z0-9_][A-Za-z0-9_.]*)/([A-Za-z0-9_.$]+)")
        val results = mutableListOf<VScreenTaskInfo>()
        var currentTaskId: Int? = null
        var currentDisplayId: Int? = null
        var currentPackage: String? = null
        var currentActivity: String? = null

        fun flushTask() {
            val taskId = currentTaskId
            val taskDisplay = currentDisplayId
            val activity = currentActivity
            if (taskId != null && taskDisplay != null && activity != null && taskDisplay == displayId) {
                results.add(
                    VScreenTaskInfo(
                        taskId = taskId,
                        displayId = taskDisplay,
                        topPackage = currentPackage,
                        topActivity = activity
                    )
                )
            }
        }

        output.lineSequence().forEach { rawLine ->
            val line = rawLine.trim()
            if (line.isEmpty()) return@forEach
            runCatching {
                val taskMatch = taskRegex.find(line)
                if (taskMatch != null) {
                    flushTask()
                    currentTaskId = taskMatch.groupValues.getOrNull(1)?.toIntOrNull()
                    currentDisplayId = null
                    currentPackage = null
                    currentActivity = null
                }

                val displayMatch = displayIdRegex.find(line)
                if (displayMatch != null) {
                    currentDisplayId = displayMatch.groupValues.getOrNull(1)?.toIntOrNull()
                }

                val componentMatch = componentRegex.find(line)
                if (componentMatch != null) {
                    val pkg = componentMatch.groupValues.getOrNull(1)
                    val activityClass = componentMatch.groupValues.getOrNull(2)
                    currentPackage = pkg
                    currentActivity = when {
                        pkg != null && activityClass != null -> "$pkg/$activityClass"
                        else -> componentMatch.groupValues.getOrNull(0)
                    }
                }
            }.onFailure {
                FileLogger.w(TAG, "dumpsys task line skipped: ${it.message}")
            }
        }
        flushTask()
        return results
    }

    private companion object {
        const val TAG = "ShizukuVScreenBackend"
        const val DEFAULT_TIMEOUT_MS = 120_000L
        const val LAUNCH_POLL_ATTEMPTS = 4
        const val LAUNCH_FIRST_SETTLE_MS = 350L
        const val LAUNCH_POLL_INTERVAL_MS = 350L
        const val MAX_DETAIL_CHARS = 300
        const val DIAG_SHELL_READY = "shellReady"
    }
}

/**
 * Root 后端：包管理走独立 Shell 通道；可信虚拟显示由 Root 常驻 `app_process` 桥持有。
 *
 * 当前 App 进程不能把 Surface/Binder 传给一次性 su shell 命令长期保存；因此这里只保留 Root
 * 会话探测、诊断与回退骨架，Display 创建/帧句柄的常驻桥需要独立进程桥接完成后接入。
 */
@Singleton
class RootVScreenBackend @Inject constructor(
    owner: InProcessDisplayOwner,
    private val rootSettingsRepository: RootSettingsRepository
) : InProcessVScreenBackend(owner) {

    override val type: VScreenBackendType = VScreenBackendType.ROOT

    override fun probe(): BackendCapabilities {
        val settings = rootSettingsRepository.current()
        val switchEnabled = settings.enabled
        val suReady = settings.suReady
        val shellReady = runBlocking(Dispatchers.IO) {
            RootShell.lastKnownStatus()?.ready == true || RootShell.detect().ready
        }
        val rootReady = switchEnabled && suReady && shellReady
        val base = super.probe()
        return base.copy(
            type = VScreenBackendType.ROOT,
            available = rootReady && base.available,
            supported = if (rootReady) base.supported + VScreenCapability.INPUT_INJECT + VScreenCapability.NODE_READ else emptySet(),
            diagnostics = base.diagnostics + mapOf(
                "rootEnabled" to switchEnabled.toString(),
                "rootSuReady" to suReady.toString(),
                "rootShellReady" to shellReady.toString()
            )
        )
    }

    override fun inputInjector(sessionId: String): VScreenInputInjector {
        if (!rootReady() || owner.displayId <= 0) return UnavailableInputInjector()
        return ReflectionInputInjector(
            displayId = { owner.displayId },
            logicalWidth = { owner.logicalWidthPx },
            logicalHeight = { owner.logicalHeightPx }
        )
    }

    private fun rootReady(): Boolean {
        val settings = rootSettingsRepository.current()
        if (!settings.enabled || !settings.suReady) return false
        return runBlocking(Dispatchers.IO) {
            RootShell.lastKnownStatus()?.ready == true || RootShell.detect().ready
        }
    }
}

/** 未绑定后端时的空实现；会话状态机在未挂载后端时使用。 */
class NoneVScreenBackend @Inject constructor() : UnavailableBackend(VScreenBackendType.NONE)
