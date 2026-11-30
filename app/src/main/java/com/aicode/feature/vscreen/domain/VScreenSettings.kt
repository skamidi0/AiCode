package com.aicode.feature.vscreen.domain

/** 虚拟屏特权通道：与参考项目一致，二选一使用 Shizuku 或 Root。 */
enum class VScreenChannel {
    SHIZUKU,
    ROOT
}

/** 虚拟屏页面持久化设置。 */
data class VScreenSettings(
    val enabled: Boolean = false,
    val channel: VScreenChannel = VScreenChannel.SHIZUKU
)
