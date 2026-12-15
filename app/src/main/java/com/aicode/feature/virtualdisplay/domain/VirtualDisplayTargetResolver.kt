package com.aicode.feature.virtualdisplay.domain

import android.view.Display

/**
 * 把工具/手势请求里的 display 选择解析成目标 Display；默认参数回退主屏。
 *
 * 本类不查询系统 Display，也不校验会话是否存在；无效或未提供的 displayId 只回退 [Display.DEFAULT_DISPLAY]。
 */
class VirtualDisplayTargetResolver private constructor() {
    companion object {
        const val DISPLAY_AUTO = "auto"
        const val DISPLAY_MAIN = "main"
        const val DISPLAY_VIRTUAL = "virtual"

        fun resolveDisplayId(requested: String?, displayId: Int?): Int {
            val normalized = requested?.trim().orEmpty().lowercase()
            if (displayId != null && VirtualDisplayRoutingPolicy.isVirtualDisplay(displayId)) return displayId
            return when (normalized) {
                DISPLAY_MAIN, "foreground", "physical" -> Display.DEFAULT_DISPLAY
                DISPLAY_VIRTUAL, "background" -> Display.INVALID_DISPLAY
                else -> Display.DEFAULT_DISPLAY
            }
        }

        fun isValidGestureTarget(displayId: Int): Boolean =
            displayId == Display.DEFAULT_DISPLAY || VirtualDisplayRoutingPolicy.isVirtualDisplay(displayId)

        /** 普通无障碍服务只能读取当前活动窗口根节点；虚拟 Display 节点树需要受信任 Display 或系统桥接。 */
        fun canResolveNodeTree(displayId: Int): Boolean = displayId == Display.DEFAULT_DISPLAY

        fun fallbackToMain(displayId: Int): Int =
            if (isValidGestureTarget(displayId)) displayId else Display.DEFAULT_DISPLAY
    }
}
