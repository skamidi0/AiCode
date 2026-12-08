package com.aicode.feature.vscreen.domain

/**
 * 任务落点判定的纯数据；对应 `ActivityManager.RunningTaskInfo` 的最小子集，便于脱离 Android 单测。
 */
data class VScreenTaskLanding(
    val taskId: Int,
    val displayId: Int,
    val topPackage: String?,
    val topActivity: String?
)

/** 落点校验结论。 */
enum class VScreenLandingVerdict {
    /** 任务列表为空，无法判定落点（调用方应等待下一次轮询，不得判成功）。 */
    EMPTY,

    /** 全部任务都落在目标副屏。 */
    ALL_ON_TARGET,

    /** 存在任务落在默认主屏。 */
    ON_MAIN_DISPLAY,

    /** 部分在副屏、部分在其他显示（含主屏），任务被拆散。 */
    MIXED_DISPLAYS
}

/**
 * 启动应用后的任务落点校验规则（报告 §5.3）：
 * - 轮询到任务后比较 `displayId == 目标 displayId`；
 * - 回到主屏必须返回明确错误，不得伪装成功；
 * - 落点比较与顶层包判定均为纯函数，后端查询结果注入即可。
 */
object VScreenLandingPolicy {

    /** Android 默认主屏 displayId；与 [android.view.Display.DEFAULT_DISPLAY] 对齐。 */
    const val DEFAULT_DISPLAY_ID = 0

    /** 包名格式校验；与 [VScreenSettingsRepository] 的允许字符集保持一致。 */
    private val PACKAGE_NAME_REGEX = Regex("[a-zA-Z0-9._]+")

    fun isValidPackageName(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        val pkg = packageName.trim()
        return PACKAGE_NAME_REGEX.matches(pkg) && pkg.contains('.') && !pkg.startsWith('.') && !pkg.endsWith('.')
    }

    /**
     * 判定任务列表是否全部落在目标副屏。
     *
     * @param tasks 当前 display 上查询到的任务；
     * @param targetDisplayId 目标副屏 displayId；
     * @param mainDisplayId 主屏 displayId，默认 [DEFAULT_DISPLAY_ID]。
     */
    fun evaluate(
        tasks: List<VScreenTaskLanding>,
        targetDisplayId: Int,
        mainDisplayId: Int = DEFAULT_DISPLAY_ID
    ): VScreenLandingVerdict {
        if (tasks.isEmpty()) return VScreenLandingVerdict.EMPTY
        val onTarget = tasks.all { it.displayId == targetDisplayId }
        if (onTarget) return VScreenLandingVerdict.ALL_ON_TARGET
        val onMain = tasks.any { it.displayId == mainDisplayId }
        val otherThanTarget = tasks.any { it.displayId != targetDisplayId }
        return if (onMain && otherThanTarget) VScreenLandingVerdict.MIXED_DISPLAYS else {
            // 全部任务都不在目标屏；若含主屏则按主屏移交处理。
            if (onMain) VScreenLandingVerdict.ON_MAIN_DISPLAY else VScreenLandingVerdict.MIXED_DISPLAYS
        }
    }

    /** 单个任务是否落在目标副屏。 */
    fun matchesTarget(task: VScreenTaskLanding, targetDisplayId: Int): Boolean =
        task.displayId == targetDisplayId

    /**
     * 包名是否允许在副屏启动：格式合法 + 非受保护 + 未命中禁止名单。
     * 白名单语义与仓库 [com.aicode.feature.vscreen.data.VScreenSettingsRepository.isPackageDenied] 对齐，
     * 本纯函数只做规则判定，名单集合由调用方注入。
     */
    fun packageAllowed(
        packageName: String?,
        deniedPackages: Set<String>,
        allowPackages: Set<String>
    ): Boolean {
        if (!isValidPackageName(packageName)) return false
        val pkg = packageName!!.trim().lowercase()
        if (VScreenProtectedPackages.isProtected(pkg)) return false
        if (pkg in allowPackages) return true
        return pkg !in deniedPackages
    }
}
