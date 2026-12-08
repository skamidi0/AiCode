package com.aicode.feature.vscreen.domain

/**
 * 虚拟屏会话与后端业务错误码。
 *
 * 错误码在 domain/backend 与工具层之间稳定传递；消息文案仅作展示，不参与分支判断。
 * 每个码都对应报告 §5.2 / §5.3 列出的真实失败场景，避免把不同原因的失败笼统归为 UNKNOWN。
 */
enum class VScreenErrorCode {
    /** 当前会话未建立，或会话已停止。 */
    SESSION_INACTIVE,

    /** 迟到请求携带的 generation 与当前会话代际不一致（旧会话重放）。 */
    GENERATION_EXPIRED,

    /** 用户持有输入租约，Agent 输入请求被拒绝。 */
    LEASE_HELD_BY_USER,

    /** 后端不可用（未探测到 Root/Shizuku，或进程内 Display 创建被系统拒绝）。 */
    BACKEND_UNAVAILABLE,

    /** 虚拟显示被系统移除（onDisplayRemoved 或 Surface 失效）。 */
    DISPLAY_REMOVED,

    /** 后端 Binder / 常驻 Bridge 死亡。 */
    BINDER_DIED,

    /** 会话空闲超时，资源已释放。 */
    IDLE_TIMEOUT,

    /** 目标应用不支持当前副屏尺寸，被 Letterbox 或拒绝缩放。 */
    UNSUPPORTED_RESIZE,

    /** 启动后任务落在默认（主）显示上，不得伪装成功。 */
    LAUNCHED_ON_MAIN_DISPLAY,

    /** 系统拒绝在副屏创建/启动内容（Display reject、Activity 启动被拒）。 */
    DISPLAY_REJECTED,

    /** 普通应用进程缺少 ADD_TRUSTED_DISPLAY，系统拒绝创建受信任虚拟显示。 */
    TRUSTED_DISPLAY_DENIED,

    /** 包名格式非法、受保护，或命中禁止名单。 */
    INVALID_PACKAGE,

    /** 目标能力后端未提供（节点读取、输入注入、静默安装/卸载等）。 */
    CAPABILITY_UNAVAILABLE,

    /** 参数越界（坐标、尺寸、方向角等）。 */
    INVALID_ARGUMENT,

    /** 未归类的运行期错误；[detail] 记录原始异常摘要。 */
    UNKNOWN;

    companion object {
        fun fromName(name: String?): VScreenErrorCode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: UNKNOWN
    }
}

/** 稳定的人类可读说明；工具层可直接展示，不依赖 Android 资源。 */
fun VScreenErrorCode.toFriendlyMessage(): String = when (this) {
    VScreenErrorCode.SESSION_INACTIVE -> "虚拟屏会话未建立，请先创建会话。"
    VScreenErrorCode.GENERATION_EXPIRED -> "会话已更新，旧操作已过期，请重新读取屏幕状态后再操作。"
    VScreenErrorCode.LEASE_HELD_BY_USER -> "当前由用户接管控制，Agent 输入已暂停。"
    VScreenErrorCode.BACKEND_UNAVAILABLE -> "虚拟屏后端不可用，请检查 Root 或 Shizuku 授权状态。"
    VScreenErrorCode.DISPLAY_REMOVED -> "虚拟显示已被系统移除，会话已释放。"
    VScreenErrorCode.BINDER_DIED -> "后端连接已中断，会话需要重建。"
    VScreenErrorCode.IDLE_TIMEOUT -> "会话空闲超时，资源已自动释放。"
    VScreenErrorCode.UNSUPPORTED_RESIZE -> "目标应用不支持副屏当前尺寸，无法调整窗口。"
    VScreenErrorCode.LAUNCHED_ON_MAIN_DISPLAY -> "应用被系统带回主屏，未在副屏运行。"
    VScreenErrorCode.DISPLAY_REJECTED -> "系统拒绝在副屏启动该内容。"
    VScreenErrorCode.TRUSTED_DISPLAY_DENIED -> "普通应用缺少 ADD_TRUSTED_DISPLAY，受信任虚拟屏需由 Root/Shell 特权常驻桥创建。"
    VScreenErrorCode.INVALID_PACKAGE -> "包名非法、受保护或已被禁止。"
    VScreenErrorCode.CAPABILITY_UNAVAILABLE -> "当前后端不提供该能力。"
    VScreenErrorCode.INVALID_ARGUMENT -> "操作参数越界或格式不正确。"
    VScreenErrorCode.UNKNOWN -> "虚拟屏操作失败，请查看日志获取详情。"
}
