package com.aicode.feature.vscreen.backend

import com.aicode.feature.vscreen.domain.VScreenGeometry
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 进程内后端骨架：包装 [InProcessDisplayOwner]，实现 [VScreenBackend] 接口。
 *
 * Phase 1 进程内链路只保证 Display 创建骨架与常驻帧泵；应用启动、任务轮询、节点读取、
 * 定向输入注入与包管理通道均返回能力不可用，留给后续特权后端与控制工具阶段落地。
 */
@Singleton
open class InProcessVScreenBackend @Inject constructor(
    protected val owner: InProcessDisplayOwner
) : VScreenBackend {

    override val type: VScreenBackendType = VScreenBackendType.NONE

    private var activeSessionId: String? = null

    override fun probe(): BackendCapabilities {
        val supported = buildSet {
            add(VScreenCapability.FRAME_CAPTURE)
            if (owner.active) add(VScreenCapability.DISPLAY_CREATE)
        }
        return BackendCapabilities(
            type = type,
            available = owner.active,
            supported = supported,
            diagnostics = owner.diagnostics + (DIAG_IMPL to DIAG_IN_PROCESS)
        )
    }

    override fun createSession(config: VScreenSessionConfig): CreateSessionResult {
        val result = owner.create(config)
        val capabilities = probe()
        if (!result.ok) {
            return CreateSessionResult(
                ok = false,
                session = null,
                capabilities = capabilities,
                code = result.code,
                message = result.message
            )
        }
        val sessionId = UUID.randomUUID().toString()
        activeSessionId = sessionId
        val (logicalW, logicalH) = VScreenGeometry.logicalSize(
            result.physicalWidth, result.physicalHeight, config.rotation
        )
        return CreateSessionResult(
            ok = true,
            session = SessionHandle(
                sessionId = sessionId,
                displayId = result.displayId,
                logicalWidth = logicalW,
                logicalHeight = logicalH
            ),
            capabilities = capabilities,
            code = BackendResult.CODE_OK,
            message = result.message
        )
    }

    override fun closeSession(sessionId: String) {
        if (activeSessionId == null || activeSessionId == sessionId) {
            activeSessionId = null
            owner.release()
        }
    }

    override fun launchApp(
        sessionId: String,
        packageName: String,
        uri: String?
    ): LaunchAppResult = LaunchAppResult(
        ok = false,
        taskInfo = null,
        onSecondaryDisplay = false,
        code = BackendResult.CODE_CAPABILITY_UNAVAILABLE,
        message = "进程内骨架尚未实现应用启动与任务落点轮询。"
    )

    override fun queryTasks(sessionId: String): List<VScreenTaskInfo> = emptyList()

    override fun captureFrame(sessionId: String): VScreenFrameSnapshot? = owner.captureFrame()

    override fun inputInjector(sessionId: String): VScreenInputInjector = UnavailableInputInjector()

    override fun release() {
        activeSessionId = null
        owner.release()
    }

    private companion object {
        const val DIAG_IMPL = "impl"
        const val DIAG_IN_PROCESS = "in_process"
    }
}
