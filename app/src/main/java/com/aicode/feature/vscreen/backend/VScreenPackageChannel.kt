package com.aicode.feature.vscreen.backend

import com.aicode.feature.vscreen.domain.VScreenPackageAction
import java.io.File

/**
 * 包管理通道类型。Tool 只选择策略偏好，实际通道由 [VScreenPackageChannelRouter] 按后端可用性解析。
 */
enum class VScreenPackageBackend {
    /** 系统安装/卸载器 Intent，路由到副屏展示（非静默，需用户在副屏确认）。 */
    SYSTEM_INSTALLER,

    /** Shizuku Shell：`pm install` / `pm uninstall`。 */
    SHIZUKU_SHELL,

    /** Root Shell：`pm install` / `pm uninstall`（uid 0）。 */
    ROOT_SHELL
}

/**
 * 单次通道执行结果。通道实现只负责把结构化字段转成内部命令 / Intent，
 * 不接收模型直接拼接的命令字符串。
 */
sealed class VScreenChannelResult {
    /** 通道已受理：安装器已拉起（等待用户确认），或 Shell 命令退出码为 0。 */
    data class Started(
        val backend: VScreenPackageBackend,
        val detail: String = ""
    ) : VScreenChannelResult()

    /** 通道能力当前不可用（后端未授权 / 未就绪 / 设备不支持）。 */
    data class Unavailable(
        val backend: VScreenPackageBackend,
        val reason: String
    ) : VScreenChannelResult()

    /** 通道执行失败：退出码非 0、安装器无响应、落点回到主屏等。 */
    data class Failed(
        val backend: VScreenPackageBackend,
        val errorCode: String,
        val detail: String
    ) : VScreenChannelResult()
}

/**
 * 通道执行上下文：副屏 displayId、APK 缓存文件（安装时）、目标包名（卸载时）。
 * 全部为结构化字段；命令字符串由通道内部生成并转义。
 */
data class VScreenChannelRequest(
    val action: VScreenPackageAction,
    val packageName: String,
    /** 安装时 APK 在 App 私有缓存目录中的绝对路径；卸载时为 null。 */
    val cachedApk: File? = null,
    /** 安装 APK 的原始来源描述（URI / 路径），仅用于审批摘要与审计，不参与命令拼接。 */
    val source: String = "",
    /** 目标副屏 displayId；系统安装器通道据此设置 launchDisplayId。 */
    val vscreenDisplayId: Int = -1,
    /** 卸载原因 / 安装备注，仅用于审计记录。 */
    val reason: String = ""
)

/**
 * 包管理通道契约。
 *
 * 实现分层：
 * 1. [SystemInstallerChannel] —— 系统安装/卸载器 Intent，`ActivityOptions.setLaunchDisplayId` 路由副屏；
 * 2. [ShizukuShellChannel] —— Shizuku Shell `pm` 命令；
 * 3. [RootShellChannel] —— Root Shell `pm` 命令。
 *
 * 安全边界：
 * - 模型只能提供结构化字段（包名、APK 路径、策略偏好），命令 / Intent 由通道内部拼装；
 * - Shell 通道后端不可用时返回 [VScreenChannelResult.Unavailable]，不伪造成功；
 * - 系统安装器落点若回到主屏，通道返回 [VScreenChannelResult.Failed]，错误码 `DISPLAY_MISMATCH`。
 */
interface VScreenPackageChannel {

    /** 本通道对应的后端类型。 */
    val backend: VScreenPackageBackend

    /** 后端当前是否具备执行该动作的能力（只读探测，不拉起安装器、不执行命令）。 */
    suspend fun isAvailable(request: VScreenChannelRequest): Boolean

    /** 执行安装 / 卸载。调用前必须已经通过用户高危审批。 */
    suspend fun execute(request: VScreenChannelRequest): VScreenChannelResult
}
