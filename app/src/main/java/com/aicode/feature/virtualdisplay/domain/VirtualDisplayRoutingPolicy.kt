package com.aicode.feature.virtualdisplay.domain

import android.view.Display
import java.util.Locale

/**
 * 主屏 / 后台虚拟屏路由契约。
 *
 * 规则从 Eta `CanvasRoutingPolicy` 裁剪移植：系统界面、本应用自身、已经停留在物理主屏前台的应用留在主屏；
 * 其他应用在后端可用且请求虚拟屏时进入后台 Display。策略只做判断，不创建 Display，也不处理隐藏 API。
 */
object VirtualDisplayRoutingPolicy {
    const val VIRTUAL_DISPLAY_NAME = "AiCodeVirtualDisplay"

    /** DisplayManager 创建侧标志位（与 AOSP DisplayManager 对齐）。 */
    const val FLAG_PUBLIC = 1 shl 0
    const val FLAG_OWN_CONTENT_ONLY = 1 shl 3
    const val FLAG_SUPPORTS_TOUCH = 1 shl 6
    const val FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 shl 8
    const val FLAG_TRUSTED = 1 shl 10
    const val FLAG_OWN_DISPLAY_GROUP = 1 shl 11
    const val FLAG_ALWAYS_UNLOCKED = 1 shl 12
    const val FLAG_TOUCH_FEEDBACK_DISABLED = 1 shl 13
    const val FLAG_OWN_FOCUS = 1 shl 14
    const val FLAG_STEAL_TOP_FOCUS_DISABLED = 1 shl 16

    /** `Display.getFlags()` 返回的运行时标志位。 */
    const val DISPLAY_FLAG_TRUSTED = 1 shl 7
    const val DISPLAY_FLAG_OWN_FOCUS = 1 shl 11
    const val DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED = 1 shl 12

    const val TRUSTED_INTERACTIVE_FLAGS: Int =
        FLAG_PUBLIC or
            FLAG_OWN_CONTENT_ONLY or
            FLAG_SUPPORTS_TOUCH or
            FLAG_DESTROY_CONTENT_ON_REMOVAL or
            FLAG_TRUSTED or
            FLAG_OWN_DISPLAY_GROUP or
            FLAG_ALWAYS_UNLOCKED or
            FLAG_TOUCH_FEEDBACK_DISABLED or
            FLAG_OWN_FOCUS or
            FLAG_STEAL_TOP_FOCUS_DISABLED

    private val MAIN_DISPLAY_ONLY_PACKAGES = setOf(
        "android",
        "com.android.systemui",
        "com.android.launcher",
        "com.android.launcher3",
        "com.miui.home",
        "com.oppo.launcher",
        "com.bbk.launcher2",
        "com.huawei.android.launcher",
        "com.sec.android.app.launcher",
        "com.google.android.apps.nexuslauncher"
    )

    enum class CanvasTarget(val wireName: String) {
        MAIN_DISPLAY("main"),
        VIRTUAL_DISPLAY("virtual")
    }

    enum class RequestedDisplay {
        AUTO,
        VIRTUAL,
        MAIN;

        companion object {
            fun parse(raw: String?): RequestedDisplay? = when (
                raw?.trim()?.lowercase(Locale.ROOT).orEmpty()
            ) {
                "", "auto" -> AUTO
                "virtual", "background" -> VIRTUAL
                "main", "foreground", "physical" -> MAIN
                else -> null
            }
        }
    }

    data class LaunchPlan(
        val target: CanvasTarget,
        val reason: String
    )

    fun decideLaunchPlan(
        virtualDisplayEnabled: Boolean,
        backendAvailable: Boolean,
        requested: RequestedDisplay = RequestedDisplay.AUTO,
        targetPackage: String? = null,
        foregroundPackageOnMainDisplay: String? = null,
        ownPackage: String
    ): LaunchPlan {
        if (!virtualDisplayEnabled) return LaunchPlan(CanvasTarget.MAIN_DISPLAY, "virtual_disabled")
        if (!backendAvailable) return LaunchPlan(CanvasTarget.MAIN_DISPLAY, "backend_unavailable")
        if (requested == RequestedDisplay.MAIN) return LaunchPlan(CanvasTarget.MAIN_DISPLAY, "requested_main")

        val normalizedTarget = targetPackage?.trim().orEmpty()
        if (normalizedTarget.isNotEmpty()) {
            if (normalizedTarget == ownPackage || normalizedTarget in MAIN_DISPLAY_ONLY_PACKAGES) {
                return LaunchPlan(CanvasTarget.MAIN_DISPLAY, "main_only_package")
            }
            val foreground = foregroundPackageOnMainDisplay?.trim().orEmpty()
            if (foreground.isNotEmpty() && normalizedTarget == foreground) {
                return LaunchPlan(CanvasTarget.MAIN_DISPLAY, "already_on_main")
            }
        }
        return when (requested) {
            RequestedDisplay.VIRTUAL -> LaunchPlan(CanvasTarget.VIRTUAL_DISPLAY, "requested_virtual")
            RequestedDisplay.AUTO -> LaunchPlan(CanvasTarget.VIRTUAL_DISPLAY, "auto_virtual")
            RequestedDisplay.MAIN -> LaunchPlan(CanvasTarget.MAIN_DISPLAY, "requested_main")
        }
    }

    fun hasRequiredDisplayFlags(flags: Int): Boolean {
        val required = DISPLAY_FLAG_TRUSTED or DISPLAY_FLAG_OWN_FOCUS or DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED
        return flags and required == required
    }

    /** 复用外部已存在的特权 Display 时，只校验会话路由必需的信任与焦点标志。 */
    fun hasExternalPrivilegeFlags(flags: Int): Boolean {
        val required = DISPLAY_FLAG_TRUSTED or DISPLAY_FLAG_OWN_FOCUS
        return flags and required == required
    }

    fun missingExternalPrivilegeFlagsDescription(flags: Int): String {
        return buildList {
            if ((flags and DISPLAY_FLAG_TRUSTED) == 0) add("TRUSTED")
            if ((flags and DISPLAY_FLAG_OWN_FOCUS) == 0) add("OWN_FOCUS")
        }.joinToString(",")
    }

    fun missingDisplayFlagsDescription(flags: Int): String {
        return buildList {
            if ((flags and DISPLAY_FLAG_TRUSTED) == 0) add("TRUSTED")
            if ((flags and DISPLAY_FLAG_OWN_FOCUS) == 0) add("OWN_FOCUS")
            if ((flags and DISPLAY_FLAG_STEAL_TOP_FOCUS_DISABLED) == 0) add("STEAL_TOP_FOCUS_DISABLED")
        }.joinToString(",")
    }

    fun isVirtualDisplay(displayId: Int): Boolean =
        displayId != Display.DEFAULT_DISPLAY && displayId > 0
}
