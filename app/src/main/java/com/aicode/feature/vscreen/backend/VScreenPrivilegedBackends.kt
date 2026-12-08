package com.aicode.feature.vscreen.backend

import javax.inject.Inject

/**
 * Phase 1 特权后端占位实现。
 *
 * 约束（报告 §1.2、任务约束 2）：本期不实现 Shizuku 专用 UserService / AIDL 长连接，
 * 也不实现 Root 常驻 `app_process` / su Bridge。下列类只提供 [VScreenBackend] 接口骨架，
 * 探测结果明确标注能力不可用，特权方法返回缺失结果，禁止伪造 Root/Shizuku 特权能力。
 */
internal abstract class UnavailableBackend(
    override val type: VScreenBackendType
) : VScreenBackend {

    final override fun probe(): BackendCapabilities = BackendCapabilities(
        type = type,
        available = false,
        supported = emptySet(),
        diagnostics = mapOf(
            DIAG_IMPL to DIAG_NOT_IMPLEMENTED,
            DIAG_NOTE to "Phase 1 仅保留接口骨架；常驻特权通道待后续阶段接入。"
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
        const val DIAG_NOT_IMPLEMENTED = "not_implemented_phase1"
        const val DIAG_NOTE = "note"
    }
}

/** Shizuku 后端占位：专用 UserService / AIDL 通道后续阶段实现。 */
class ShizukuVScreenBackend @Inject constructor() : UnavailableBackend(VScreenBackendType.SHIZUKU)

/** Root 后端占位：常驻 Bridge / app_process 进程后续阶段实现。 */
class RootVScreenBackend @Inject constructor() : UnavailableBackend(VScreenBackendType.ROOT)

/** 未绑定后端时的空实现；会话状态机在未挂载后端时使用。 */
class NoneVScreenBackend @Inject constructor() : UnavailableBackend(VScreenBackendType.NONE)
