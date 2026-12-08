package com.aicode.feature.vscreen.backend

import android.graphics.Bitmap

/** 虚拟屏后端类型；NONE 表示未绑定任何后端（纯骨架 / 降级状态）。 */
enum class VScreenBackendType {
    ROOT,
    SHIZUKU,
    NONE
}

/** 后端可提供的能力；探测结果按能力粒度上报，避免工具误以为后端支持全部操作。 */
enum class VScreenCapability {
    /** 创建独立虚拟显示（VirtualDisplay / VirtualDisplayConfig）。 */
    DISPLAY_CREATE,

    /** 通过 ImageReader 持续捕获预览帧。 */
    FRAME_CAPTURE,

    /** 读取副屏无障碍节点树。 */
    NODE_READ,

    /** 向目标 Display 定向注入触摸 / 按键事件。 */
    INPUT_INJECT,

    /** 静默或通道化安装 APK。 */
    PACKAGE_INSTALL,

    /** 静默或通道化卸载应用。 */
    PACKAGE_UNINSTALL
}

/** 后端探测结果；[diagnostics] 保留 Flag、SDK、ROM、降级原因等诊断信息，供设置页展示。 */
data class BackendCapabilities(
    val type: VScreenBackendType,
    val available: Boolean,
    val supported: Set<VScreenCapability>,
    val diagnostics: Map<String, String> = emptyMap()
) {
    fun supports(capability: VScreenCapability): Boolean = available && capability in supported
}

/** 创建会话所需的显示参数；尺寸 px，密度 dpi。 */
data class VScreenSessionConfig(
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val rotation: Int = 0
)

/** 后端查询到的任务信息；与纯判定模型 [com.aicode.feature.vscreen.domain.VScreenTaskLanding] 对齐字段。 */
data class VScreenTaskInfo(
    val taskId: Int,
    val displayId: Int,
    val topPackage: String?,
    val topActivity: String?
)

/** 最新一帧的不可变快照；Bitmap 由帧泵持有，这里只传递引用，不保留历史帧队列。 */
data class VScreenFrameSnapshot(
    val bitmap: Bitmap?,
    val frameVersion: Long,
    val capturedAtMs: Long,
    val rotation: Int,
    val logicalWidth: Int,
    val logicalHeight: Int
)

/** 会话句柄；displayId 为后端创建的虚拟显示标识，校验任务落点时使用。 */
data class SessionHandle(
    val sessionId: String,
    val displayId: Int,
    val logicalWidth: Int,
    val logicalHeight: Int
)

/** 后端通用调用结果；成功/失败都携带稳定错误标识，文案仅作展示。 */
sealed class BackendResult {
    abstract val success: Boolean
    abstract val code: String
    abstract val message: String

    data class Ok(override val message: String = "") : BackendResult() {
        override val success: Boolean = true
        override val code: String = CODE_OK
    }

    data class Fail(
        override val code: String,
        override val message: String
    ) : BackendResult() {
        override val success: Boolean = false
    }

    companion object {
        const val CODE_OK = "OK"
        const val CODE_CAPABILITY_UNAVAILABLE = "CAPABILITY_UNAVAILABLE"
        const val CODE_SESSION_INACTIVE = "SESSION_INACTIVE"
        const val CODE_GENERATION_EXPIRED = "GENERATION_EXPIRED"
        const val CODE_LAUNCHED_ON_MAIN_DISPLAY = "LAUNCHED_ON_MAIN_DISPLAY"
        const val CODE_DISPLAY_REJECTED = "DISPLAY_REJECTED"
        const val CODE_UNAVAILABLE = "BACKEND_UNAVAILABLE"

        /** 普通应用进程缺少 ADD_TRUSTED_DISPLAY，系统拒绝创建受信任虚拟显示；进程内 DisplayManager 不可行。 */
        const val CODE_TRUSTED_DISPLAY_DENIED = "TRUSTED_DISPLAY_DENIED"

        /** 定向输入事件反射/注入调用失败（反射缺失、注入返回 false、坐标越界等）；不得伪造成功。 */
        const val CODE_INPUT_INJECT_FAILED = "INPUT_INJECT_FAILED"

        /** 副屏无障碍服务尚未连接，节点读取与定向 SET_TEXT 不可用。 */
        const val CODE_A11Y_NOT_READY = "A11Y_NOT_READY"
    }
}

/** 创建会话结果；失败时 [session] 为 null，[capabilities] 保留本次探测到的能力面。 */
data class CreateSessionResult(
    val ok: Boolean,
    val session: SessionHandle?,
    val capabilities: BackendCapabilities,
    val code: String,
    val message: String
)

/** 启动应用结果；[onSecondaryDisplay] 为 false 表示任务落点校验未通过。 */
data class LaunchAppResult(
    val ok: Boolean,
    val taskInfo: VScreenTaskInfo?,
    val onSecondaryDisplay: Boolean,
    val code: String,
    val message: String
)
