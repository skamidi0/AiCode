package com.aicode.feature.vscreen.backend

import com.aicode.feature.vscreen.domain.VScreenProtectedPackages

/**
 * 包名校验与保护名单判定的纯逻辑组件，便于单测复用。
 */
object PackageNameValidator {

    /** 合法包名：两段以上，段首字母，其余字母数字下划线。 */
    private val PACKAGE_NAME_REGEX = Regex("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+")

    fun isValid(packageName: String?): Boolean {
        val pkg = packageName?.trim().orEmpty()
        return pkg.isNotEmpty() && pkg.length <= 255 && PACKAGE_NAME_REGEX.matches(pkg)
    }

    /** 保护名单命中：系统关键包、当前应用、启动器、电话短信等（见 [VScreenProtectedPackages]）。 */
    fun isProtected(packageName: String?): Boolean =
        VScreenProtectedPackages.isProtected(packageName)
}
